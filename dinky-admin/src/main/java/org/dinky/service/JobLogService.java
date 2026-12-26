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
import org.dinky.context.TenantContextHolder;
import org.dinky.data.enums.GatewayType;
import org.dinky.data.model.ext.JobInfoDetail;
import org.dinky.data.model.job.JobInstance;
import org.dinky.data.model.job.JobLogPod;
import org.dinky.gateway.config.GatewayConfig;
import org.dinky.gateway.config.K8sConfig;
import org.dinky.mapper.JobInstanceMapper;
import org.dinky.mapper.JobLogPodMapper;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Function;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import com.alibaba.fastjson2.JSON;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.google.common.net.InetAddresses;

import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.Volume;
import io.fabric8.kubernetes.api.model.VolumeMount;
import io.fabric8.kubernetes.client.Config;
import io.fabric8.kubernetes.client.DefaultKubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClient;
import lombok.extern.slf4j.Slf4j;

@Slf4j
@Service
public class JobLogService {
    private final JobLogSettingsService settings;
    private final JobLogNfsReader nfs;
    private final JobLogPodMapper mapper;
    private final JobInstanceMapper instanceMapper;
    private final Executor executor;
    private final Set<Integer> pending = ConcurrentHashMap.newKeySet();

    public JobLogService(
            JobLogSettingsService settings,
            JobLogNfsReader nfs,
            JobLogPodMapper mapper,
            JobInstanceMapper instanceMapper,
            @Qualifier("jobLogExecutor") Executor executor) {
        this.settings = settings;
        this.nfs = nfs;
        this.mapper = mapper;
        this.instanceMapper = instanceMapper;
        this.executor = executor;
    }

    /** Called before terminal-state handling; failure must not change job monitoring. */
    public void collect(JobInfoDetail info) {
        if (!pending.add(info.getId())) {
            return;
        }
        try {
            executor.execute(() -> {
                try {
                    if (settings.current().isEnabled()) collectNow(info);
                } catch (RuntimeException e) {
                    log.warn("Job log settings unavailable; skipped collection for instance {}", info.getId());
                } finally {
                    pending.remove(info.getId());
                }
            });
        } catch (RejectedExecutionException e) {
            pending.remove(info.getId());
            log.debug("Log collector is busy; defer instance {} to its next refresh", info.getId());
        }
    }

    private GatewayConfig kubernetesGateway(JobInfoDetail info) {
        if (info.getClusterInstance() == null
                || !GatewayType.get(info.getClusterInstance().getType()).isKubernetesApplicationMode()) {
            return null;
        }
        GatewayConfig gateway =
                info.getHistory() == null || info.getHistory().getConfigJson() == null
                        ? null
                        : info.getHistory().getConfigJson().getGatewayConfig();
        if (gateway == null && info.getClusterConfiguration() != null) {
            gateway = GatewayConfig.build(info.getClusterConfiguration().getConfig());
        }
        return gateway == null || gateway.getKubernetesConfig() == null ? null : gateway;
    }

    private KubernetesClient nodeClient(K8sConfig k8s) {
        JobLogProperties properties = settings.current();
        Config config =
                k8s.getKubeConfig() == null || k8s.getKubeConfig().trim().isEmpty()
                        ? Config.autoConfigure(null)
                        : Config.fromKubeconfig(k8s.getKubeConfig());
        config.setConnectionTimeout(properties.getConnectTimeoutMs());
        config.setRequestTimeout(properties.getReadTimeoutMs());
        return new DefaultKubernetesClient(config);
    }

    private void collectNow(JobInfoDetail info) {
        try {
            TenantContextHolder.set(info.getInstance().getTenantId());
            GatewayConfig gateway = kubernetesGateway(info);
            if (gateway == null) return;
            K8sConfig k8s = gateway.getKubernetesConfig();
            Map<String, String> options = new HashMap<>(k8s.getConfiguration());
            if (gateway.getFlinkConfig() != null) {
                options.putAll(gateway.getFlinkConfig().getConfiguration());
            }
            String namespace = options.getOrDefault("kubernetes.namespace", "default");
            String application = JobLogPodTemplate.application(gateway,
                    options.getOrDefault("kubernetes.cluster-id", info.getClusterInstance().getName()));
            String submission = JobLogPodTemplate.submission(k8s.getPodTemplate());
            Set<String> observed = new HashSet<>();
            try (KubernetesClient client = nodeClient(k8s)) {
                for (Pod pod : client.pods()
                        .inNamespace(namespace)
                        .withLabel("app", application)
                        .list()
                        .getItems()) {
                    String observedSubmission = pod.getMetadata().getAnnotations() == null ? null
                            : pod.getMetadata().getAnnotations().get(JobLogPodTemplate.SUBMISSION);
                    if (!Objects.equals(submission, observedSubmission)) continue;
                    // Reusing an application name must not attach Pods from an earlier submission.
                    if (info.getHistory() != null
                            && info.getHistory().getStartTime() != null
                            && pod.getMetadata().getCreationTimestamp() != null) {
                        Instant submitted = info.getHistory()
                                .getStartTime()
                                .atZone(ZoneId.systemDefault())
                                .toInstant();
                        if (Instant.parse(pod.getMetadata().getCreationTimestamp())
                                .isBefore(submitted.minusSeconds(5))) {
                            continue;
                        }
                    }
                    LocalDateTime finished = info.getInstance().getFinishTime();
                    if (finished != null
                            && finished.getYear() > 1970
                            && pod.getMetadata().getCreationTimestamp() != null
                            && Instant.parse(pod.getMetadata().getCreationTimestamp())
                                    .isAfter(finished.atZone(ZoneId.systemDefault())
                                            .toInstant())) {
                        continue;
                    }
                    observed.add(pod.getMetadata().getUid());
                    recordPod(info.getInstance(), application, namespace, pod);
                }
            }
            for (JobLogPod old : mapper.selectList(new LambdaQueryWrapper<JobLogPod>()
                    .eq(JobLogPod::getTenantId, info.getInstance().getTenantId())
                    .eq(JobLogPod::getJobInstanceId, info.getId()))) {
                if (!observed.contains(old.getPodUid()) && old.getLifecycleJson() != null) {
                    com.alibaba.fastjson2.JSONObject evidence = JSON.parseObject(old.getLifecycleJson());
                    evidence.put("present", false);
                    old.setLifecycleJson(evidence.toJSONString());
                    mapper.updateById(old);
                }
            }
            list(info.getInstance().getId());
        } catch (Exception e) {
            log.warn(
                    "Could not snapshot log locations for job instance {}: {}",
                    info.getId(),
                    e.getClass().getSimpleName());
        } finally {
            TenantContextHolder.clear();
        }
    }

    private synchronized void recordPod(JobInstance instance, String application, String namespace, Pod pod) {
        if (pod.getSpec() == null || pod.getSpec().getNodeName() == null) {
            return; // Wait until scheduling has assigned a real node.
        }
        Map<String, String> labels = pod.getMetadata().getLabels();
        String component = labels == null ? "" : labels.get("component");
        if (!"jobmanager".equals(component) && !"taskmanager".equals(component)) {
            return;
        }
        JobLogPod row = mapper.selectOne(new LambdaQueryWrapper<JobLogPod>()
                .eq(JobLogPod::getTenantId, instance.getTenantId())
                .eq(JobLogPod::getJobInstanceId, instance.getId())
                .eq(JobLogPod::getPodUid, pod.getMetadata().getUid()));
        boolean insert = row == null;
        if (insert) {
            row = new JobLogPod();
            row.setTenantId(instance.getTenantId());
            row.setJobInstanceId(instance.getId());
            row.setFlinkJobId(instance.getJid());
            row.setApplicationId(application);
            row.setNamespace(namespace);
            row.setRole("jobmanager".equals(component) ? "JM" : "TM");
            row.setPodUid(pod.getMetadata().getUid());
            row.setPodName(pod.getMetadata().getName());
            assignStorage(row, pod, settings.current());
            row.setFilesJson("[]");
            row.setFirstSeen(LocalDateTime.now());
        }
        // Scheduling can precede hostIP assignment. Never erase known routing information.
        row.setNodeName(pod.getSpec().getNodeName());
        if (pod.getStatus() != null
                && pod.getStatus().getHostIP() != null
                && !pod.getStatus().getHostIP().isEmpty()) {
            row.setHostIp(pod.getStatus().getHostIP());
        }
        Map<String, Object> evidence = new HashMap<>();
        Map<String, Object> runHistory = new HashMap<>();
        if (row.getLifecycleJson() != null) {
            com.alibaba.fastjson2.JSONObject previous = JSON.parseObject(row.getLifecycleJson());
            if (previous.getJSONObject("runHistory") != null) {
                runHistory.putAll(previous.getJSONObject("runHistory"));
            }
        }
        evidence.put("runHistory", runHistory);
        evidence.put("present", true);
        evidence.put("deleting", pod.getMetadata().getDeletionTimestamp() != null);
        if (pod.getStatus() != null) {
            evidence.put("phase", pod.getStatus().getPhase());
            evidence.put("reason", pod.getStatus().getReason());
            evidence.put("containers", pod.getStatus().getContainerStatuses());
            evidence.put("initContainers", pod.getStatus().getInitContainerStatuses());
            if (pod.getStatus().getContainerStatuses() != null) {
                for (io.fabric8.kubernetes.api.model.ContainerStatus container :
                        pod.getStatus().getContainerStatuses()) {
                    if ("flink-main-container".equals(container.getName())) {
                        rememberRun(runHistory, container.getLastState());
                        rememberRun(runHistory, container.getState());
                    }
                }
            }
        }
        row.setLifecycleJson(JSON.toJSONString(evidence));
        row.setLastSeen(LocalDateTime.now());
        if (insert) {
            mapper.insert(row); // Persist identity even if the file service is temporarily unavailable.
        } else {
            mapper.updateById(row);
        }
    }

    private static void rememberRun(Map<String, Object> history, io.fabric8.kubernetes.api.model.ContainerState state) {
        if (state == null) return;
        Map<String, Object> run = new HashMap<>();
        String started;
        if (state.getTerminated() != null) {
            started = state.getTerminated().getStartedAt();
            run.put("status", "TERMINATED");
            run.put("exitCode", state.getTerminated().getExitCode());
            run.put("reason", state.getTerminated().getReason());
            run.put("finishedAt", state.getTerminated().getFinishedAt());
        } else if (state.getRunning() != null) {
            started = state.getRunning().getStartedAt();
            run.put("status", "RUNNING");
        } else return;
        if (started != null) history.put(started, run);
    }

    private static boolean isNfs(JobLogPod row) {
        return "NFS".equals(row.getStorageMode());
    }

    private static Path nfsRoot(JobLogProperties cfg, JobLogPod row) {
        Path root = Paths.get(cfg.getNfsMount());
        if (!root.isAbsolute() || root.getNameCount() == 0 || !root.equals(root.normalize())) {
            throw new IllegalArgumentException("Invalid log mount");
        }
        if (row.getStorageSubdir() == null || row.getStorageSubdir().isEmpty()) return root;
        Path resolved = root.resolve(row.getStorageSubdir());
        if (Paths.get(row.getStorageSubdir()).isAbsolute() || !resolved.startsWith(root)
                || !resolved.normalize().equals(resolved)) {
            throw new IllegalArgumentException("Invalid relative log directory");
        }
        return resolved;
    }

    // Freeze the source on first sight. A new default must never redirect an existing Pod.
    void assignStorage(JobLogPod row, Pod pod, JobLogProperties cfg) {
        String mode = cfg.getMode();
        String template = cfg.getDirectoryTemplate();
        String subdir = cfg.getNfsSubdir();
        Volume mounted = pod.getSpec().getVolumes().stream()
                .filter(v -> JobLogPodTemplate.VOLUME.equals(v.getName())).findFirst().orElse(null);
        if (mounted != null) {
            // The actual volume also covers replacement TMs created after a configuration change.
            mode = mounted.getPersistentVolumeClaim() != null ? "NFS" : "AGENT";
            String expr = pod.getSpec().getContainers().stream()
                    .filter(c -> "flink-main-container".equals(c.getName()))
                    .flatMap(c -> c.getVolumeMounts().stream())
                    .filter(m -> JobLogPodTemplate.VOLUME.equals(m.getName()))
                    .map(VolumeMount::getSubPathExpr).filter(Objects::nonNull)
                    .findFirst().orElseThrow(() -> new IllegalArgumentException("Missing managed log path"));
            template = expr.replace("$(DINKY_LOG_APP)", "{app}").replace("$(DINKY_LOG_NS)", "{namespace}")
                    .replace("$(DINKY_LOG_POD)", "{pod}").replace("$(DINKY_LOG_UID)", "{uid}");
            if (!template.contains("{uid}") || !template.matches("[A-Za-z0-9_./{}-]+")
                    || java.util.Arrays.stream(template.split("/", -1))
                            .anyMatch(part -> part.isEmpty() || part.equals(".") || part.equals(".."))) {
                throw new IllegalArgumentException("Invalid managed log path");
            }
            // When the configured subdirectory changed since submission, use the complete expression.
            if ("NFS".equals(mode) && subdir != null && !subdir.isEmpty() && template.startsWith(subdir + "/")) {
                template = template.substring(subdir.length() + 1);
            } else {
                subdir = "";
            }
        } else {
            // A pre-existing, non-managed template can outlive multiple default changes.
            // Recognize the original Dinky HostPath and its actual Downward API expression.
            for (Volume volume : pod.getSpec().getVolumes()) {
                if (volume.getHostPath() == null) continue;
                for (io.fabric8.kubernetes.api.model.Container container : pod.getSpec().getContainers()) {
                    if (!"flink-main-container".equals(container.getName())) continue;
                    for (VolumeMount mount : container.getVolumeMounts()) {
                        if (Objects.equals(volume.getName(), mount.getName())
                                && "/opt/flink/log".equals(mount.getMountPath())
                                && "$(APP_ID)/$(POD_UID)_$(POD_NAME)".equals(mount.getSubPathExpr())) {
                            String dir = row.getApplicationId() + "/" + row.getPodUid() + "_" + row.getPodName();
                            row.setRelativeDir(dir);
                            row.setStorageMode("AGENT");
                            row.setHostLogDir(volume.getHostPath().getPath() + "/" + dir);
                            return;
                        }
                    }
                }
            }
            List<JobLogPod> prior = mapper.selectList(new LambdaQueryWrapper<JobLogPod>()
                    .eq(JobLogPod::getTenantId, row.getTenantId())
                    .eq(JobLogPod::getJobInstanceId, row.getJobInstanceId())
                    .orderByAsc(JobLogPod::getId).last("LIMIT 1"));
            if (!prior.isEmpty() && prior.get(0).getStorageMode() != null) {
                mode = prior.get(0).getStorageMode();
                subdir = prior.get(0).getStorageSubdir();
            }
        }
        row.setStorageMode(mode);
        row.setStorageSubdir(isNfs(row) ? subdir : null);
        String directory = template.replace("{app}", row.getApplicationId())
                .replace("{namespace}", row.getNamespace())
                .replace("{uid}", row.getPodUid())
                .replace("{pod}", row.getPodName());
        row.setRelativeDir(directory);
        String base = isNfs(row) ? nfsRoot(cfg, row).toString()
                : mounted != null && mounted.getHostPath() != null ? mounted.getHostPath().getPath() : cfg.getRootPath();
        row.setHostLogDir(base + "/" + directory);
    }

    public JobInstance authorizedInstance(Integer id) {
        Object tenant = TenantContextHolder.get();
        if (tenant == null || !settings.current().isEnabled()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        JobInstance instance = instanceMapper.selectOne(
                new LambdaQueryWrapper<JobInstance>().eq(JobInstance::getId, id).eq(JobInstance::getTenantId, tenant));
        if (instance == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        return instance;
    }

    public List<JobLogPod> list(Integer instanceId) {
        return list(instanceId, null);
    }

    public List<JobLogPod> list(Integer instanceId, Function<JobInstance, JobInfoDetail> details) {
        JobInstance instance = authorizedInstance(instanceId);
        List<JobLogPod> rows = mapper.selectList(new LambdaQueryWrapper<JobLogPod>()
                .eq(JobLogPod::getTenantId, instance.getTenantId())
                .eq(JobLogPod::getJobInstanceId, instanceId)
                .orderByAsc(JobLogPod::getId));
        // Older records may predate host IP collection. Resolve only those, without polling Flink.
        JobLogProperties properties = settings.current();
        if (details != null && properties.getNodeAgent().isEnabled()
                && rows.stream().anyMatch(row -> !isNfs(row) && row.getHostIp() == null
                        && row.getNodeName() != null && resolveAgent(row) == null)) {
            try {
                GatewayConfig gateway = kubernetesGateway(details.apply(instance));
                if (gateway != null) {
                    try (KubernetesClient client = nodeClient(gateway.getKubernetesConfig())) {
                        repairNodeAddresses(instance, rows, client);
                    }
                }
            } catch (RuntimeException e) {
                log.debug("Cannot resolve historical node addresses for instance {}", instanceId, e);
            }
        }
        for (JobLogPod row : rows) {
            row.setFiles(
                    row.getFilesJson() == null
                            ? Collections.emptyList()
                            : JSON.parseArray(row.getFilesJson(), JobLogPod.LogFile.class));
            if (isNfs(row)) {
                try {
                    Path root = nfsRoot(properties, row);
                    List<JobLogPod.LogFile> files = nfs.list(root, row.getRelativeDir());
                    row.setHostLogDir(root.resolve(row.getRelativeDir()).toString());
                    indexFiles(row, files);
                } catch (NoSuchFileException e) {
                    row.setAccessStatus(notObservedStarted(row) ? "NOT_STARTED" : "MISSING");
                } catch (IOException | RuntimeException e) {
                    row.setAccessStatus("UNAVAILABLE");
                }
                continue;
            }
            if (resolveAgent(row) == null) {
                row.setAccessStatus(
                        properties.getNodeAgent().isEnabled() && row.getHostIp() == null
                                ? "ADDRESS_MISSING"
                                : "PATH_ONLY");
                continue;
            }
            HttpURLConnection connection = null;
            try {
                connection = connect(row, "/logs?directory=" + encode(row.getRelativeDir()));
                int status = connection.getResponseCode();
                String originalDirectory = row.getRelativeDir();
                String uid = row.getPodUid();
                if (status == 404 && uid != null && uid.matches("[a-fA-F0-9]{8}(-[a-fA-F0-9]{4}){3}-[a-fA-F0-9]{12}")) {
                    String alternateDirectory = originalDirectory.contains(uid)
                            ? originalDirectory.replace(uid, uid.replace('-', '_'))
                            : originalDirectory.replace(uid.replace('-', '_'), uid);
                    if (!originalDirectory.equals(alternateDirectory)) {
                        connection.disconnect();
                        connection = connect(row, "/logs?directory=" + encode(alternateDirectory));
                        status = connection.getResponseCode();
                        if (status == 200) {
                            row.setRelativeDir(alternateDirectory);
                            row.setHostLogDir(properties.getRootPath() + "/" + alternateDirectory);
                        }
                    }
                }
                if (status == 404) {
                    row.setAccessStatus(notObservedStarted(row) ? "NOT_STARTED" : "MISSING");
                } else if (status != 200) {
                    row.setAccessStatus("UNAVAILABLE");
                } else {
                    try (InputStream input = connection.getInputStream()) {
                        List<JobLogPod.LogFile> files = org.dinky.utils.JsonUtils.objectMapper.readValue(
                                input, new TypeReference<List<JobLogPod.LogFile>>() {});
                        indexFiles(row, files);
                    }
                }
            } catch (Exception e) {
                row.setAccessStatus("UNAVAILABLE"); // Keep the last successful file snapshot.
            } finally {
                if (connection != null) {
                    connection.disconnect();
                }
            }
        }
        return rows;
    }

    private void indexFiles(JobLogPod row, List<JobLogPod.LogFile> files) {
        row.setFiles(files);
        row.setFilesJson(JSON.toJSONString(files));
        mapper.update(null, new LambdaUpdateWrapper<JobLogPod>()
                .eq(JobLogPod::getTenantId, row.getTenantId())
                .eq(JobLogPod::getId, row.getId())
                .set(JobLogPod::getFilesJson, row.getFilesJson())
                .set(JobLogPod::getHostLogDir, row.getHostLogDir())
                .set(JobLogPod::getRelativeDir, row.getRelativeDir()));
        row.setAccessStatus(files.isEmpty() ? "EMPTY" : "AVAILABLE");
    }

    static boolean notObservedStarted(JobLogPod row) {
        if (row.getLifecycleJson() == null) return false;
        if (row.getFilesJson() != null && !JSON.parseArray(row.getFilesJson()).isEmpty()) return false;
        com.alibaba.fastjson2.JSONObject evidence = JSON.parseObject(row.getLifecycleJson());
        com.alibaba.fastjson2.JSONObject history = evidence.getJSONObject("runHistory");
        if (history != null && !history.isEmpty()) return false;
        if (!"Pending".equals(evidence.getString("phase"))) return false;
        com.alibaba.fastjson2.JSONArray containers = evidence.getJSONArray("containers");
        if (containers != null) {
            for (int i = 0; i < containers.size(); i++) {
                com.alibaba.fastjson2.JSONObject container = containers.getJSONObject(i);
                for (String key : new String[] {"state", "lastState"}) {
                    com.alibaba.fastjson2.JSONObject state = container.getJSONObject(key);
                    if (state != null && (state.containsKey("running") || state.containsKey("terminated"))) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    /** Resolve old scheduled Pods only through the execution's Kubernetes cluster, never by DNS guessing. */
    public void repairNodeAddresses(Integer instanceId, KubernetesClient client) {
        JobInstance instance = authorizedInstance(instanceId);
        List<JobLogPod> rows = mapper.selectList(new LambdaQueryWrapper<JobLogPod>()
                .eq(JobLogPod::getTenantId, instance.getTenantId())
                .eq(JobLogPod::getJobInstanceId, instanceId));
        repairNodeAddresses(instance, rows, client);
    }

    private void repairNodeAddresses(JobInstance instance, List<JobLogPod> rows, KubernetesClient client) {
        Map<String, String> addresses = new HashMap<>();
        for (JobLogPod row : rows) {
            if (isNfs(row) || row.getHostIp() != null || row.getNodeName() == null) continue;
            if (!addresses.containsKey(row.getNodeName())) {
                io.fabric8.kubernetes.api.model.Node node =
                        client.nodes().withName(row.getNodeName()).get();
                String address = null;
                if (node != null && node.getStatus() != null && node.getStatus().getAddresses() != null) {
                    for (io.fabric8.kubernetes.api.model.NodeAddress candidate :
                            node.getStatus().getAddresses()) {
                        if ("InternalIP".equals(candidate.getType())
                                && InetAddresses.isInetAddress(candidate.getAddress())) {
                            address = candidate.getAddress();
                            break;
                        }
                    }
                }
                addresses.put(row.getNodeName(), address);
            }
            if (addresses.get(row.getNodeName()) != null) {
                row.setHostIp(addresses.get(row.getNodeName()));
                mapper.update(
                        null,
                        new LambdaUpdateWrapper<JobLogPod>()
                                .eq(JobLogPod::getId, row.getId())
                                .eq(JobLogPod::getTenantId, instance.getTenantId())
                                .isNull(JobLogPod::getHostIp)
                                .set(JobLogPod::getHostIp, row.getHostIp()));
            }
        }
    }

    public JobLogPod authorizedPod(Integer id) {
        Object tenant = TenantContextHolder.get();
        if (tenant == null || !settings.current().isEnabled()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        JobLogPod row = mapper.selectOne(
                new LambdaQueryWrapper<JobLogPod>().eq(JobLogPod::getId, id).eq(JobLogPod::getTenantId, tenant));
        if (row == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        authorizedInstance(row.getJobInstanceId());
        return row;
    }

    private HttpURLConnection openAgentFile(JobLogPod row, String fileName) throws IOException {
        return connect(row, "/download?directory=" + encode(row.getRelativeDir()) + "&file=" + encode(fileName));
    }

    public HttpURLConnection download(Integer id, String fileName) throws IOException {
        return open(id, fileName, 0, 0);
    }

    public HttpURLConnection open(Integer id, String fileName, long offset, int limit) throws IOException {
        return open(id, fileName, offset, limit, null);
    }

    public HttpURLConnection open(Integer id, String fileName, long offset, int limit, String fileId)
            throws IOException {
        JobLogPod row = authorizedPod(id);
        if (fileName == null
                || fileName.isEmpty()
                || fileName.contains("/")
                || fileName.contains("\\")
                || fileName.contains("\r")
                || fileName.contains("\n")
                || fileName.contains("\0")
                || fileName.equals(".")
                || fileName.equals("..")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        List<JobLogPod.LogFile> knownFiles = row.getFilesJson() == null
                ? Collections.emptyList()
                : JSON.parseArray(row.getFilesJson(), JobLogPod.LogFile.class);
        JobLogPod.LogFile expected = knownFiles.stream()
                .filter(file -> Objects.equals(fileName, file.getName()))
                .findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        if (fileId != null && !fileId.equals(expected.getFileId())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Log rotated, refresh the file list");
        }
        if (isNfs(row)) {
            return nfs.open(nfsRoot(settings.current(), row), row.getRelativeDir(), expected, offset, limit);
        }
        return openLocal(row, expected, offset, limit);
    }

    private HttpURLConnection openLocal(JobLogPod row, JobLogPod.LogFile expected, long offset, int limit)
            throws IOException {
        String fileName = expected.getName();
        HttpURLConnection connection = openAgentFile(row, fileName);
        try {
            if (limit > 0) {
                String range = offset < 0 ? "-" + limit : offset + "-" + (offset + limit - 1);
                connection.setRequestProperty("Range", "bytes=" + range);
            }
            int status = connection.getResponseCode();
            if (status != 200 && !(limit > 0 && status == 206)) {
                throw new ResponseStatusException(status == 404 ? HttpStatus.GONE :
                        status == 416 ? HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE : HttpStatus.BAD_GATEWAY);
            }
            if (expected.getFileId() != null
                    && !("\"" + expected.getFileId() + "\"").equals(connection.getHeaderField("ETag"))) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "Log rotated, refresh the file list");
            }
            return connection;
        } catch (IOException | RuntimeException error) {
            connection.disconnect();
            throw error;
        }
    }

    private JobLogProperties.Agent resolveAgent(JobLogPod row) {
        JobLogProperties properties = settings.current();
        JobLogProperties.Agent explicit = properties.getAgents().get(row.getNodeName());
        if (explicit != null) {
            return explicit;
        }
        JobLogProperties.NodeAgent config = properties.getNodeAgent();
        String ip = row.getHostIp();
        if (config == null
                || !config.isEnabled()
                || ip == null
                || !InetAddresses.isInetAddress(ip)
                || config.getPort() < 1
                || config.getPort() > 65535
                || !("http".equals(config.getScheme()) || "https".equals(config.getScheme()))) {
            return null;
        }
        JobLogProperties.Agent agent = new JobLogProperties.Agent();
        agent.setUrl(config.getScheme() + "://" + (ip.contains(":") ? "[" + ip + "]" : ip) + ":" + config.getPort());
        agent.setToken(config.getToken());
        return agent;
    }

    private HttpURLConnection connect(JobLogPod row, String path) throws IOException {
        JobLogProperties.Agent agent = resolveAgent(row);
        if (agent == null || agent.getToken() == null || agent.getToken().isEmpty()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        }
        URI base = URI.create(agent.getUrl());
        if (!("http".equals(base.getScheme()) || "https".equals(base.getScheme())) || base.getHost() == null) {
            throw new IOException("Invalid configured log agent URL");
        }
        HttpURLConnection connection = (HttpURLConnection)
                URI.create(agent.getUrl().replaceAll("/$", "") + path).toURL().openConnection();
        connection.setInstanceFollowRedirects(false);
        JobLogProperties properties = settings.current();
        connection.setConnectTimeout(properties.getConnectTimeoutMs());
        connection.setReadTimeout(properties.getReadTimeoutMs());
        connection.setRequestProperty("Authorization", "Bearer " + agent.getToken());
        return connection;
    }

    private static String encode(String value) throws IOException {
        return URLEncoder.encode(value, StandardCharsets.UTF_8.name());
    }
}
