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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.dinky.data.model.job.JobLogPod.LogFile;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

@EnabledOnOs(OS.LINUX)
class JobLogNfsReaderTest {
    private static final String DIR = "app/uuid_taskmanager-1-3";
    private static final String RUN = "20261224T160512010Z-01234567-89ab-cdef-0123-456789abcdef";
    private final JobLogNfsReader reader = new JobLogNfsReader();

    @TempDir
    Path root;

    private Path logs;

    @BeforeEach
    void prepare() throws IOException {
        logs = Files.createDirectories(root.resolve(DIR));
    }

    private Path write(String name, String contents) throws IOException {
        return Files.write(logs.resolve(name), contents.getBytes(StandardCharsets.UTF_8));
    }

    private static String body(HttpURLConnection connection) throws IOException {
        try (InputStream in = connection.getInputStream()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[3];
            int count;
            while ((count = in.read(buffer)) != -1) {
                out.write(buffer, 0, count);
            }
            return out.toString("UTF-8");
        } finally {
            connection.disconnect();
        }
    }

    @Test
    void listsOnlyRegularLogsWithAgentCompatibleIdentityAndRunTimes() throws Exception {
        Path log = write("flink-run-" + RUN + "-tm.log.1", "abc");
        write("a.out", "");
        write("job.log-20261224.gz", "compressed");
        write("flink-run-" + RUN.replace("20261224", "20261324") + "-jm.log", "invalid date");
        write("conf.yaml", "ignored");
        write("not-a-log", "ignored");
        Files.createDirectory(logs.resolve("directory.log"));
        Files.createSymbolicLink(logs.resolve("other.log"), log);
        List<LogFile> files = reader.list(root, DIR);
        assertEquals(4, files.size());
        assertEquals("a.out", files.get(0).getName());
        LogFile run = files.get(1);
        assertEquals(log.getFileName().toString(), run.getName());
        assertEquals(RUN, run.getRunId());
        assertEquals(Instant.parse("2026-12-24T16:05:12.010Z").toEpochMilli(), run.getRunStarted().longValue());
        assertEquals(3L, run.getSize());
        assertEquals(Files.getLastModifiedTime(log).toMillis(), run.getModified());
        assertEquals(
                Long.toHexString((Long) Files.getAttribute(log, "unix:dev")) + "-"
                        + Long.toHexString((Long) Files.getAttribute(log, "unix:ino")),
                run.getFileId());
        assertNull(files.get(2).getRunId());
        assertEquals("job.log-20261224.gz", files.get(3).getName());
    }

    @Test
    void readsWholeFilesSuffixAndExplicitByteRanges() throws Exception {
        write("a.log", "0123456789");
        LogFile file = reader.list(root, DIR).get(0);
        HttpURLConnection full = reader.open(root, DIR, file, 0, 0);
        assertEquals(200, full.getResponseCode());
        assertNull(full.getHeaderField("Content-Range"));
        assertEquals("\"" + file.getFileId() + "\"", full.getHeaderField("ETag"));
        assertEquals(10, full.getContentLengthLong());
        assertEquals("0123456789", body(full));
        HttpURLConnection tail = reader.open(root, DIR, file, -1, 4);
        assertEquals(206, tail.getResponseCode());
        assertEquals("bytes 6-9/10", tail.getHeaderField("Content-Range"));
        assertEquals(4, tail.getContentLengthLong());
        assertEquals("6789", body(tail));
        HttpURLConnection middle = reader.open(root, DIR, file, 4, 3);
        assertEquals("bytes 4-6/10", middle.getHeaderField("content-range"));
        assertEquals("456", body(middle));
        assertEquals("89", body(reader.open(root, DIR, file, 8, Integer.MAX_VALUE)));
        for (long offset : new long[] {-2, 10, Long.MAX_VALUE}) {
            assertEquals(HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE,
                    assertThrows(ResponseStatusException.class, () -> reader.open(root, DIR, file, offset, 1))
                            .getStatus());
        }
        write("a.log", "");
        HttpURLConnection empty = reader.open(root, DIR, reader.list(root, DIR).get(0), -1, 12);
        assertEquals(200, empty.getResponseCode());
        assertEquals("", body(empty));
    }

    @Test
    void blocksUnsafeDirectoryAndFileNamesAndLinksAtAnyDepth() throws Exception {
        Path real = write("tm.log", "abc");
        LogFile file = reader.list(root, DIR).get(0);
        Files.createSymbolicLink(root.resolve("linked"), logs);
        Files.createSymbolicLink(root.resolve("parentLink"), root.resolve("app"));
        Files.createSymbolicLink(root.resolve("rootLink"), root);
        for (String dir : Arrays.asList("", ".", "..", "../app", "/etc", "app//pod", "a\\b", "a/.", "a/..",
                "linked", "parentLink/uuid_taskmanager-1-3", DIR + "/")) {
            assertThrows(IOException.class, () -> reader.list(root, dir));
        }
        assertThrows(IOException.class, () -> reader.list(root.resolve("rootLink"), DIR));
        assertThrows(IOException.class, () -> reader.list(root.resolve("app/.."), DIR));
        assertThrows(NoSuchFileException.class, () -> reader.list(root, "missing"));
        for (String bad : Arrays.asList("../tm.log", "/tmp/tm.log", "dir\\tm.log", "tm.log\n", "not.ini")) {
            file.setName(bad);
            assertEquals(HttpStatus.BAD_REQUEST,
                    assertThrows(ResponseStatusException.class, () -> reader.open(root, DIR, file, 0, 0)).getStatus());
        }
        file.setName("tm.log");
        Files.move(real, logs.resolve("previous.log"));
        Files.createSymbolicLink(real, logs.resolve("previous.log"));
        assertEquals(HttpStatus.GONE,
                assertThrows(ResponseStatusException.class, () -> reader.open(root, DIR, file, 0, 0)).getStatus());
    }

    @Test
    void rotationCannotRedirectAnOpenDownloadToTheNewFile() throws Exception {
        Path current = write("jm.log", "original");
        LogFile before = reader.list(root, DIR).get(0);
        HttpURLConnection response = reader.open(root, DIR, before, 0, 0);
        Files.move(current, logs.resolve("jm.log.1"));
        write("jm.log", "replaced");
        assertEquals("original", body(response));
        assertEquals(HttpStatus.CONFLICT,
                assertThrows(ResponseStatusException.class, () -> reader.open(root, DIR, before, 0, 0)).getStatus());
        Files.delete(current);
        assertEquals(HttpStatus.GONE,
                assertThrows(ResponseStatusException.class, () -> reader.open(root, DIR, before, 0, 0)).getStatus());
    }

    @Test
    void snapshotHasFiniteLengthAndRejectsTruncation() throws Exception {
        Path current = write("tm.log", "abc");
        LogFile expected = reader.list(root, DIR).get(0);
        HttpURLConnection old = reader.open(root, DIR, expected, 0, 0);
        Files.write(current, new byte[] {'d'}, StandardOpenOption.APPEND);
        assertEquals("abc", body(old));
        assertEquals("abcd", body(reader.open(root, DIR, expected, 0, 0)));
        HttpURLConnection snapshot = reader.open(root, DIR, expected, 0, 0);
        write("tm.log", "x");
        assertThrows(EOFException.class, () -> body(snapshot));
        assertEquals(HttpStatus.CONFLICT,
                assertThrows(ResponseStatusException.class, () -> reader.open(root, DIR, expected, 0, 0)).getStatus());
        LogFile refreshed = reader.list(root, DIR).get(0);
        assertNotNull(refreshed.getFileId());
        refreshed.setFileId(null);
        assertEquals(HttpStatus.CONFLICT,
                assertThrows(ResponseStatusException.class, () -> reader.open(root, DIR, refreshed, 0, 0)).getStatus());
    }

    @Test
    void limitsAndSortsLargeDirectoryListings() throws IOException {
        for (int i = 10000; i >= 0; i--) {
            Files.createFile(logs.resolve((10000 + i) + ".log"));
        }
        List<LogFile> files = reader.list(root, DIR);
        assertEquals(10000, files.size());
        assertEquals("10000.log", files.get(0).getName());
        assertEquals("19999.log", files.get(files.size() - 1).getName());
        assertTrue(files.stream().noneMatch(file -> "20000.log".equals(file.getName())));
    }
}
