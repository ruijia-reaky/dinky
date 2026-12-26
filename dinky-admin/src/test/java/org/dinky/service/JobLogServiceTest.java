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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.dinky.configure.JobLogProperties;
import org.dinky.context.TenantContextHolder;
import org.dinky.data.model.job.JobInstance;
import org.dinky.data.model.job.JobLogPod;
import org.dinky.mapper.JobInstanceMapper;
import org.dinky.mapper.JobLogPodMapper;

import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import com.sun.net.httpserver.HttpServer;

class JobLogServiceTest {
    private JobLogService service;
    private JobLogProperties properties;
    private JobLogPodMapper pods;
    private JobInstanceMapper instances;
    private JobLogPod row;
    private HttpServer server;

    @BeforeEach
    void setup() throws Exception {
        com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(
                new org.apache.ibatis.builder.MapperBuilderAssistant(
                        new com.baomidou.mybatisplus.core.MybatisConfiguration(), ""),
                JobLogPod.class);
        TenantContextHolder.set(1);
        properties = new JobLogProperties();
        properties.setEnabled(true);
        properties.setNfsMount(java.nio.file.Paths.get("target", "test-nfs").toAbsolutePath().toString());
        pods = mock(JobLogPodMapper.class);
        instances = mock(JobInstanceMapper.class);
        JobLogSettingsService settings = mock(JobLogSettingsService.class);
        when(settings.current()).thenReturn(properties);
        service = new JobLogService(settings, new JobLogNfsReader(), pods, instances, Runnable::run);
        JobInstance instance = new JobInstance();
        instance.setId(7);
        instance.setTenantId(1);
        when(instances.selectOne(any())).thenReturn(instance);
        row = new JobLogPod();
        row.setId(11);
        row.setTenantId(1);
        row.setJobInstanceId(7);
        row.setNodeName("worker-a");
        row.setRelativeDir("app/uid_app-tm");
        row.setFilesJson("[{\"name\":\"old.log\",\"size\":3,\"modified\":1}]");
        when(pods.selectList(any())).thenReturn(Collections.singletonList(row));
        when(pods.selectOne(any())).thenReturn(row);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        JobLogProperties.Agent agent = new JobLogProperties.Agent();
        agent.setUrl("http://127.0.0.1:" + server.getAddress().getPort());
        agent.setToken("test-token");
        properties.getAgents().put("worker-a", agent);
    }

    @Test
    void recordsRestartAndPreviousExitEvidenceWithoutGuessingFromFiles() throws Exception {
        io.fabric8.kubernetes.api.model.Pod pod = new io.fabric8.kubernetes.api.model.PodBuilder()
                .withNewMetadata()
                .withUid("uid")
                .withName("jm")
                .addToLabels("component", "jobmanager")
                .endMetadata()
                .withNewSpec()
                .withNodeName("worker-a")
                .endSpec()
                .withNewStatus()
                .withPhase("Running")
                .addNewContainerStatus()
                .withName("flink-main-container")
                .withRestartCount(1)
                .withNewState()
                .withNewRunning()
                .withStartedAt("2026-10-23T00:00:00Z")
                .endRunning()
                .endState()
                .withNewLastState()
                .withNewTerminated()
                .withExitCode(137)
                .withStartedAt("2026-10-22T23:00:00Z")
                .withFinishedAt("2026-10-22T23:59:00Z")
                .withReason("OOMKilled")
                .endTerminated()
                .endLastState()
                .endContainerStatus()
                .endStatus()
                .build();
        java.lang.reflect.Method method = JobLogService.class.getDeclaredMethod(
                "recordPod", JobInstance.class, String.class, String.class, io.fabric8.kubernetes.api.model.Pod.class);
        method.setAccessible(true);
        JobInstance instance = new JobInstance();
        instance.setId(7);
        instance.setTenantId(1);
        method.invoke(service, instance, "app", "default", pod);
        com.alibaba.fastjson2.JSONObject evidence = com.alibaba.fastjson2.JSON.parseObject(row.getLifecycleJson());
        assertEquals(true, evidence.getBoolean("present"));
        assertEquals(2, evidence.getJSONObject("runHistory").size());
        io.fabric8.kubernetes.api.model.ContainerStatus container =
                pod.getStatus().getContainerStatuses().get(0);
        container.setLastState(new io.fabric8.kubernetes.api.model.ContainerStateBuilder()
                .withNewTerminated()
                .withStartedAt("2026-10-23T00:00:00Z")
                .withFinishedAt("2026-10-23T01:00:00Z")
                .withExitCode(143)
                .endTerminated()
                .build());
        container.setState(new io.fabric8.kubernetes.api.model.ContainerStateBuilder()
                .withNewRunning()
                .withStartedAt("2026-10-23T01:00:01Z")
                .endRunning()
                .build());
        method.invoke(service, instance, "app", "default", pod);
        com.alibaba.fastjson2.JSONObject history =
                com.alibaba.fastjson2.JSON.parseObject(row.getLifecycleJson()).getJSONObject("runHistory");
        assertEquals(3, history.size());
        assertEquals(137, history.getJSONObject("2026-10-22T23:00:00Z").getIntValue("exitCode"));
        assertEquals(143, history.getJSONObject("2026-10-23T00:00:00Z").getIntValue("exitCode"));
        assertEquals("Running", evidence.getString("phase"));
        assertEquals(
                137,
                evidence.getJSONArray("containers")
                        .getJSONObject(0)
                        .getJSONObject("lastState")
                        .getJSONObject("terminated")
                        .getIntValue("exitCode"));
    }

    @AfterEach
    void cleanup() {
        server.stop(0);
        TenantContextHolder.clear();
    }

    @Test
    void resolvesSystemdUidDirectoryAndDownloadsUsingItsRealName() throws Exception {
        String uid = "12345678-abcd-1234-abcd-123456789abc";
        row.setPodUid(uid);
        row.setRelativeDir("app/" + uid + "_taskmanager-1-1");
        String actual = "app/" + uid.replace('-', '_') + "_taskmanager-1-1";
        server.createContext("/logs", exchange -> {
            if (!exchange.getRequestURI().getQuery().equals("directory=" + actual)) {
                exchange.sendResponseHeaders(404, -1);
            } else {
                byte[] data = "[{\"name\":\"old.log\",\"size\":3,\"modified\":1}]".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, data.length);
                exchange.getResponseBody().write(data);
            }
            exchange.close();
        });
        server.createContext("/download", exchange -> {
            assertEquals(
                    "directory=" + actual + "&file=old.log",
                    exchange.getRequestURI().getQuery());
            exchange.sendResponseHeaders(200, 3);
            exchange.getResponseBody().write("old".getBytes(StandardCharsets.UTF_8));
            exchange.close();
        });
        server.start();
        JobLogPod result = service.list(7).get(0);
        assertEquals("AVAILABLE", result.getAccessStatus());
        assertEquals(actual, result.getRelativeDir());
        assertEquals("/data/flink-logs/" + actual, result.getHostLogDir());
        HttpURLConnection connection = service.download(11, "old.log");
        try {
            assertEquals('o', connection.getInputStream().read());
        } finally {
            connection.disconnect();
        }
    }

    @Test
    void downloadsOldFileWithoutLiveFlinkOrKubernetes() throws Exception {
        // Explicit node configuration must win over the DaemonSet fallback.
        properties.getNodeAgent().setEnabled(true);
        properties.getNodeAgent().setPort(1);
        properties.getNodeAgent().setToken("different-token");
        server.createContext("/download", exchange -> {
            assertEquals("Bearer test-token", exchange.getRequestHeaders().getFirst("Authorization"));
            byte[] data = "old".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, data.length);
            exchange.getResponseBody().write(data);
            exchange.close();
        });
        server.start();
        HttpURLConnection connection = service.download(11, "old.log");
        try {
            assertEquals(3, connection.getContentLengthLong());
            assertEquals('o', connection.getInputStream().read());
        } finally {
            connection.disconnect();
        }
    }

    private void indexLocalFile() {
        row.setFilesJson("[{\"name\":\"old.log\",\"size\":3,\"modified\":1,\"fileId\":\"7-81\"}]");
    }

    private AtomicInteger startAgent(int code, String fileId) {
        AtomicInteger requests = new AtomicInteger();
        server.createContext("/download", exchange -> {
            requests.incrementAndGet();
            if (fileId != null) {
                exchange.getResponseHeaders().set("ETag", "\"" + fileId + "\"");
            }
            if (code == 200) {
                exchange.sendResponseHeaders(200, 3);
                exchange.getResponseBody().write("old".getBytes(StandardCharsets.UTF_8));
            } else {
                exchange.sendResponseHeaders(code, -1);
            }
            exchange.close();
        });
        server.start();
        return requests;
    }

    @Test
    void readsTheIndexedLocalFileWithMatchingIdentity() throws Exception {
        indexLocalFile();
        AtomicInteger requests = startAgent(200, "7-81");
        HttpURLConnection response = service.open(11, "old.log", 0, 0, "7-81");
        try {
            assertEquals("\"7-81\"", response.getHeaderField("ETag"));
            assertEquals('o', response.getInputStream().read());
            assertEquals(1, requests.get());
        } finally {
            response.disconnect();
        }
    }

    @Test
    void requestsOnlyTheSelectedBytesOrTailFromTheNode() throws Exception {
        indexLocalFile();
        AtomicReference<String> range = new AtomicReference<>();
        server.createContext("/download", exchange -> {
            range.set(exchange.getRequestHeaders().getFirst("Range"));
            exchange.getResponseHeaders().set("ETag", "\"7-81\"");
            exchange.getResponseHeaders().set("Content-Range", "bytes 1-2/3");
            exchange.sendResponseHeaders(206, 2);
            exchange.getResponseBody().write("ld".getBytes(StandardCharsets.UTF_8));
            exchange.close();
        });
        server.start();
        for (long offset : new long[] {1, -1}) {
            HttpURLConnection response = service.open(11, "old.log", offset, 2, "7-81");
            try {
                assertEquals(offset < 0 ? "bytes=-2" : "bytes=1-2", range.get());
                assertEquals(206, response.getResponseCode());
                assertEquals("bytes 1-2/3", response.getHeaderField("Content-Range"));
                assertEquals('l', response.getInputStream().read());
                assertEquals('d', response.getInputStream().read());
                assertEquals(-1, response.getInputStream().read());
            } finally {
                response.disconnect();
            }
        }
    }

    @Test
    void staleFileIdIsRejectedBeforeAccessingAReplacement() {
        indexLocalFile();
        AtomicInteger requests = startAgent(200, "7-81");
        HttpStatus status = assertThrows(ResponseStatusException.class, () -> service.open(11, "old.log", 0, 0, "7-80"))
                .getStatus();
        assertTrue(status == HttpStatus.CONFLICT || status == HttpStatus.GONE);
        assertEquals(0, requests.get());
    }

    @Test
    void refusesFileRotatedBetweenListingAndRead() {
        indexLocalFile();
        AtomicInteger requests = startAgent(200, "7-82");
        HttpStatus status = assertThrows(ResponseStatusException.class, () -> service.open(11, "old.log", 0, 0, "7-81"))
                .getStatus();
        assertTrue(status == HttpStatus.CONFLICT || status == HttpStatus.GONE);
        assertEquals(1, requests.get());
    }

    @Test
    void missingAgentIdentityCannotBypassSnapshotCheckOnDownload() {
        indexLocalFile();
        startAgent(200, null);
        HttpStatus status = assertThrows(ResponseStatusException.class, () -> service.download(11, "old.log"))
                .getStatus();
        assertTrue(status == HttpStatus.CONFLICT || status == HttpStatus.GONE);
    }

    @Test
    void noAgentConfiguredCannotReadIndexedMetadataAsFileContent() {
        properties.getAgents().clear();
        properties.getNodeAgent().setEnabled(false);
        assertEquals(
                HttpStatus.SERVICE_UNAVAILABLE,
                assertThrows(ResponseStatusException.class, () -> service.download(11, "old.log"))
                        .getStatus());
    }

    @Test
    void agentErrorIsNotTreatedAsEmptyLog() {
        AtomicInteger requests = startAgent(503, null);
        assertEquals(
                HttpStatus.BAD_GATEWAY,
                assertThrows(ResponseStatusException.class, () -> service.download(11, "old.log"))
                        .getStatus());
        assertEquals(1, requests.get());
    }

    @Test
    void unsatisfiableRangeReturns416() {
        indexLocalFile();
        startAgent(416, "7-81");
        assertEquals(
                HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE,
                assertThrows(ResponseStatusException.class, () -> service.open(11, "old.log", 9, 1, "7-81"))
                        .getStatus());
    }

    @Test
    void invalidPathsAndUnauthorizedInstancesCannotReachNode() {
        indexLocalFile();
        AtomicInteger requests = startAgent(200, "7-81");
        for (String path : new String[] {"../other.log", "folder\\old.log", "old.log\r\n", "unknown.log"}) {
            assertThrows(ResponseStatusException.class, () -> service.open(11, path, 0, 0, "7-81"));
        }
        TenantContextHolder.clear();
        assertEquals(
                HttpStatus.FORBIDDEN,
                assertThrows(ResponseStatusException.class, () -> service.open(11, "old.log", 0, 0, "7-81"))
                        .getStatus());
        TenantContextHolder.set(2);
        when(instances.selectOne(any())).thenReturn(null);
        assertEquals(
                HttpStatus.NOT_FOUND,
                assertThrows(ResponseStatusException.class, () -> service.open(11, "old.log", 0, 0, "7-81"))
                        .getStatus());
        assertEquals(0, requests.get());
    }

    @Test
    void retainsSnapshotWhenNodeDirectoryHasBeenCleaned() {
        server.createContext("/logs", exchange -> {
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
        });
        server.start();
        JobLogPod result = service.list(7).get(0);
        assertEquals("MISSING", result.getAccessStatus());
        assertEquals("old.log", result.getFiles().get(0).getName());
    }

    @Test
    void listingWithKnownAddressSkipsExecutionLookup() {
        properties.getAgents().clear();
        properties.getNodeAgent().setEnabled(true);
        properties.getNodeAgent().setPort(server.getAddress().getPort());
        properties.getNodeAgent().setToken("test-token");
        row.setHostIp("127.0.0.1");
        server.createContext("/logs", exchange -> {
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
        });
        server.start();
        JobLogPod result = service.list(7, instance -> {
            throw new AssertionError("Listing must not query job details for known addresses");
        }).get(0);
        assertEquals("MISSING", result.getAccessStatus());
        assertEquals("old.log", result.getFiles().get(0).getName());
    }

    @Test
    void missingNodeMetadataKeepsIndexedFilesWhenClusterConfigIsGone() {
        properties.getAgents().clear();
        properties.getNodeAgent().setEnabled(true);
        java.util.concurrent.atomic.AtomicInteger lookups = new java.util.concurrent.atomic.AtomicInteger();
        JobLogPod result = service.list(7, instance -> {
            lookups.incrementAndGet();
            throw new IllegalStateException("Historical cluster removed");
        }).get(0);
        assertEquals(1, lookups.get());
        assertEquals("ADDRESS_MISSING", result.getAccessStatus());
        assertEquals("old.log", result.getFiles().get(0).getName());
    }

    @Test
    void allowsPathOnlyConfiguration() {
        properties.getAgents().clear();
        assertEquals("PATH_ONLY", service.list(7).get(0).getAccessStatus());
    }

    @Test
    void daemonSetRoutingUsesCapturedNodeIpAndAuthenticatesDownload() throws Exception {
        properties.getAgents().clear();
        row.setHostIp("127.0.0.1");
        properties.getNodeAgent().setEnabled(true);
        properties.getNodeAgent().setPort(server.getAddress().getPort());
        properties.getNodeAgent().setToken("daemonset-token");
        server.createContext("/download", exchange -> {
            assertEquals("Bearer daemonset-token", exchange.getRequestHeaders().getFirst("Authorization"));
            exchange.sendResponseHeaders(200, 3);
            exchange.getResponseBody().write("old".getBytes(StandardCharsets.UTF_8));
            exchange.close();
        });
        server.start();
        HttpURLConnection connection = service.download(11, "old.log");
        try {
            assertEquals('o', connection.getInputStream().read());
        } finally {
            connection.disconnect();
        }
    }

    @Test
    void daemonSetRoutingRequiresOptInAndNumericNodeAddress() {
        properties.getAgents().clear();
        row.setHostIp("127.0.0.1");
        assertEquals("PATH_ONLY", service.list(7).get(0).getAccessStatus());
        properties.getNodeAgent().setEnabled(true);
        for (String ip : new String[] {null, "", "node.example.org", "127.0.0.1/other", "127.0.0.1:18090"}) {
            row.setHostIp(ip);
            assertEquals(
                    ip == null ? "ADDRESS_MISSING" : "PATH_ONLY",
                    service.list(7).get(0).getAccessStatus());
        }
    }

    @Test
    void rejectsUnknownFilesAndTraversalBeforeContactingNode() {
        for (String name : new String[] {"../passwd", "folder\\old.log", "old.log\r\n", "other.log"}) {
            assertThrows(ResponseStatusException.class, () -> service.download(11, name));
        }
    }

    @Test
    void rejectsMissingTenantAndForeignExecution() {
        TenantContextHolder.clear();
        assertEquals(
                HttpStatus.FORBIDDEN,
                assertThrows(ResponseStatusException.class, () -> service.list(7))
                        .getStatus());
        TenantContextHolder.set(2);
        when(instances.selectOne(any())).thenReturn(null);
        assertEquals(
                HttpStatus.NOT_FOUND,
                assertThrows(ResponseStatusException.class, () -> service.list(7))
                        .getStatus());
    }

    @Test
    void reportsGoneForADeletedPreviouslyIndexedFile() throws Exception {
        server.createContext("/download", exchange -> {
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
        });
        server.start();
        assertEquals(
                HttpStatus.GONE,
                assertThrows(ResponseStatusException.class, () -> service.download(11, "old.log"))
                        .getStatus());
    }

    @Test
    void fillsHostIpAfterSchedulingAndDoesNotEraseItOnPartialStatus() throws Exception {
        io.fabric8.kubernetes.api.model.Pod pod = new io.fabric8.kubernetes.api.model.PodBuilder()
                .withNewMetadata()
                .withUid("uid")
                .withName("tm")
                .addToLabels("component", "taskmanager")
                .endMetadata()
                .withNewSpec()
                .withNodeName("worker-a")
                .endSpec()
                .withNewStatus()
                .withPhase("Pending")
                .endStatus()
                .build();
        java.lang.reflect.Method method = JobLogService.class.getDeclaredMethod(
                "recordPod", JobInstance.class, String.class, String.class, io.fabric8.kubernetes.api.model.Pod.class);
        method.setAccessible(true);
        JobInstance instance = new JobInstance();
        instance.setId(7);
        instance.setTenantId(1);
        method.invoke(service, instance, "app", "default", pod);
        assertEquals(null, row.getHostIp());
        pod.getStatus().setHostIP("10.0.0.2");
        method.invoke(service, instance, "app", "default", pod);
        assertEquals("10.0.0.2", row.getHostIp());
        pod.setStatus(null);
        method.invoke(service, instance, "app", "default", pod);
        assertEquals("10.0.0.2", row.getHostIp());
    }

    @Test
    void pendingDoesNotImplyMissingLogsAfterAnEarlierRun() {
        server.createContext("/logs", exchange -> {
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
        });
        server.start();
        row.setFilesJson("[]");
        row.setLifecycleJson("{\"phase\":\"Pending\",\"containers\":[]}");
        assertEquals("NOT_STARTED", service.list(7).get(0).getAccessStatus());
        row.setLifecycleJson("{\"phase\":\"Pending\",\"runHistory\":{\"start\":{\"status\":\"TERMINATED\"}}}");
        assertEquals("MISSING", service.list(7).get(0).getAccessStatus());
    }

    @Test
    void repairsOldAddressFromKubernetesNodeInternalIp() {
        io.fabric8.kubernetes.client.KubernetesClient client =
                mock(io.fabric8.kubernetes.client.KubernetesClient.class);
        io.fabric8.kubernetes.client.dsl.NonNamespaceOperation<
                        io.fabric8.kubernetes.api.model.Node,
                        io.fabric8.kubernetes.api.model.NodeList,
                        io.fabric8.kubernetes.client.dsl.Resource<io.fabric8.kubernetes.api.model.Node>>
                nodes = mock(io.fabric8.kubernetes.client.dsl.NonNamespaceOperation.class);
        io.fabric8.kubernetes.client.dsl.Resource<io.fabric8.kubernetes.api.model.Node> resource =
                mock(io.fabric8.kubernetes.client.dsl.Resource.class);
        when(client.nodes()).thenReturn(nodes);
        when(nodes.withName("worker-a")).thenReturn(resource);
        when(resource.get())
                .thenReturn(new io.fabric8.kubernetes.api.model.NodeBuilder()
                        .withNewStatus()
                        .addNewAddress()
                        .withType("InternalIP")
                        .withAddress("10.0.0.3")
                        .endAddress()
                        .endStatus()
                        .build());
        service.repairNodeAddresses(7, client);
        assertEquals("10.0.0.3", row.getHostIp());
    }

    @Test
    void replacementPodsKeepTheirActualVolumeAndOriginalPathAcrossModeChanges() {
        row.setApplicationId("meter");
        row.setPodUid("uid2");
        row.setPodName("meter-tm");
        row.setNamespace("test");
        io.fabric8.kubernetes.api.model.PodBuilder pod = new io.fabric8.kubernetes.api.model.PodBuilder()
                .withNewSpec().addNewContainer().withName("flink-main-container")
                .addNewVolumeMount().withName("dinky-job-logs").withMountPath("/opt/flink/log")
                .withSubPathExpr("older/$(DINKY_LOG_NS)/$(DINKY_LOG_APP)/$(DINKY_LOG_UID)_$(DINKY_LOG_POD)")
                .endVolumeMount().endContainer().addNewVolume().withName("dinky-job-logs")
                .withNewPersistentVolumeClaim().withClaimName("flink-logs")
                .endPersistentVolumeClaim().endVolume().endSpec();
        properties.setMode("AGENT");
        properties.setNfsSubdir("new");
        service.assignStorage(row, pod.build(), properties);
        org.junit.jupiter.api.Assertions.assertEquals("NFS", row.getStorageMode());
        org.junit.jupiter.api.Assertions.assertEquals("older/test/meter/uid2_meter-tm", row.getRelativeDir());
        properties.setMode("NFS");
        properties.setDirectoryTemplate("new/{uid}");
        pod.editSpec().editFirstVolume().withName("logs").withPersistentVolumeClaim(null)
                .withNewHostPath().withPath("/old-logs").endHostPath().endVolume()
                .editFirstContainer().editFirstVolumeMount().withName("logs")
                .withSubPathExpr("$(APP_ID)/$(POD_UID)_$(POD_NAME)").endVolumeMount().endContainer().endSpec();
        service.assignStorage(row, pod.build(), properties);
        org.junit.jupiter.api.Assertions.assertEquals("AGENT", row.getStorageMode());
        org.junit.jupiter.api.Assertions.assertEquals("/old-logs/meter/uid2_meter-tm", row.getHostLogDir());
    }

    @Test
    void disabledStorageDoesNotExposeCachedFiles() {
        properties.setEnabled(false);
        assertThrows(ResponseStatusException.class, () -> service.list(7));
        assertThrows(ResponseStatusException.class, () -> service.download(11, "old.log"));
    }
}
