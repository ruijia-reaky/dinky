/*
 *
 *  Licensed to the Apache Software Foundation (ASF) under one or more
 *  contributor license agreements.  See the NOTICE file distributed with
 *  this work for additional information regarding copyright ownership.
 *  The ASF licenses this file to You under the Apache License, Version 2.0
 *  (the "License"); you may not use this file except in compliance with
 *  the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 *
 */

package org.dinky.service;

import org.dinky.data.model.job.JobLogPod.LogFile;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.AccessDeniedException;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.NotDirectoryException;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.SecureDirectoryStream;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributeView;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.time.temporal.ChronoField;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/** Direct read-only access to a trusted, administrator-mounted Linux log volume. */
@Component
public class JobLogNfsReader {
    private static final int MAX_FILES = 10000;
    private static final Pattern LOG = Pattern.compile(".+\\.(?:log|out)(?:[.\\-][A-Za-z0-9_.-]+)?");
    private static final Pattern RUN = Pattern.compile("^flink-run-(\\d{8}T\\d{9}Z)-([a-f0-9-]{36})-");
    private static final Pattern UNIX_KEY = Pattern.compile("\\(dev=([a-f0-9]+),ino=(-?\\d+)\\)");
    private static final DateTimeFormatter RUN_TIME = new DateTimeFormatterBuilder()
            .appendPattern("uuuuMMdd'T'HHmmss")
            .appendValue(ChronoField.MILLI_OF_SECOND, 3)
            .appendLiteral('Z')
            .toFormatter(Locale.ROOT)
            .withResolverStyle(ResolverStyle.STRICT);

    private static boolean validPart(String value) {
        return value != null && !value.isEmpty() && !".".equals(value) && !"..".equals(value)
                && !value.contains("/") && !value.contains("\\") && !value.contains(":")
                && value.chars().noneMatch(Character::isISOControl);
    }

    private static boolean logName(String name) {
        return validPart(name) && LOG.matcher(name).matches();
    }

    /** Resolve every component with openat + NOFOLLOW, including the configured mount path. */
    private static SecureDirectoryStream<Path> directory(Path root, String relativeDir) throws IOException {
        if (root == null || root.getFileSystem() != FileSystems.getDefault() || !root.isAbsolute()
                || root.getNameCount() == 0 || relativeDir == null || relativeDir.length() > 4096) {
            throw new AccessDeniedException("Invalid log directory");
        }
        for (Path part : root) {
            if (!validPart(part.toString())) {
                throw new AccessDeniedException("Invalid mount path");
            }
        }
        Path full = root;
        for (String part : relativeDir.split("/", -1)) {
            if (!validPart(part)) {
                throw new AccessDeniedException("Invalid log directory");
            }
            full = full.resolve(part);
        }
        DirectoryStream<Path> start = Files.newDirectoryStream(root.getRoot());
        if (!(start instanceof SecureDirectoryStream)) {
            start.close();
            throw new AccessDeniedException("Secure directory traversal is required");
        }
        SecureDirectoryStream<Path> current = (SecureDirectoryStream<Path>) start;
        try {
            for (Path part : full) {
                SecureDirectoryStream<Path> parent = current;
                current = parent.newDirectoryStream(part, LinkOption.NOFOLLOW_LINKS);
                parent.close();
            }
            return current;
        } catch (IOException | RuntimeException e) {
            current.close();
            throw e;
        }
    }

    private static BasicFileAttributes attributes(SecureDirectoryStream<Path> dir, Path name) throws IOException {
        BasicFileAttributeView view = dir.getFileAttributeView(
                name, BasicFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        if (view == null) {
            throw new IOException("File identity unavailable");
        }
        return view.readAttributes();
    }

    /** Same hex device-inode representation as the node Agent, read from the pinned directory. */
    private static String fileId(BasicFileAttributes attributes) throws IOException {
        Matcher key = UNIX_KEY.matcher(String.valueOf(attributes.fileKey()));
        if (!key.matches()) {
            throw new IOException("Linux file identity unavailable");
        }
        String inode = key.group(2);
        long number = inode.startsWith("-") ? Long.parseLong(inode) : Long.parseUnsignedLong(inode);
        return key.group(1) + "-" + Long.toHexString(number);
    }

    public List<LogFile> list(Path root, String relativeDir) throws IOException {
        Comparator<LogFile> order = Comparator.comparing(LogFile::getName);
        PriorityQueue<LogFile> found = new PriorityQueue<>(order.reversed());
        try (SecureDirectoryStream<Path> dir = directory(root, relativeDir)) {
            for (Path child : dir) {
                Path name = child.getFileName();
                String value = name.toString();
                if (!logName(value) || (found.size() == MAX_FILES && value.compareTo(found.element().getName()) >= 0)) {
                    continue;
                }
                BasicFileAttributes attrs;
                try {
                    attrs = attributes(dir, name);
                } catch (NoSuchFileException ignored) {
                    continue; // Removed between enumeration and stat during rotation.
                }
                if (!attrs.isRegularFile()) {
                    continue;
                }
                LogFile file = new LogFile();
                file.setName(value);
                file.setFileId(fileId(attrs));
                file.setSize(attrs.size());
                file.setModified(attrs.lastModifiedTime().toMillis());
                Matcher run = RUN.matcher(value);
                if (run.find()) {
                    try {
                        LocalDateTime started = LocalDateTime.parse(run.group(1), RUN_TIME);
                        file.setRunStarted(started.toInstant(ZoneOffset.UTC).toEpochMilli());
                        file.setRunId(run.group(1) + "-" + run.group(2));
                    } catch (DateTimeParseException ignored) {
                        // A malformed prefix is a plain log file, not a run identity.
                    }
                }
                if (found.size() == MAX_FILES) {
                    found.poll();
                }
                found.add(file);
            }
        } catch (DirectoryIteratorException e) {
            throw e.getCause();
        }
        List<LogFile> result = new ArrayList<>(found);
        result.sort(order);
        return result;
    }

    private static void verify(BasicFileAttributes attrs, LogFile expected) throws IOException {
        if (!attrs.isRegularFile()) {
            throw new ResponseStatusException(HttpStatus.GONE, "Log is no longer a regular file");
        }
        if (!fileId(attrs).equals(expected.getFileId()) || attrs.size() < expected.getSize()
                || attrs.lastModifiedTime().toMillis() < expected.getModified()
                || (expected.getModified() > 0 && attrs.size() == expected.getSize()
                        && attrs.lastModifiedTime().toMillis() != expected.getModified())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Log changed, refresh the file list");
        }
    }

    /** limit=0 streams the full snapshot. offset=-1 requests the last limit bytes. */
    public HttpURLConnection open(Path root, String relativeDir, LogFile expected, long offset, int limit)
            throws IOException {
        if (expected == null || !logName(expected.getName())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid log file name");
        }
        if (offset < -1 || limit < 0) {
            throw new ResponseStatusException(HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE);
        }
        SeekableByteChannel channel = null;
        try {
            long size;
            try (SecureDirectoryStream<Path> dir = directory(root, relativeDir)) {
                Path name = root.getFileSystem().getPath(expected.getName());
                BasicFileAttributes before = attributes(dir, name);
                verify(before, expected);
                Set<OpenOption> options = new HashSet<>();
                options.add(StandardOpenOption.READ);
                options.add(LinkOption.NOFOLLOW_LINKS);
                channel = dir.newByteChannel(name, options);
                size = channel.size();
                BasicFileAttributes after = attributes(dir, name);
                verify(after, expected);
                if (!before.fileKey().equals(after.fileKey()) || size < before.size() || size > after.size()) {
                    throw new ResponseStatusException(HttpStatus.CONFLICT, "Log rotated, refresh the file list");
                }
            }
            boolean partial = limit > 0 && size > 0;
            long first = limit == 0 ? 0 : (offset == -1 ? Math.max(0, size - limit) : offset);
            if ((partial && first >= size) || first > size) {
                throw new ResponseStatusException(HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE);
            }
            long length = partial ? Math.min(size - first, limit) : size;
            channel.position(first);
            HttpURLConnection response = new FileResponse(channel, first, length, size, expected.getFileId(), partial);
            channel = null; // FileResponse now owns this descriptor, unaffected by later renames.
            return response;
        } catch (NoSuchFileException | NotDirectoryException e) {
            throw new ResponseStatusException(HttpStatus.GONE, "Log no longer exists");
        } finally {
            if (channel != null) {
                channel.close();
            }
        }
    }

    /** Adapter for the common download controller. It never opens a URL or network connection. */
    private static final class FileResponse extends HttpURLConnection {
        private final InputStream stream;
        private final long length;
        private final String range;
        private final String etag;

        FileResponse(SeekableByteChannel channel, long first, long length, long total, String fileId, boolean partial)
                throws IOException {
            super(new URL("file:/"));
            this.length = length;
            this.range = partial ? "bytes " + first + "-" + (first + length - 1) + "/" + total : null;
            this.etag = "\"" + fileId + "\"";
            this.responseCode = partial ? 206 : 200;
            this.stream = new InputStream() {
                private long left = length;
                private final byte[] single = new byte[1];

                @Override
                public int read() throws IOException {
                    return read(single, 0, 1) < 0 ? -1 : single[0] & 0xff;
                }

                @Override
                public int read(byte[] bytes, int off, int count) throws IOException {
                    if (count == 0) {
                        return 0;
                    }
                    if (left == 0) {
                        return -1;
                    }
                    int n = channel.read(ByteBuffer.wrap(bytes, off, (int) Math.min(left, count)));
                    if (n < 0) {
                        throw new EOFException("Log truncated during download");
                    }
                    left -= n;
                    return n;
                }

                @Override
                public void close() throws IOException {
                    channel.close();
                }
            };
        }

        @Override
        public void connect() {
            connected = true;
        }

        @Override
        public InputStream getInputStream() {
            return stream;
        }

        @Override
        public int getResponseCode() {
            return responseCode;
        }

        @Override
        public long getContentLengthLong() {
            return length;
        }

        @Override
        public String getHeaderField(String name) {
            if ("Content-Range".equalsIgnoreCase(name)) return range;
            if ("Content-Length".equalsIgnoreCase(name)) return Long.toString(length);
            if ("ETag".equalsIgnoreCase(name)) return etag;
            if ("Accept-Ranges".equalsIgnoreCase(name)) return "bytes";
            return null;
        }

        @Override
        public void disconnect() {
            connected = false;
            try {
                stream.close();
            } catch (IOException ignored) {
                // A disconnected response has no remaining reader.
            }
        }

        @Override
        public boolean usingProxy() {
            return false;
        }
    }
}
