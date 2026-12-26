# Dinky Application 历史日志

**1.2.4 双模式版** 支持在「配置中心 → 全局配置 → 历史日志」选择 Agent 或 NFS。请先阅读[已有 Dinky 增量接入](dual-mode/existing/README.md)、[双模式接入与切换](dual-mode/README.md)或[从零创建 Kubernetes 资源](dual-mode/fresh/README.md)。下文保留旧版手动部署 Agent 的兼容说明。

执行记录保存每个 JM/TM 的 Pod UID、节点、来源及目录。页面展示日志文件、启动批次、预览与下载入口。读取通过节点 Agent 或只读共享卷完成，原 Flink REST 服务和 Pod 退出后仍可查阅留存的文件。

请先核对 [1.2.4 运行依赖](README.1.2.4.md)及[历史日志使用与验收步骤](Dinky-1.2.4-历史日志使用与验收.md)。本分支提供源码和模板，需自行构建镜像。下文的早期测试记录仅覆盖旧版 Agent 功能。

## 旧版手动部署 Agent

1. 编译并部署包含本次修改的 Dinky。Flyway 自动建立 `dinky_job_log_pod`；MySQL、PostgreSQL 和 H2 脚本均已提供。
2. 每个可能运行 Flink Pod 的节点使用 Python 3 部署 `log_agent.py`；只有 Python 2 的旧机器可通过 Python 3 容器运行文件服务。
3. 配置 `LOG_AGENT_ROOT=/data/flink-logs`、`LOG_AGENT_BIND=<节点内网IP>`、`LOG_AGENT_PORT=18089` 和随机生成的 `LOG_AGENT_TOKEN`（至少 32 字符）。不要使用服务器或数据库密码作为 Agent Token。
4. 使用 `log-agent.service`，按系统修改 `User/Group`，通过专门组授予日志目录读取权限，避免 world-writable 权限。环境文件权限设为 0600。
5. 将 `application-job-logs.example.yml` 合并到 Dinky 配置中。agents 的 key 必须与 `Pod.spec.nodeName` 完全相同。只允许 Dinky 后端访问 Agent；跨信任网络应使用 HTTPS 或内部反向代理。
6. 核对当前 hostPath/subPathExpr。示例模板生成 `{app}/{uid}_{pod}` 目录；实际目录不同时调整 `directory-template`，不能把推算路径当作已经确认存在的文件。
7. 重新提交 Application 作业，打开执行记录的“历史日志”。配置开启前的执行记录不会自动补建。

Kubernetes 采集凭据沿用该次提交的 GatewayConfig/kubeconfig，至少需要指定命名空间的 `pods get/list` 权限。
多个 Kubernetes 集群存在同名节点时，需为不同 Dinky 实例配置独立 Agent 映射；当前映射按节点名称配置，尚不支持同一实例中同名节点的跨集群路由。

### Application Operator 的日志保留配置

Operator 模式同样使用上述索引和节点 Agent。需要确认 Operator 生成的 `log4j-console.properties` 使用追加写入并保留轮转文件，参考 [Operator Helm 日志覆盖示例](operator-values.example.yaml)。Operator 1.9.0 的测试默认配置存在 `appender.rolling.append=false`：实际测试中，取消和删除资源后可能只保留约 1 KB 退出日志。仅验证下载接口返回成功不能证明完整运行正文仍保留。

在 Operator Helm values 中追加 `appender.rolling.append=true` 和启动轮转策略，按原有发布流程更新并确认控制器读取到新配置，再重新提交 Application。不要把已有日志覆盖掉后再期待本功能恢复正文。其他版本先核对实际 appender 名称和日志配置，保留现有权限、网络及 webhook 设置。

1.3.0 开发分支的早期 Agent 测试记录（不含本次 1.2.4 双模式版）

已验证 Operator 1.9.0 + Flink 1.18.1、单节点 ClusterIP：通过 Dinky 提交，JM/TM 建立历史索引，取消并删除 FlinkDeployment/Pod 后，运行期间保存的日志原文仍完整包含在下载结果中。NodePort 与多物理节点不在该次验收范围。

## 数据与权限

- 一次执行与一个 Pod UID 对应一条索引；Pod 重建会增加记录，不覆盖旧 UID。
- 定时采集保存 Pod 身份与可读取的文件清单；页面刷新时重新扫描，发现轮转文件。
- 宿主机目录和文件名分别保存，数据库只存元数据，不存日志正文。
- 同一次 Application 的所有 JM/TM Pod 分别保存，按 Pod UID 区分；不会仅取第一个 TM，也不以当前是否分配到任务过滤。采集周期内已经存在的空闲 TM 同样可以记录。
- UID 从 Kubernetes API 获取，保留标准短横线形式。目录不存在时会尝试该 UID 的下划线形式，找到后保存实际目录；只转换已知 UID，不转换 Pod 名称中的短横线。已有短横线目录优先，不合并两个目录的文件。
- HTTP 接口校验登录、当前租户、所属执行记录及已索引文件名；不接受客户端提供节点 URL 或任意绝对路径。
- 文件服务限制根目录、拒绝路径穿越和符号链接，下载使用固定长度分块读取。
- 文件服务不可达时保留上次文件清单，页面显示不可达；没有配置 Agent 时仍显示路径。
- 日志轮转后若旧文件已删除，下载返回 410。节点或原盘不可用时，节点下载也不可用。
- Dinky 自动清理执行历史时同时清理索引，不删除节点日志文件；文件保留周期由运维单独配置。

## 验证

运行 `python3 test_log_agent.py` 验证鉴权、文件下载、大小、路径穿越、符号链接、轮转文件与文件缺失。
这些独立测试不等价于真实 Kubernetes/Flink CDC 端到端验证。

端到端验收步骤：

1. 以 Kubernetes Application 模式提交实际 Flink CDC JAR，等待 JM/TM 索引及日志文件出现。
2. 下载文件并计算 SHA-256，与节点原文件比较。
3. 让作业进入 FAILED；删除该次 Application 的全部 Pod，确认旧文件仍可下载。
4. 复用同一应用名重新提交，检查新 Pod UID 不会覆盖或混入旧执行记录。
5. 重启 Dinky，确认旧索引可从数据库恢复并继续下载。
6. 停止 Agent、删除测试日志或模拟跨租户请求，确认页面状态和访问控制符合预期。

1.3.0 开发分支的早期 Agent 测试记录（不含本次 1.2.4 双模式版）

已完成 Flink 1.18.1 单节点 Kubernetes Application 端到端验证：作业失败和 Pod 自动删除后下载、Dinky 重启后下载、同名应用多次执行隔离、1 JM + 2 TM、真实空闲 TM，以及 UID 下划线目录回退。下载与宿主机文件做内容校验，浏览器实际保存由人工确认通过，自动化下载完成事件未捕获。Java 服务测试 7 项通过，Linux Agent 测试 7 项通过，前端生产构建通过。MySQL、PostgreSQL 16、H2 的建表及中文注释 SQL 均已执行验证；尚未验证跨物理节点调度。

## 源码入口与迁移

| 范围 | 入口 | 作用 |
| --- | --- | --- |
| 作业监控 | `dinky-admin/.../job/handler/JobRefreshHandler.java` | 在终态处理前异步采集 Pod 元数据 |
| 采集与下载 | `dinky-admin/.../service/JobLogService.java` | 使用实际 `kubernetes.cluster-id` 查询全部 JM/TM，保存索引并代理节点文件流 |
| 配置 | `JobLogProperties.java`、`JobLogExecutorConfig.java` | 功能开关、目录规则、节点 Agent 和独立有界线程池 |
| 接口 | `JobLogController.java` | 查询执行日志文件和下载，沿用登录与租户校验 |
| 数据 | `JobLogPod.java`、`JobLogPodMapper.java`、`MybatisPlusConfig.java` | 日志索引模型、数据库访问和租户隔离 |
| 清理 | `ClearJobHistoryHandler.java` | 清理执行记录时同步清理索引，不删除节点文件 |
| 页面 | `JobHistoryList.tsx`、`HistoryLogs.tsx` | 每次执行的历史日志入口、列表、路径复制及下载链接 |
| 配置页修复 | `ProFormFlinkConfig.tsx`、`DataStudio/model.tsx` | Flink 配置选项为空时避免调用未定义对象的 flatMap |
| 节点服务 | 本目录 `log_agent.py` | 只读列举和流式下载日志，独立于 Pod 生命周期 |

`...` 表示 `src/main/java/org/dinky`。完整文件名以 Git 变更清单为准。

三种数据库都提供 `V20261022.1.3.0__job_log_pod.sql` 建表和 `V20261022.1.3.1__job_log_pod_comments.sql` 中文表/字段注释迁移。后者单独追加，避免修改已经执行的建表迁移校验值。唯一键为 `(tenant_id, job_instance_id, pod_uid)`。

双模式版还需使用本分支的生命周期迁移及 `V20261024.1.3.3__job_log_settings.sql`。版本号属于迁移脚本，应用仍为 1.2.4。

沿用项目现有 Flyway 配置进行增量升级，不要手工写入迁移历史或删除历史校验记录。MySQL/PostgreSQL 的 `R20261022.1.3.0__job_log_pod.sql` 是项目既有命名约定下的人工回退参考，会删除本功能索引；正常升级不要执行。原始宿主机日志不受回退 SQL 影响。

## 手动配置 Agent 的 DaemonSet

以下方案与 [双模式 DaemonSet](dual-mode/03-agent-daemonset.yaml) 使用相同的宿主机端口。每个节点只部署一套，升级时保留原 Secret 和端口映射。

`Dockerfile` 将 Python 3 和 Agent 一起打包，节点无需安装 Python。`daemonset.yaml` 在每个符合条件的 Linux 节点启动一个 Agent；新增节点也由 Kubernetes 自动调度。镜像需发布到节点可访问的私有仓库，或预先导入所有节点（包括后续新增节点）。

```sh
docker build -t dinky-log-agent:1.2.4-range1 .
kubectl create namespace dinky-log-agents
# token 文件应包含至少 32 个随机字符；不要将文件提交到版本库。
kubectl -n dinky-log-agents create secret generic dinky-log-agent-token --from-file=token=./token
kubectl apply -f daemonset.yaml
kubectl -n dinky-log-agents rollout status daemonset/dinky-log-agent
kubectl -n dinky-log-agents get pods -o wide
```

Agent 只读挂载节点 `/data/flink-logs`，以 UID/GID 65532、补充组 9999 运行。目录须可遍历、日志须可读；可通过日志目录的专用组及 setgid/默认 ACL 配置权限，不要为了读取日志改为特权容器。`/healthz` 无需认证且不返回文件信息，其余接口仍需 Bearer Token。无需 Kubernetes API 权限。

容器端口 18089 映射到每个节点的 18090。Dinky 必须能访问节点 IP 的该端口，防火墙仅允许 Dinky 来源。此方案为 HTTP 内网部署；跨不可信网络应增加 TLS 代理并配置 HTTPS。不要创建负载均衡到任意节点的普通 Service，否则会读错节点的本地日志。

私有仓库部署时，修改 `image`，并在 `dinky-log-agents` 命名空间创建镜像拉取 Secret，在 Pod spec 添加 `imagePullSecrets`。每个节点需信任仓库 CA。详见 `../docker/README.history-logs.md`。验证私有仓库时可暂用 `imagePullPolicy: Always` 强制检查清单认证，生产结合不可变标签或 digest 管理。

启用 `application-job-logs.example.yml` 的 `node-agent.enabled` 并设置相同 Token 后，Dinky 使用采集时保存的 Pod `hostIP:18090` 自动访问对应节点。原有 `agents` 显式配置优先，适用于地址映射、TLS 代理或节点 IP 变化。节点 IP 变化后，旧记录仍指向旧 IP，请配置显式映射并确认目标节点保留了原目录。

DaemonSet 只管理加入该 Kubernetes 集群且满足选择器、污点和资源约束的节点；不会自动把其他物理机加入集群。控制节点常见污点已兼容，自定义污点需按实际情况补充 tolerations。日志仍保存在节点磁盘，删除 Agent Pod 不删除日志；节点丢失或磁盘清理后无法靠 DaemonSet 恢复。

## 范围与后续

当前采集接入已有作业刷新任务，使用独立、有界线程池。Pod 若在两个采集周期之间创建并销毁，可能漏掉。
本次实现适合持续运行的 CDC Application；需要覆盖瞬时崩溃时，应增加持久化 Pod Watch/节点元数据补偿，而不能宣称定时采集绝不漏记。

目录规则本身以 Pod UID 隔离；同一 Pod 内的容器重启沿用目录，保留程度取决于 Flink 的日志轮转配置。
本功能展示关联进程日志，不会将多个作业混写的日志切分成单独作业日志。

在 AGENT 模式下，文件列表、预览、单文件下载和打包下载都通过原节点 Agent 读取。数据库仅存储索引和最近一次成功获取的文件信息。节点不可达时保留列表，待节点恢复后刷新。Dinky 不清理日志原件，节点磁盘容量和日志轮转需由运维侧管理。

## Independent JVM run batches (optional Flink image)

A rollover suffix such as `.log.1` is a file-rotation counter, not a restart counter. To distinguish repeated JVM starts in the same Pod, build the optional Flink image from this directory:

```sh
docker build -f Dockerfile.flink-run-logs -t REGISTRY/flink:1.18.1-run-batches .
docker push REGISTRY/flink:1.18.1-run-batches
```

The wrapper preserves the original Flink launcher and exports a new `FLINK_IDENT_STRING` for each invocation: UTC start time plus a random UUID. The Pod UID remains the directory identity. Flink's log and rollover files inherit this run prefix, so rotations stay within the same run and a later restart does not reuse the earlier run's file name. Keep node clocks synchronized. The included image targets Flink 1.18.1; validate the launcher path and behavior before using another base image.

Update the Agent image and Dinky backend/frontend together, then use the new Flink image for new or upgraded Applications. Configure namespace-local registry pull credentials in both JM/TM Pod templates. The Agent reports `runId` and UTC `runStarted` per file. Dinky keeps observed Kubernetes container start/exit evidence across restarts in `lifecycle_json`, added by migration `V20261023.1.3.2`.

The history drawer shows each run's UTC-derived local display time, immutable ID, Pod-local ordering, run state and file type. Multiple files with the same run ID belong to one JVM run. A Pod-local ordinal reflects the runs still retained in that Pod directory; deleting earlier files can change the ordinal, so use the immutable run ID for references. Replaced Pods remain separate by UID, and parallel TaskManagers are not mistaken for sequential restarts.

Exit status is shown only when Kubernetes evidence was captured. Missing events remain unknown. Old filenames cannot be retrospectively assigned a restart sequence. Rollover retention still applies within each run; whole-run retention and disk-capacity policies must be configured separately. The Agent does not delete logs.


## 重启后的执行与日志状态

历史日志窗口直接显示本次执行的文件列表。需要核对当前 Application 时，可单独调用 `/api/jobInstance/logFiles/execution?jobInstanceId=...`。只有当前 JM Pod UID 与该执行已采集的 JM UID 相符时才返回关联结果。同名 Application 缺少身份依据时返回 `APPLICATION_UNVERIFIED`。接口保留原执行的 Job ID、状态和日志索引。

无 HA 的 Native Application 在 JM 重启后可能重新执行入口并产生新 Job ID。`JOB_ID_CHANGED` 只表示观察到不同 ID，无法据此判定是否从 checkpoint 恢复。查询不会创建新的提交记录或改变原执行的 UNKNOWN 状态。

Pod 已调度但尚未分配 hostIP 时，后续采集会补齐地址。启用节点 Agent 后，查询文件列表时仅对缺少 IP 且没有显式 Agent 映射的旧记录，使用该次提交的 kubeconfig 按节点名补查 InternalIP。补查需要集群级 `nodes get` 权限。缺少权限时仍可查看已索引的文件，已有地址的下载不受影响。节点 IP 改变时使用显式 Agent 映射。节点同名重建不能恢复原节点磁盘数据。

文件服务确认目录不存在且最后生命周期为 Pending、没有已采集运行/退出证据和已知文件时，显示“未观察到启动”；其他 404 显示“目录不存在”。这不等于证明从未启动，短暂运行可能被采样漏掉。初始化容器的状态与原因保存在 lifecycle_json 并展示在详情中。没有 Agent 映射时仍可查看路径，推算路径不保证实际存在。

生产 Native Application 应按所用 Flink 版本配置 Kubernetes HA，并让 JM/TM 访问同一个持久化恢复存储。例如 Flink 1.18 可使用 `high-availability.type: kubernetes`、`high-availability.storageDir: <持久化 URI>`、`state.checkpoints.dir: <持久化 URI>`，同时为 Flink ServiceAccount 授予 HA ConfigMap 所需权限。目录中的占位符必须替换为已验证的实际存储；仅配置固定 Job ID 或只有 checkpoint 文件都不能代替 HA。配置修改需在独立作业验证 JM/节点故障后 Job ID 与恢复 checkpoint，再安排现有作业迁移，不能将无 HA 重跑当作恢复成功。

HA 配置依据：[Apache Flink 1.18 Kubernetes HA Services](https://nightlies.apache.org/flink/flink-docs-release-1.18/docs/deployment/ha/kubernetes_ha/)。

主列表保留独立的 Flink Job ID 和状态列，可使用工具栏手动刷新。历史日志窗口可单独开启每 5 秒刷新文件列表，预览或查看详情时暂停刷新。

## 离线打包与 Kubernetes 部署

早期 Agent 模板、公用 `.env.example`、每节点导入脚本及中文使用手册见 [deploy/offline](../offline/README.md)，从源码构建和打包见 [BUILD.md](../offline/BUILD.md)。真实 `.env` 与镜像归档不提交仓库。
