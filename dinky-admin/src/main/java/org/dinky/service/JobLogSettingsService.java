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

import org.dinky.configure.JobLogProperties;
import org.dinky.data.model.job.JobLogSettings;
import org.dinky.mapper.JobLogSettingsMapper;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import com.alibaba.fastjson2.annotation.JSONField;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

/** A single deployment-wide configuration. Database values override YAML, never the mount boundary. */
@Service
public class JobLogSettingsService {
    private static final int SETTINGS_ID = 1;
    private static final long CACHE_NANOS = TimeUnit.SECONDS.toNanos(5);
    private static final Pattern DNS_LABEL = Pattern.compile("[a-z0-9](?:[-a-z0-9]{0,61}[a-z0-9])?");
    private static final Pattern SAFE_TOKEN = Pattern.compile("[A-Za-z0-9._~+/=-]{32,512}");
    private static final Pattern SEGMENT = Pattern.compile("[A-Za-z0-9_.-]{1,255}");

    private final JobLogProperties defaults;
    private final JobLogSettingsMapper mapper;
    private final JobLogTokenCipher cipher;
    private volatile Snapshot cached;

    @Autowired
    public JobLogSettingsService(JobLogProperties defaults, JobLogSettingsMapper mapper) {
        this(defaults, mapper, new JobLogTokenCipher(
                System.getenv("DINKY_LOG_SETTINGS_KEY"), Paths.get("/opt/dinky/data/.job-log-settings.key")));
    }

    JobLogSettingsService(JobLogProperties defaults, JobLogSettingsMapper mapper, JobLogTokenCipher cipher) {
        this.defaults = defaults;
        this.mapper = mapper;
        this.cipher = cipher;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static final class Update {
        public Boolean enabled;
        public String mode;
        public Integer agentPort;
        public String agentScheme;
        public String agentRoot;

        @JSONField(serialize = false)
        @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
        public String agentToken;

        public String nfsMount;
        public String nfsSubdir;
        public String nfsClaim;
        public String directoryTemplate;
        public Integer connectTimeoutMs;
        public Integer readTimeoutMs;
    }

    private static final class Snapshot {
        final JobLogProperties properties;
        final String tokenSource;
        final long loaded = System.nanoTime();

        Snapshot(JobLogProperties properties, String tokenSource) {
            this.properties = properties;
            this.tokenSource = tokenSource;
        }

        boolean fresh() {
            return System.nanoTime() - loaded < CACHE_NANOS;
        }
    }

    /** Read-only snapshot for collection and delivery. Saving replaces it immediately on this instance. */
    public JobLogProperties current() {
        return snapshot().properties;
    }

    public Map<String, Object> get() {
        return view(snapshot());
    }

    private Snapshot snapshot() {
        Snapshot result = cached;
        if (result != null && result.fresh()) {
            return result;
        }
        synchronized (this) {
            result = cached;
            if (result == null || !result.fresh()) {
                result = load(mapper.selectById(SETTINGS_ID));
                cached = result;
            }
            return result;
        }
    }

    private Snapshot load(JobLogSettings saved) {
        JobLogProperties.NodeAgent base = defaults.getNodeAgent();
        String token = base.getToken();
        String source = token != null && !token.isEmpty() ? "ENV" : "NONE";
        if (saved == null) {
            return new Snapshot(defaults, source);
        }
        if (saved.getAgentTokenEnc() != null) {
            source = "DATABASE";
            try {
                token = cipher.decrypt(saved.getAgentTokenEnc());
            } catch (IllegalStateException unavailable) {
                // Do not silently switch to a different deployment token after key loss.
                token = null;
            }
        }
        JobLogProperties settings = new JobLogProperties();
        settings.setInitImage(defaults.getInitImage());
        settings.setInitPullPolicy(defaults.getInitPullPolicy());
        settings.setEnabled(saved.getEnabledFlag() == 1);
        settings.setMode(saved.getStorageMode());
        settings.setRootPath(saved.getAgentRoot());
        settings.setDirectoryTemplate(saved.getDirectoryTemplate());
        settings.setConnectTimeoutMs(saved.getConnectTimeoutMs());
        settings.setReadTimeoutMs(saved.getReadTimeoutMs());
        settings.setNfsMount(defaults.getNfsMount());
        settings.setNfsSubdir(saved.getNfsSubdir());
        settings.setNfsClaim(saved.getNfsClaim());
        settings.setAgents(defaults.getAgents());
        JobLogProperties.NodeAgent node = settings.getNodeAgent();
        node.setScheme(saved.getAgentScheme());
        node.setPort(saved.getAgentPort());
        node.setToken(token);
        // Existing Agent pods remain readable when a later submission switches to NFS.
        node.setEnabled(token != null && !token.isEmpty());
        return new Snapshot(settings, source);
    }

    private Map<String, Object> view(Snapshot snapshot) {
        JobLogProperties p = snapshot.properties;
        JobLogProperties.NodeAgent node = p.getNodeAgent();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("enabled", p.isEnabled());
        result.put("mode", p.getMode());
        result.put("agentPort", node.getPort());
        result.put("agentScheme", node.getScheme());
        result.put("agentRoot", p.getRootPath());
        result.put("tokenConfigured", node.getToken() != null && !node.getToken().isEmpty());
        result.put("tokenSource", snapshot.tokenSource);
        result.put("nfsMount", defaults.getNfsMount());
        result.put("nfsSubdir", p.getNfsSubdir());
        result.put("nfsClaim", p.getNfsClaim());
        result.put("nfsReady", nfsReady(p.getNfsSubdir()));
        result.put("directoryTemplate", p.getDirectoryTemplate());
        result.put("connectTimeoutMs", p.getConnectTimeoutMs());
        result.put("readTimeoutMs", p.getReadTimeoutMs());
        return result;
    }

    public synchronized Map<String, Object> save(Update update) {
        require(update != null, "Missing settings");
        require(update.nfsMount == null || Objects.equals(defaults.getNfsMount(), update.nfsMount),
                "The NFS mount is fixed by the deployment");
        JobLogSettings previous = mapper.selectById(SETTINGS_ID);
        JobLogProperties before = load(previous).properties;
        JobLogSettings row = new JobLogSettings();
        row.setId(SETTINGS_ID);
        row.setEnabledFlag((update.enabled == null ? before.isEnabled() : update.enabled) ? 1 : 0);
        row.setStorageMode(or(update.mode, before.getMode()));
        row.setAgentScheme(or(update.agentScheme, before.getNodeAgent().getScheme()));
        row.setAgentPort(or(update.agentPort, before.getNodeAgent().getPort()));
        row.setAgentRoot(or(update.agentRoot, before.getRootPath()));
        row.setNfsSubdir(or(update.nfsSubdir, before.getNfsSubdir()));
        row.setNfsClaim(or(update.nfsClaim, before.getNfsClaim()));
        row.setDirectoryTemplate(or(update.directoryTemplate, before.getDirectoryTemplate()));
        row.setConnectTimeoutMs(or(update.connectTimeoutMs, before.getConnectTimeoutMs()));
        row.setReadTimeoutMs(or(update.readTimeoutMs, before.getReadTimeoutMs()));
        validate(row);

        if (update.agentToken != null && !update.agentToken.isEmpty()) {
            require(SAFE_TOKEN.matcher(update.agentToken).matches(), "Use a random 32–512 character ASCII Agent token");
            row.setAgentTokenEnc(cipher.encrypt(update.agentToken));
        } else if (previous != null) {
            row.setAgentTokenEnc(previous.getAgentTokenEnc());
        }

        Snapshot next = load(row);
        if (row.getEnabledFlag() == 1 && "AGENT".equals(row.getStorageMode())) {
            String token = next.properties.getNodeAgent().getToken();
            require(token != null && SAFE_TOKEN.matcher(token).matches(),
                    "Configure a valid Agent token or restore the deployment key");
        }
        int changed = previous == null ? mapper.insert(row) : mapper.updateById(row);
        if (changed != 1) {
            throw new IllegalStateException("Settings write failed");
        }
        cached = next;
        return view(next);
    }

    private static <T> T or(T value, T fallback) {
        return value == null ? fallback : value;
    }

    private void validate(JobLogSettings row) {
        require("AGENT".equals(row.getStorageMode()) || "NFS".equals(row.getStorageMode()), "Invalid mode");
        require("http".equals(row.getAgentScheme()) || "https".equals(row.getAgentScheme()), "Invalid Agent scheme");
        require(row.getAgentPort() >= 1 && row.getAgentPort() <= 65535, "Invalid Agent port");
        for (int timeout : new int[] {row.getConnectTimeoutMs(), row.getReadTimeoutMs()}) {
            require(timeout >= 100 && timeout <= 120000, "Timeout must be 100–120000 ms");
        }
        String root = row.getAgentRoot();
        require(root != null && root.length() <= 512 && root.startsWith("/") && safeRelative(root.substring(1))
                        && !root.matches("/(dev|etc|proc|root|sys|run|boot|var/(run|lib/kubelet))(/.*)?"),
                "Invalid Agent root");
        String subdir = row.getNfsSubdir();
        require(subdir != null && (subdir.isEmpty() || safeRelative(subdir)), "Invalid NFS subdirectory");
        String claim = row.getNfsClaim();
        require(claim != null && claim.length() <= 253, "Invalid NFS claim");
        for (String part : claim.split("\\.", -1)) {
            require(DNS_LABEL.matcher(part).matches(), "Invalid NFS claim");
        }
        String template = row.getDirectoryTemplate();
        require(template != null && template.length() <= 256 && template.contains("{uid}")
                        && safeRelative(template.replace("{app}", "app")
                                .replace("{uid}", "uid")
                                .replace("{pod}", "pod")
                                .replace("{namespace}", "ns")),
                "Use a safe relative directory template containing {uid}");
        if (row.getEnabledFlag() == 1 && "NFS".equals(row.getStorageMode())) {
            require(nfsReady(subdir), "NFS path is not a readable mounted directory or contains a symlink");
        }
    }

    private static boolean safeRelative(String value) {
        if (value.length() > 512 || value.isEmpty()) {
            return false;
        }
        for (String part : value.split("/", -1)) {
            if (part.equals(".") || part.equals("..") || !SEGMENT.matcher(part).matches()) {
                return false;
            }
        }
        return true;
    }

    private boolean nfsReady(String subdir) {
        String mount = defaults.getNfsMount();
        if (mount == null || subdir == null || (!subdir.isEmpty() && !safeRelative(subdir))) {
            return false;
        }
        try {
            Path root = Paths.get(mount);
            if (!root.isAbsolute() || root.getNameCount() == 0 || !root.equals(root.normalize())) {
                return false;
            }
            Path directory = root.resolve(subdir);
            Path current = directory.getRoot();
            for (Path part : directory) {
                current = current.resolve(part);
                if (!Files.isDirectory(current, LinkOption.NOFOLLOW_LINKS)) {
                    return false;
                }
            }
            return Files.isReadable(directory)
                    && (!directory.getFileSystem().supportedFileAttributeViews().contains("posix")
                            || Files.isExecutable(directory));
        } catch (SecurityException | java.nio.file.InvalidPathException invalid) {
            return false;
        }
    }

    public static final class InvalidSettings extends IllegalArgumentException {
        InvalidSettings(String message) {
            super(message);
        }
    }

    private static void require(boolean valid, String message) {
        if (!valid) {
            throw new InvalidSettings(message);
        }
    }
}
