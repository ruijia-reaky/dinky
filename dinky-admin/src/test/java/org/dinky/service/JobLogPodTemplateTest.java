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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.dinky.configure.JobLogProperties;
import org.dinky.gateway.config.GatewayConfig;
import org.dinky.gateway.config.K8sConfig;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import io.fabric8.kubernetes.api.model.Container;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.Volume;
import io.fabric8.kubernetes.api.model.VolumeMount;
import io.fabric8.kubernetes.client.utils.Serialization;

class JobLogPodTemplateTest {
    private static final String TEMPLATE = "apiVersion: v1\nkind: Pod\nmetadata:\n"
            + "  name: flink-pod-template\n  annotations:\n    dinky.apache.org/job-logs: managed\n"
            + "spec:\n  containers:\n    - name: flink-main-container\n";
    private static final String IMAGE = "flink-offline:1.18.1-dinky124-run-batches";
    private final GatewayConfig gateway = new GatewayConfig();
    private final K8sConfig k8s = new K8sConfig();
    private final JobLogProperties cfg = new JobLogProperties();
    private final JobLogSettingsService settings = mock(JobLogSettingsService.class);
    private final JobLogPodTemplate template = new JobLogPodTemplate(settings);

    @BeforeEach
    void prepare() {
        gateway.setKubernetesConfig(k8s);
        gateway.getFlinkConfig().getConfiguration().put("kubernetes.container.image", "untrusted-job-image");
        gateway.getFlinkConfig().getConfiguration().put("kubernetes.container.image.pull-policy", "Never");
        cfg.setEnabled(true);
        cfg.setInitImage(IMAGE);
        cfg.setInitPullPolicy("Never");
        cfg.getNodeAgent().setToken("must-not-be-in-a-pod");
        when(settings.current()).thenReturn(cfg);
        k8s.setPodTemplate(TEMPLATE);
    }

    private Pod apply() {
        template.configure(gateway);
        assertFalse(k8s.getPodTemplate().contains("must-not-be-in-a-pod"));
        return Serialization.unmarshal(k8s.getPodTemplate(), Pod.class);
    }

    @Test
    void minimalAgentTemplateInjectsHostPathAndDownwardApi() {
        Pod pod = apply();
        assertTrue(JobLogPodTemplate.submission(k8s.getPodTemplate()).length() == 36);
        Volume volume = pod.getSpec().getVolumes().get(0);
        assertEquals("/data/flink-logs", volume.getHostPath().getPath());
        assertEquals("DirectoryOrCreate", volume.getHostPath().getType());
        assertNull(volume.getPersistentVolumeClaim());
        Container main = pod.getSpec().getContainers().get(0);
        assertEquals(4, main.getEnv().size());
        assertTrue(main.getEnv().stream().anyMatch(v -> "DINKY_LOG_UID".equals(v.getName())
                && "metadata.uid".equals(v.getValueFrom().getFieldRef().getFieldPath())));
        VolumeMount mount = main.getVolumeMounts().get(0);
        assertEquals(volume.getName(), mount.getName());
        assertEquals("/opt/flink/log", mount.getMountPath());
        assertEquals("$(DINKY_LOG_APP)/$(DINKY_LOG_UID)_$(DINKY_LOG_POD)", mount.getSubPathExpr());
        Container init = pod.getSpec().getInitContainers().get(0);
        assertEquals(IMAGE, init.getImage());
        assertEquals("Never", init.getImagePullPolicy());
        assertEquals(0L, init.getSecurityContext().getRunAsUser().longValue());
        assertTrue(init.getArgs().get(0).contains("chown"));
    }

    @Test
    void nfsTemplateHandlesEmptyListsWithAndWithoutSubdirectory() {
        cfg.setMode("NFS");
        for (String subdir : new String[] {"", "team/logs"}) {
            cfg.setNfsSubdir(subdir);
            k8s.setPodTemplate(TEMPLATE + "      env: []\n      volumeMounts: []\n  volumes: []\n  initContainers: []\n");
            Pod pod = apply();
            Volume volume = pod.getSpec().getVolumes().get(0);
            assertNull(volume.getHostPath());
            assertEquals("flink-logs", volume.getPersistentVolumeClaim().getClaimName());
            String expected = (subdir.isEmpty() ? "" : subdir + "/")
                    + "$(DINKY_LOG_APP)/$(DINKY_LOG_UID)_$(DINKY_LOG_POD)";
            assertEquals(expected, pod.getSpec().getContainers().get(0).getVolumeMounts().get(0).getSubPathExpr());
            Container init = pod.getSpec().getInitContainers().get(0);
            assertEquals(9999L, init.getSecurityContext().getRunAsUser().longValue());
            assertFalse(init.getArgs().get(0).contains("chown"));
        }
    }

    @Test
    void unmanagedDisabledOrAbsentTemplateStaysUnmodified() {
        for (String source : new String[] {null, "", TEMPLATE.replace("managed", "manual"),
                TEMPLATE.replace("dinky.apache.org/job-logs", "example.org/annotation")}) {
            k8s.setPodTemplate(source);
            template.configure(gateway);
            assertEquals(source, k8s.getPodTemplate());
        }
        cfg.setEnabled(false);
        k8s.setPodTemplate(TEMPLATE);
        template.configure(gateway);
        assertEquals(TEMPLATE, k8s.getPodTemplate());
    }

    @Test
    void rejectsConflictingMountsAndReservedNamesWithoutChangingInput() {
        for (String suffix : new String[] {
                "      volumeMounts: [{name: legacy, mountPath: /opt/flink/log/}]\n",
                "      env: [{name: DINKY_LOG_UID, value: invalid}]\n",
                "  volumes: [{name: dinky-job-logs, emptyDir: {}}]\n",
                "  initContainers: [{name: dinky-prepare-logs}]\n"}) {
            k8s.setPodTemplate(TEMPLATE + suffix);
            assertThrows(IllegalArgumentException.class, () -> template.configure(gateway));
            assertEquals(TEMPLATE + suffix, k8s.getPodTemplate());
        }
    }

    @Test
    void rejectsEmptyContainersOverridesAndDirectoryTraversal() {
        k8s.setPodTemplate(TEMPLATE.replace("containers:\n    - name: flink-main-container", "containers: []"));
        assertThrows(IllegalArgumentException.class, () -> template.configure(gateway));
        k8s.setPodTemplate(TEMPLATE);
        k8s.setTmPodTemplate(TEMPLATE);
        assertThrows(IllegalArgumentException.class, () -> template.configure(gateway));
        k8s.setTmPodTemplate(null);
        cfg.setDirectoryTemplate("../{uid}");
        assertThrows(IllegalArgumentException.class, () -> template.configure(gateway));
    }
}
