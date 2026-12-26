# 通过 Kubernetes 管理页面新装 Dinky 历史日志双模式版

以下示例使用 Linux/amd64、Kubernetes 和 MySQL。请先按[镜像准备步骤](../README.md)自行构建本分支的 1.2.4 双模式镜像。已有自研 Dinky 的现场请先看[升级与配置指南](../README.md)，按需合并片段，避免重复创建服务、覆盖旧模板或更换已有数据卷。

## 1. 准备

- 确认 MySQL 库已建，账号有 Dinky 表的初始化和升级权限。现有库须先备份。准备 `dinky-system`、`flink-apps` 两个命名空间。需要 Agent 时再准备 `dinky-logs`。
- 预载 Dinky 和 Flink 镜像。使用 Agent 时还需 Agent 镜像。示例使用 `imagePullPolicy: Never`，需在每台候选节点导入对应镜像。可替换为内网仓库地址，按需改为 `IfNotPresent`。Dinky 和目录初始化镜像引用均需一致更新。
- 需要 NFS 时，先按上级指南第 3、5 节准备专用日志目录，核对映射用户、UID、ACL 和客户端挂载能力。
- 以下清单在管理页面「创建资源 → YAML」逐份粘贴，或用 `kubectl apply -f 文件名`。不要直接对整个目录执行 apply。替换示例地址、命名空间和空的密码字段。仓库中仅保存模板。

## 2. 依次创建资源

| 步骤 | 文件或操作 | 说明 |
| --- | --- | --- |
| 1 | 本目录 `03` 至 `06` | Dinky 与 Flink 服务账号和作业命名空间 Role、RoleBinding。 |
| 2 | 按需使用本目录 `07` 和 `08` | 仅针对已有 Agent 记录缺少节点 IP 时的节点地址补查，可跳过。 |
| 3 | 本目录 `09-dinky-secret.example.yaml`、`10-dinky-config.yaml` | 在管理页面填写实际 MySQL 配置。Dinky Secret 不含 Agent Token。 |
| 4 | 上级目录 [00-dinky-data.yaml](../00-dinky-data.yaml) | 默认存储类须可用，已有同名 PVC 时复用。加密密钥可在首次保存前按上级指南第 1 节单独创建 Secret。 |
| 5A | 需要 Agent 时，在 `dinky-logs` 创建 [02 Agent Secret](../02-agent-secret.example.yaml) 和 [03 DaemonSet](../03-agent-daemonset.yaml) | 使用随机令牌，建议 64 位十六进制字符串。同一令牌稍后由管理员在 Dinky 页面输入。 |
| 5B | 需要 NFS 时，使用 [04 NFS PV 与 PVC](../04-flink-logs-nfs.yaml) | 文件含两份对象，若界面只支持单对象，按 `---` 拆开，先 PV 后 PVC。把服务器和目录改成现场值。 |
| 6 | 以下两份 Deployment 只用一份 | 仅 Agent 用 [12-dinky.yaml](12-dinky.yaml)。NFS 或双模式用 [12-dinky-with-nfs.yaml](12-dinky-with-nfs.yaml)，替换其中 NFS 地址与路径，与 5B 保持一致。 |
| 7 | [13-dinky-service.yaml](13-dinky-service.yaml) | NodePort 示例为 30889，有冲突时换为可用端口。检查 Deployment 就绪和数据库迁移日志。 |

## 3. 在 Dinky 中使用

1. 以超级管理员登录 `http://节点地址:30889/#/settings/globalsetting`，在「配置中心 → 全局配置 → 历史日志」启用并选择模式。仅使用 NFS 时留空 Agent 令牌。先准备好两套基础设施，后续可在页面直接切换。
2. 进入「注册中心」的集群配置，创建 Kubernetes Application 配置，参考 [flink-parameters.txt](flink-parameters.txt)。选择 Flink 1.18，示例镜像的配置目录为 `/opt/flink/conf`，依赖目录为 `/opt/flink/lib`，应用启动 JAR 为 `local:///opt/flink/usrlib/dinky-app.jar`，入口类为 `org.dinky.app.MainApp`。1.2.4 启动器需要读取任务数据库，确认作业命名空间能访问该数据库。集群 ID 对每次并行运行的应用必须唯一。把配置中心复制的通用模板粘到 Flink 公共 Pod 模板框中，也可用 [06-flink-pod-template.yaml](../06-flink-pod-template.yaml)。该模板无需在 Kubernetes 中单独创建。
3. 用 [validation.sql](validation.sql) 建立演示任务，选择该集群配置并提交。SQL 使用 Flink 内置 datagen 和 blackhole，会持续运行，验证后可在 Dinky 正常停止。要自动结束，在 datagen 属性中增加 `'number-of-rows' = '1300',`。
4. 在「运维中心 → 作业列表 → 历史 → 历史日志」选择实际执行批次。核对来源列、JM/TM、Pod 名和启动批次，再预览和下载。切换默认来源后检查旧执行仍可读。当原节点或共享存储已不可达时，页面无法提供已丢失的源文件。
5. 这套示例只配置日志读写，生产已有的 Flink HA、Checkpoint、资源限额、网络策略和 TLS 请继续沿用。Dinky 单副本使用的 RWO 数据卷可能有节点亲和性，日志切换不会调整其调度策略。
