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
import org.dinky.gateway.config.GatewayConfig;
import org.dinky.gateway.config.K8sConfig;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Collections;
import java.util.HashMap;
import java.util.UUID;

import org.springframework.stereotype.Component;

import io.fabric8.kubernetes.api.model.Container;
import io.fabric8.kubernetes.api.model.ContainerBuilder;
import io.fabric8.kubernetes.api.model.EnvVar;
import io.fabric8.kubernetes.api.model.EnvVarBuilder;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodSpec;
import io.fabric8.kubernetes.api.model.Volume;
import io.fabric8.kubernetes.api.model.VolumeBuilder;
import io.fabric8.kubernetes.api.model.VolumeMount;
import io.fabric8.kubernetes.api.model.VolumeMountBuilder;
import io.fabric8.kubernetes.client.utils.Serialization;
import lombok.RequiredArgsConstructor;

/** Resolve the opt-in template once at submission. Never put credentials in a Pod or job history. */
@Component
@RequiredArgsConstructor
public class JobLogPodTemplate {
    static final String MANAGED = "dinky.apache.org/job-logs";
    static final String VOLUME = "dinky-job-logs";
    static final String SUBMISSION = "dinky.apache.org/log-submission";
    private static final String INIT = "dinky-prepare-logs";
    private static final String LOGS = "/opt/flink/log";
    private final JobLogSettingsService settings;

    public void configure(GatewayConfig gateway) {
        K8sConfig k8s = gateway.getKubernetesConfig();
        if (k8s == null || k8s.getPodTemplate() == null || !k8s.getPodTemplate().contains(MANAGED)) return;
        Pod pod = Serialization.unmarshal(k8s.getPodTemplate(), Pod.class);
        if (pod.getMetadata() == null || pod.getMetadata().getAnnotations() == null
                || !"managed".equals(pod.getMetadata().getAnnotations().get(MANAGED))) return;
        JobLogProperties cfg = settings.current();
        if (!cfg.isEnabled()) return;
        if (!blank(k8s.getJmPodTemplate()) || !blank(k8s.getTmPodTemplate())) {
            throw new IllegalArgumentException("Managed job logs require a common Pod template, without separate JM/TM overrides");
        }
        // The init process mounts the entire log volume. A job must never select its image.
        if (blank(cfg.getInitImage())) throw new IllegalArgumentException("Missing trusted log initializer image");
        mount(pod, cfg, cfg.getInitImage(), cfg.getInitPullPolicy());
        pod.getMetadata().setAnnotations(new HashMap<>(pod.getMetadata().getAnnotations()));
        pod.getMetadata().getAnnotations().put(SUBMISSION, UUID.randomUUID().toString());
        k8s.setPodTemplate(Serialization.asJson(pod));
    }

    static String submission(String template) {
        if (template == null || !template.contains(SUBMISSION)) return null;
        Pod pod = Serialization.unmarshal(template, Pod.class);
        return pod.getMetadata().getAnnotations().get(SUBMISSION);
    }

    static String application(GatewayConfig gateway, String fallback) {
        String actual = gateway.getFlinkConfig() == null ? null : gateway.getFlinkConfig().getJobName();
        return blank(actual) ? fallback : actual;
    }

    private static <T> List<T> safe(List<T> list) {
        return list == null ? Collections.emptyList() : list;
    }

    private static boolean blank(String value) {
        return value == null || value.trim().isEmpty();
    }

    private static EnvVar field(String name, String fieldPath) {
        return new EnvVarBuilder().withName(name).withNewValueFrom()
                .withNewFieldRef().withApiVersion("v1").withFieldPath(fieldPath)
                .endFieldRef().endValueFrom().build();
    }

    static void mount(Pod pod, JobLogProperties cfg, String image, String policy) {
        PodSpec spec = pod.getSpec();
        if (spec == null) throw new IllegalArgumentException("Missing Pod spec");
        Container main = safe(spec.getContainers()).stream().filter(c -> "flink-main-container".equals(c.getName()))
                .findFirst().orElseThrow(() -> new IllegalArgumentException("Missing flink-main-container"));
        if (safe(spec.getVolumes()).stream().anyMatch(v -> VOLUME.equals(v.getName()))
                || safe(main.getVolumeMounts()).stream().anyMatch(v -> LOGS.equals(v.getMountPath())
                        || (LOGS + "/").equals(v.getMountPath()) || VOLUME.equals(v.getName()))
                || safe(spec.getInitContainers()).stream().anyMatch(c -> INIT.equals(c.getName()))
                || safe(main.getEnv()).stream().anyMatch(v -> v.getName() != null && v.getName().startsWith("DINKY_LOG_"))) {
            throw new IllegalArgumentException("Managed logs conflict with an existing Flink log mount or reserved name");
        }
        boolean nfs = "NFS".equals(cfg.getMode());
        String sub = nfs && !blank(cfg.getNfsSubdir()) ? cfg.getNfsSubdir() + "/" : "";
        String path = sub + cfg.getDirectoryTemplate();
        String clean = path.replace("{app}", "app").replace("{uid}", "uid")
                .replace("{pod}", "pod").replace("{namespace}", "ns");
        if (!path.contains("{uid}") || !clean.matches("[A-Za-z0-9_./-]+")
                || Arrays.stream(clean.split("/", -1)).anyMatch(s -> s.isEmpty() || s.equals("..") || s.equals("."))) {
            throw new IllegalArgumentException("Unsafe log directory template");
        }
        String expr = path.replace("{app}", "$(DINKY_LOG_APP)").replace("{pod}", "$(DINKY_LOG_POD)")
                .replace("{namespace}", "$(DINKY_LOG_NS)").replace("{uid}", "$(DINKY_LOG_UID)");
        List<EnvVar> vars = Arrays.asList(field("DINKY_LOG_APP", "metadata.labels['app']"),
                field("DINKY_LOG_UID", "metadata.uid"), field("DINKY_LOG_POD", "metadata.name"),
                field("DINKY_LOG_NS", "metadata.namespace"));
        List<EnvVar> env = new ArrayList<>(safe(main.getEnv()));
        env.addAll(vars);
        main.setEnv(env);

        VolumeBuilder volume = new VolumeBuilder().withName(VOLUME);
        if (nfs) {
            volume.withNewPersistentVolumeClaim().withClaimName(cfg.getNfsClaim()).endPersistentVolumeClaim();
        } else {
            volume.withNewHostPath().withPath(cfg.getRootPath()).withType("DirectoryOrCreate").endHostPath();
        }
        List<Volume> volumes = new ArrayList<>(safe(spec.getVolumes()));
        volumes.add(volume.build());
        spec.setVolumes(volumes);
        List<VolumeMount> mounts = new ArrayList<>(safe(main.getVolumeMounts()));
        mounts.add(new VolumeMountBuilder().withName(VOLUME).withMountPath(LOGS).withSubPathExpr(expr).build());
        main.setVolumeMounts(mounts);

        // Only fixed variable names and validated literals enter the init command.
        String relative = expr.replace("$(", "${").replace(")", "}");
        String script = "test -n \"$DINKY_LOG_APP\" && test -n \"$DINKY_LOG_UID\" || exit 1\n"
                + "umask 027\ndir=\"/logs/" + relative + "\"\nmkdir -p \"$dir\"\n"
                + (nfs ? "test -w \"$dir\"" : "chown 9999:9999 \"$dir\"");
        List<Container> init = new ArrayList<>(safe(spec.getInitContainers()));
        init.add(new ContainerBuilder().withName(INIT).withImage(image).withImagePullPolicy(policy)
                .withCommand("/bin/sh", "-ec").withArgs(script).withEnv(vars)
                .withNewSecurityContext().withRunAsUser(nfs ? 9999L : 0L).withRunAsGroup(9999L)
                .withAllowPrivilegeEscalation(false).endSecurityContext()
                .addNewVolumeMount().withName(VOLUME).withMountPath("/logs").endVolumeMount().build());
        spec.setInitContainers(init);
    }
}
