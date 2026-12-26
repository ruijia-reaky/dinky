# Dinky 1.2.4 历史日志双模式部署

[已有 Dinky 一次接入双模式](existing/README.md) · [1.2.4 部署验收清单](VALIDATION.md)

全新环境可按[管理页面新装步骤](fresh/README.md)创建完整资源。以下步骤适用于已有自研 Dinky、Flink Native Kubernetes Application 的环境。超级管理员在「配置中心 → 全局配置 → 历史日志」选择日志模式。两种模式共用一份 Flink Pod 模板，用户从「运维中心 → 作业列表 → 历史 → 历史日志」读取 JM/TM 的原始文件。

| 模式 | 日志写入位置 | Dinky 读取方式 | 需要部署 |
| --- | --- | --- | --- |
| `AGENT` | Flink 所在节点的 `/data/flink-logs` | 访问原节点只读 Agent | 每个运行 Flink 的节点一份 DaemonSet Pod |
| `NFS` | Flink 命名空间的 `flink-logs` PVC | 从 `/mnt/flink-logs` 只读挂载直接读取 | Flink 专用共享卷和 Dinky 只读挂载 |

只使用一种模式时，完成第 1 节、对应的第 2 或第 3 节和第 4 节即可。需要在页面随时切换时，先一次性准备两种基础设施。切换会影响后续读取和带托管注解的新提交，不会替换运行中的 Pod、移动既有文件或改变旧文件所在位置。

## 准备 1.2.4 镜像

本分支提供源码和模板。以下镜像标签均为示例，需在部署前自行构建并导入，旧版管理端和 Agent 镜像不包含本次全部功能。已部署环境升级前备份数据库、设置密钥、现有配置和镜像版本。

在 1.2.4 仓库根目录按 [离线构建手册](../../offline/BUILD.md) 第 1–3 节准备干净的构建目录和依赖，按 [1.2.4 运行依赖](../README.1.2.4.md) 补齐 Dinky 端的 JDBC、client、planner 与 Scala JAR。使用本分支重新编译前后端，重新复制启动脚本。用以下命令替换手册中对应的镜像构建命令。

```bash
BUILD_DIR="$HOME/dinky-offline-build-1.2.4"
docker build --pull=false -t dinky-offline:1.2.4-dual-logs "$BUILD_DIR/dinky"
docker build --pull=false -t flink-offline:1.18.1-dinky124-run-batches "$BUILD_DIR/flink"
# 仅 AGENT 模式或仍需访问原节点时构建。
docker build --pull=false -t dinky-log-agent:1.2.4-range1 deploy/log-agent
```

核对管理端的 `DINKY_EXTRA_CLASSPATH`，本版客户端位于 `/opt/dinky/extends/flink1.18/dinky/dinky-client-1.18-1.2.4.jar`。Flink 容器中使用同版本的 Application fat JAR。若原节点已部署 Agent，升级原 DaemonSet 并保留现有端口和令牌，避免同一宿主机上重复占用端口。若沿用离线打包流程，给 `deploy/offline/package.py` 传入 `--dinky-image dinky-offline:1.2.4-dual-logs --agent-image dinky-log-agent:1.2.4-range1`。将部署副本中 `.env` 的 `DINKY_IMAGE` 和 `AGENT_IMAGE` 改为相同值。离线脚本原有模板仅覆盖节点 Agent，使用 NFS 时请合并本目录的清单。

## 1. 更新现有 Dinky

- 以下命令在本目录执行，假定已有命名空间 `dinky-system`、`flink-apps`，Dinky Deployment 和容器都名为 `dinky`。沿用已有数据库、服务、集群连接、Flink ServiceAccount 和 RBAC。已有 Dinky 需能在对应作业命名空间发现 JM/TM Pod。
- 示例为离线镜像，采用 `imagePullPolicy: Never`。在各自可能调度到的节点预载 `dinky-offline:1.2.4-dual-logs`、`flink-offline:1.18.1-dinky124-run-batches`。使用 AGENT 时再预载 `dinky-log-agent:1.2.4-range1`。使用私有仓库时统一改镜像地址及拉取策略。
- [01-dinky.patch.yaml](01-dinky.patch.yaml) 是合并到现有 Deployment 的片段。先核对容器和卷名。已有 `data` 卷、`dinky-data` PVC 和 `data` 子目录时直接复用。若缺少 PVC，可按集群存储类调整并应用 [00-dinky-data.yaml](00-dinky-data.yaml)，提前准备 PVC 内的 `data` 子目录，让 Dinky 运行用户有读写权限。原部署的 `prepare-data` 初始化容器已准备此目录时，无需另建；若沿用该初始化容器，需确保其镜像在目标节点可用。
- Dinky 的 `/opt/dinky/data` 单独持久化。未配置外部密钥时，Dinky 首次加密 Agent Token 会使用 `/opt/dinky/data/.job-log-settings.key`。此文件与数据库分开备份，不得放入业务日志共享目录。已有环境请优先保留原路径、PVC、密钥及文件权限。
- 也可以在首次保存 Token **之前**创建可选的 `dinky-log-settings-key` Secret。其 `DINKY_LOG_SETTINGS_KEY` 值为 32 个随机字节经过标准 Base64 编码的单行文本，末尾不带换行。所有副本必须使用同一把密钥。它是 Dinky 加密配置用的密钥，与 Agent 的访问 Token 分开管理；不要将 Agent Token 写进 Dinky Deployment。切换密钥不会自动重加密已保存的 Token。

已有密钥的环境跳过以下生成步骤。首次部署若要使用 Secret，可在受控终端执行：

```bash
umask 077
key_dir=$(mktemp -d)
openssl rand -base64 32 | tr -d '\n' > "$key_dir/settings-key"
kubectl -n dinky-system create secret generic dinky-log-settings-key \
  --from-file=DINKY_LOG_SETTINGS_KEY="$key_dir/settings-key"
```

将密钥存入受控的备份系统后，按现场规范清理临时文件。使用现有 Dinky 配置时，移除旧日志配置中对 Agent Token 环境变量的强制引用。保留其余业务配置。

```bash
kubectl -n dinky-system patch deployment dinky --type=strategic --patch-file=01-dinky.patch.yaml
kubectl -n dinky-system rollout status deployment/dinky
```

## 2. AGENT 模式

1. 若未创建 `dinky-logs` 命名空间，执行 `kubectl create namespace dinky-logs`。确保每台 Flink 节点都允许绑定 TCP 18090，并允许 Dinky 访问相应节点地址。限制其他来源对该端口的访问。
2. 将 32 至 512 字符的随机 Token 写入 Secret。可用 [02-agent-secret.example.yaml](02-agent-secret.example.yaml) 的私有副本，或用以下命令创建。任选一种方式，示例中的空值不能直接使用。将同一 Token 安全交给系统配置中心的管理员，勿提交到版本库。
3. 核对 [03-agent-daemonset.yaml](03-agent-daemonset.yaml) 的节点选择、污点容忍、镜像架构及日志根目录。容器 UID 为 65532，附加组为 9999。Flink 需能写入宿主机日志目录，Agent 需有目录遍历和文件读取权限。若实际目录不同，同步调整 `hostPath.path`、`mountPath`、`LOG_AGENT_ROOT` 和页面 Agent 根目录。

```bash
umask 077
token_dir=$(mktemp -d)
openssl rand -hex 32 | tr -d '\n' > "$token_dir/agent-token"
kubectl -n dinky-logs create secret generic log-agent-token \
  --from-file=LOG_AGENT_TOKEN="$token_dir/agent-token"
kubectl apply -f 03-agent-daemonset.yaml
kubectl -n dinky-logs rollout status daemonset/dinky-log-agent
kubectl -n dinky-logs get pods -l app=dinky-log-agent -o wide
```

在「配置中心 → 全局配置 → 历史日志」开启功能，选择 `AGENT`。根目录填 `/data/flink-logs`，协议选 `http`，端口填节点端口 `18090`，填写同一个 Token。容器内部端口为 `18089`。此示例的 Agent 直接提供 HTTP，跨不受信网络时需另行提供受保护的传输通道。Token 提交并妥善保管后按现场规范清理临时文件。更新 Secret 后需滚动重启 DaemonSet 并同步修改页面 Token。

作业迁移后，旧文件仍在原节点。原节点失联、Agent 不可达或原件已清理时，Dinky 无法读取这份文件。

## 3. NFS 模式

1. 准备一个**仅存放 Flink 文本日志**的 NFS export。预先配置客户端挂载支持、网络访问及目录权限。允许 Flink 运行用户在其中创建和写入自己的目录，Dinky 运行用户只需读取和遍历。核对 `root_squash` 环境的权限，避免通过放宽整个共享盘权限解决目录创建问题。
2. 将 [04-flink-logs-nfs.yaml](04-flink-logs-nfs.yaml) 和 [05-dinky-nfs.patch.yaml](05-dinky-nfs.patch.yaml) 的 `nfs.example.invalid`、`/exports/flink-logs` 替换为**同一个**实际服务和专用导出路径。检查集群内 PV 名称唯一且未被其他应用使用。静态 PV 指定 `ReadWriteMany`、`Retain` 及空存储类，绑定 `flink-apps/flink-logs`。示例容量 100 GiB 是 PV/PVC 绑定声明，实际约束取决于存储服务端。
3. Dinky 与 Flink 分属不同命名空间，Dinky 使用直接 NFS 只读卷，固定挂载到 `/mnt/flink-logs`。不能跨命名空间直接引用作业的 PVC。仅使用 AGENT 时可不应用 NFS 补丁，避免未配置的共享卷导致 Dinky 无法启动。

```bash
kubectl apply -f 04-flink-logs-nfs.yaml
kubectl -n flink-apps get pvc flink-logs
kubectl -n dinky-system patch deployment dinky --type=strategic --patch-file=05-dinky-nfs.patch.yaml
kubectl -n dinky-system rollout status deployment/dinky
kubectl -n dinky-system exec deployment/dinky -c dinky -- sh -ec 'test -r /mnt/flink-logs && test -x /mnt/flink-logs'
```

确认 PVC 状态为 `Bound`，并核对容器实际挂载指向该 export。仅检查目录存在无法确认共享是否正确。在「配置中心 → 全局配置 → 历史日志」开启功能，选择 `NFS`，PVC 名称填 `flink-logs`，子目录默认留空。指定子目录时预先创建可读、可写入作业日志的相对目录，不能使用绝对路径、`..` 或符号链接。挂载根由部署固定。此模式不需要节点 Agent。

## 4. 配置新任务并验收

1. 在配置中心保存目录模板 `{app}/{uid}_{pod}`。将 [06-flink-pod-template.yaml](06-flink-pod-template.yaml) 粘贴到 Dinky 集群配置的公共 Pod 模板框。Flink 镜像与拉取策略放在集群参数中。
2. 新提交使用带 `dinky.apache.org/job-logs: "managed"` 注解的模板时，Dinky 根据已保存的模式注入日志卷和挂载。若已有自定义模板，先保留备份，只在需要接管日志卷的副本上添加注解，并移除冲突的日志挂载、日志卷或重复初始化步骤。保留业务环境变量、资源限制、调度约束和 Checkpoint、HA 存储。未带注解的模板继续使用原有挂载。
3. 在测试任务的 JM 和 TM 实际 Pod YAML 中核对 `flink-main-container` 的 `/opt/flink/log`。AGENT 应指向节点日志根目录，NFS 应引用 `flink-logs` PVC。确认 Log4j 写入 `${sys:log.file}`，两个 Pod 分别落在包含自身 UID 的目录中。
4. 从历史日志页查看该次执行，分别预览并下载一份 JM 和 TM 日志，按原文件核对内容。Pod 终止后，只要 Dinky 仍有记录、日志未被清理且对应存储可达，就应能继续读取。文本日志的保留时间由 Log4j 轮转、节点或共享盘清理策略决定。

## 5. 现场接入与排查

### 一次性部署与页面配置的边界

| 放置位置 | 内容 |
| --- | --- |
| 配置中心 → 全局配置 → 历史日志 | 功能开关、默认模式、目录模板、Agent 令牌、端口、协议、宿主机目录、连接与读取超时、NFS PVC 名称和相对子目录。仅超级管理员可读写配置。 |
| Dinky Deployment | 加密密钥引用或加密密钥文件所在持久卷、用于初始化目录的可信镜像及拉取策略、可选 NFS 只读挂载。 |
| Agent DaemonSet 与 Secret | 每个节点监听的实际端口、只读宿主机挂载和验证请求的令牌。页面更新不会修改 Kubernetes Secret 或重启 DaemonSet。 |
| Flink 通用模板 | 保留状态卷、DNS 等业务设置，增加 `dinky.apache.org/job-logs: managed`。同一个通用模板用于两种模式。 |

新提交使用保存时生效的默认值。单个 Dinky 进程保存后立即更新，其他副本缓存 5 秒。关闭功能会停止新采集、托管挂载和日志访问，已有记录和文件保留。保存 Agent 时令牌留空会沿用原值，切到 NFS 后同样保留。API 只返回令牌是否存在及来源，保存的令牌用 AES-GCM 加密，密钥需要另外备份。不要在通用配置、Pod 模板、SQL 或前端工程中写入真实令牌。生产请为 Dinky 配置 HTTPS、限制 Agent 端口访问，并把集群凭据、Pod 模板、可选镜像的管理权限限制在可信管理员范围内。

`01-dinky.patch.yaml` 中 `DINKY_JOBLOGS_INITIMAGE` 指定可信的目录初始化镜像。需要 `/bin/sh`、`mkdir`、`chown`，示例镜像以 UID/GID 9999 运行 Flink。初始化容器仅在 Agent 模式下使用 UID 0 设置专用 Pod 目录属主。NFS 模式使用 UID 9999。更换 Flink 镜像时核对运行用户、镜像架构及写日志的目录。不要让作业使用者自定义有整卷权限的初始化镜像。

### NFS 的 root_squash 与 subPathExpr

若遇到 `CreateContainerConfigError: failed to prepare subPath for volumeMount "dinky-job-logs"`，请检查 kubelet 以映射用户访问 NFS 的权限，即使初始化容器已创建正确目录。只检查 Flink 用户能否写文件不足以证明实际 Pod 能启动。

在支持 POSIX ACL 的 Linux NFS 服务端，可参考以下权限。示例仅用于**新建的专用空日志目录**，不要对已有业务目录、共享根、Checkpoint 或 HA 目录递归修改。先确认 UID/GID 9999 和匿名映射 UID 65534 与现场一致。若 NFS 设备使用其他 ACL 机制，在存储端设置等价权限。

```bash
LOG_EXPORT=/exports/flink-logs
install -d -o 9999 -g 9999 -m 0770 "$LOG_EXPORT"
setfacl -m u:65534:r-x,d:u:65534:--x "$LOG_EXPORT"
getfacl -n "$LOG_EXPORT"
```

- 卷根目录允许映射用户列目录和穿越，子目录继承穿越权限。不要给映射用户文件读取或写入权限。这个示例保留了 `root_squash`。
- 如果失败的 Pod 已经创建日志子目录，默认 ACL 不会追溯到旧目录。逐级检查实际应用目录和 Pod 目录，仅对确认属于该作业的目录补充穿越权限。修复后观察 kubelet 重试。
- 配置中心的绿色状态表示 Dinky 进程能读到该目录。仍需检查 Pod 的 PVC、写权限及终端日志文件是否实际增长。管理端挂载需保持只读。
- Dinky 和 Flink 应始终指向同一专用日志共享。切换 PVC 或更换服务端前需单独迁移原文件并保留相对路径。页面不会搬迁旧数据。仅配置 NFS 模式时无须部署 Agent。两类历史并存时保留旧节点 Agent 和原共享卷。

### 从原 HostPath 模板迁移

1. 复制已有集群配置，保留原作业使用的版本。将复制版的公共 Pod 模板设为托管，删除原日志专用的 `prepare-logs` 初始化步骤、`/opt/flink/log` 挂载及对应日志卷，清除仅供该挂载使用的旧变量。继续保留 `/opt/flink/state`、ServiceAccount、业务环境变量等内容。
2. 选择公共模板接管时，不再同时指定独立 JM/TM 模板。提交时 Dinky 会生成独立提交标识，读取时按实例和 Pod UID 找到原日志。文件轮转与 JM/TM 重建分别保留批次及 Pod 归属。未接管的自定义模板不会被自动替换，需要自行保证日志实际位置与读取设置一致。
3. 页面默认目录为 `{app}/{uid}_{pod}`。示例的 Agent 根目录为 `/data/flink-logs`，NFS 根目录为 `/mnt/flink-logs`。目录模板必须保留 `{uid}`，还支持 `{namespace}`。使用同一套配置的集群需使用一致的根路径及端口。历史 Agent 访问继续使用当前有效的 Agent 认证参数。
4. 现场升级先备份数据库、Dinky 密钥和配置。新版本含 MySQL、PostgreSQL、H2 三份 Flyway 迁移。旧日志位置默认标记为 AGENT，增加一张单行全局配置表。检查迁移成功后再进入配置页面。
5. 本指南针对自研 1.2.4 和 Flink 1.18.1。Flink HistoryServer 如出现 `S3FileSystemFactory` 类缺失，请检查 `/opt/flink/opt/flink-s3-fs-presto-1.18.1.jar` 在管理端类路径中。本分支的启动脚本会在该文件可读且管理端 lib 目录尚无同名文件时将其加入类路径。历史日志读取本身不使用 S3 或 MinIO。
