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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.dinky.configure.JobLogProperties;
import org.dinky.data.model.job.JobLogSettings;
import org.dinky.mapper.JobLogSettingsMapper;
import org.dinky.service.JobLogSettingsService.InvalidSettings;
import org.dinky.service.JobLogSettingsService.Update;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Map;
import java.util.function.Consumer;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.alibaba.fastjson2.JSON;
import com.fasterxml.jackson.databind.ObjectMapper;

class JobLogSettingsServiceTest {
    @TempDir
    Path volume;

    private JobLogProperties defaults;
    private JobLogSettingsMapper mapper;
    private JobLogSettings saved;
    private JobLogSettingsService service;
    private String key;

    @BeforeEach
    void setUp() {
        defaults = new JobLogProperties();
        defaults.setNfsMount(volume.toString());
        mapper = mock(JobLogSettingsMapper.class);
        when(mapper.selectById(1)).thenAnswer(i -> saved);
        when(mapper.insert(any(JobLogSettings.class))).thenAnswer(i -> {
            saved = i.getArgument(0);
            return 1;
        });
        when(mapper.updateById(any(JobLogSettings.class))).thenAnswer(i -> {
            saved = i.getArgument(0);
            return 1;
        });
        key = randomValue();
        service = create(key);
    }

    private static String randomValue() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return Base64.getEncoder().encodeToString(bytes);
    }

    private JobLogSettingsService create(String secret) {
        return new JobLogSettingsService(defaults, mapper, new JobLogTokenCipher(secret, volume.resolve(".key")));
    }

    @Test
    void fallsBackToDeploymentCachesAndReplacesTheSnapshotImmediately() {
        String token = randomValue();
        defaults.getNodeAgent().setToken(token);
        assertFalse(service.current().isEnabled());
        assertEquals("ENV", service.get().get("tokenSource"));
        verify(mapper).selectById(1);

        Update update = new Update();
        update.enabled = true;
        update.agentPort = 18101;
        update.agentScheme = "https";
        update.agentRoot = "/data/log";
        update.directoryTemplate = "{namespace}/{app}/{uid}_{pod}";
        service.save(update);
        assertTrue(service.current().isEnabled());
        assertEquals(18101, service.current().getNodeAgent().getPort());
        assertEquals("https", service.current().getNodeAgent().getScheme());
        assertEquals("/data/log", service.current().getRootPath());
        assertEquals(token, service.current().getNodeAgent().getToken());
        assertNull(saved.getAgentTokenEnc());
        assertFalse(defaults.isEnabled());
    }

    @Test
    void encryptedTokenSurvivesRestartAndSwitchToSharedStorageWithoutBeingReturned() throws Exception {
        Update update = new Update();
        update.enabled = true;
        update.agentToken = randomValue();
        Map<String, Object> output = service.save(update);
        assertEquals(true, output.get("tokenConfigured"));
        assertEquals("DATABASE", output.get("tokenSource"));
        ObjectMapper json = new ObjectMapper();
        for (Object value : new Object[] {output, update, saved, service.current(), service.get()}) {
            assertFalse(json.writeValueAsString(value).contains(update.agentToken));
        }
        assertFalse(JSON.toJSONString(update).contains(update.agentToken));
        String encrypted = saved.getAgentTokenEnc();
        assertTrue(encrypted.startsWith("v1:"));
        assertFalse(encrypted.contains(update.agentToken));
        assertEquals(update.agentToken, create(key).current().getNodeAgent().getToken());

        Files.createDirectories(volume.resolve("team/logs"));
        Update nfs = new Update();
        nfs.mode = "NFS";
        nfs.nfsClaim = "logs-team.prod";
        nfs.nfsSubdir = "team/logs";
        nfs.agentToken = "";
        assertEquals(true, service.save(nfs).get("nfsReady"));
        assertEquals(encrypted, saved.getAgentTokenEnc());
        JobLogProperties after = create(key).current();
        assertEquals("NFS", after.getMode());
        assertEquals(nfs.nfsClaim, after.getNfsClaim());
        assertEquals(nfs.nfsSubdir, after.getNfsSubdir());
        assertTrue(after.getNodeAgent().isEnabled());
        assertEquals(update.agentToken, after.getNodeAgent().getToken());
    }

    @Test
    void failedWritesDoNotReplaceTheCurrentConfiguration() {
        service.save(new Update());
        org.mockito.Mockito.doReturn(0).when(mapper).updateById(any(JobLogSettings.class));
        Update update = new Update();
        update.enabled = true;
        update.agentToken = randomValue();
        assertThrows(IllegalStateException.class, () -> service.save(update));
        assertFalse(service.current().isEnabled());
        assertEquals("NONE", service.get().get("tokenSource"));
    }

    @Test
    void keyLossDoesNotRedirectRequestsToDeploymentCredentials() {
        defaults.getNodeAgent().setToken(randomValue());
        Update update = new Update();
        update.enabled = true;
        update.agentToken = randomValue();
        service.save(update);
        JobLogSettingsService wrongKey = create(randomValue());
        assertEquals("DATABASE", wrongKey.get().get("tokenSource"));
        assertEquals(false, wrongKey.get().get("tokenConfigured"));
        assertFalse(wrongKey.current().getNodeAgent().isEnabled());
        assertNull(wrongKey.current().getNodeAgent().getToken());
        assertThrows(InvalidSettings.class, () -> wrongKey.save(new Update()));
        update.agentToken = randomValue();
        wrongKey.save(update);
        assertEquals(update.agentToken, wrongKey.current().getNodeAgent().getToken());
    }

    @Test
    void rejectsInvalidFieldsBeforeWriting() {
        invalid(u -> u.enabled = true);
        invalid(u -> u.agentToken = "short");
        invalid(u -> u.agentToken = randomValue() + "\r\n");
        invalid(u -> u.mode = "LOCAL");
        invalid(u -> u.agentScheme = "file");
        invalid(u -> u.agentPort = 0);
        invalid(u -> u.agentPort = 65536);
        invalid(u -> u.readTimeoutMs = 120001);
        invalid(u -> u.connectTimeoutMs = -1);
        invalid(u -> u.nfsClaim = "invalid_claim");
        invalid(u -> u.nfsClaim = "a..b");
        invalid(u -> u.nfsClaim = "logs-");
        invalid(u -> u.nfsMount = "/etc");
        invalid(u -> u.agentRoot = "/");
        invalid(u -> u.agentRoot = "/var/lib/kubelet/pods");
        invalid(u -> u.directoryTemplate = "{app}/{pod}");
        invalid(u -> u.directoryTemplate = "{uid}/{secret}");
        for (String path : new String[] {".", "..", "../logs", "a/./logs", "/tmp", "log//s", "logs\\x", "%2f"}) {
            invalid(u -> u.nfsSubdir = path);
            invalid(u -> u.directoryTemplate = path + "/{uid}");
            invalid(u -> u.agentRoot = "/" + path);
        }
        assertNull(saved);
    }

    private void invalid(Consumer<Update> edit) {
        Update update = new Update();
        edit.accept(update);
        assertThrows(InvalidSettings.class, () -> service.save(update));
    }

    @Test
    void nfsNeedsReadableDirectoryButDoesNotRequireAnAgentOrKey() throws Exception {
        service = create("invalid-key");
        Update nfs = new Update();
        nfs.enabled = true;
        nfs.mode = "NFS";
        nfs.nfsSubdir = "missing";
        assertThrows(InvalidSettings.class, () -> service.save(nfs));
        Files.createFile(volume.resolve("file"));
        nfs.nfsSubdir = "file";
        assertThrows(InvalidSettings.class, () -> service.save(nfs));
        nfs.nfsSubdir = "";
        Map<String, Object> response = service.save(nfs);
        assertEquals("NONE", response.get("tokenSource"));
        assertEquals(true, response.get("nfsReady"));
        assertFalse(Files.exists(volume.resolve(".key")));
        assertFalse(service.current().getNodeAgent().isEnabled());
    }

    @Test
    void rejectsSymlinksAnywhereBetweenFilesystemRootAndLogDirectory() throws Exception {
        assumeTrue(volume.getFileSystem().supportedFileAttributeViews().contains("posix"));
        Path actual = Files.createDirectory(volume.resolve("actual"));
        Files.createDirectory(actual.resolve("child"));
        Path link = Files.createSymbolicLink(volume.resolve("link"), actual);
        Update update = new Update();
        update.mode = "NFS";
        update.enabled = true;
        update.nfsSubdir = "link/child";
        assertThrows(InvalidSettings.class, () -> service.save(update));
        defaults.setNfsMount(link.toString());
        update.nfsSubdir = "child";
        assertThrows(InvalidSettings.class, () -> service.save(update));
        assertEquals(false, service.get().get("nfsReady"));
    }

    @Test
    void createsPrivateVolumeKeyOnceAndUsesDistinctNonces() throws Exception {
        assumeTrue(volume.getFileSystem().supportedFileAttributeViews().contains("posix"));
        Path file = volume.resolve(".key");
        JobLogTokenCipher cipher = new JobLogTokenCipher(null, file);
        String token = randomValue();
        String first = cipher.encrypt(token);
        String second = new JobLogTokenCipher(null, file).encrypt(token);
        assertNotEquals(first, second);
        assertEquals(token, cipher.decrypt(second));
        assertEquals(32, Files.size(file));
        assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(file));
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-r-----"));
        assertThrows(IllegalStateException.class, () -> cipher.decrypt(first));
    }
}
