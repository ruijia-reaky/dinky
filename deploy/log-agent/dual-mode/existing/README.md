# 已有 Dinky 接入 Agent 和 NFS 历史日志

适用场景为自研 Dinky 1.2.4 已部署在 Kubernetes，现有 Flink Kubernetes Application 作业可以提交。使用已有数据库、Service、数据卷及作业权限。以下按管理页面操作编写。本指南使用增量清单。镜像由部署环境提供。

**先确认版本。** 用超级管理员打开「配置中心 → 全局配置」，应能看到「历史日志」及「节点 Agent / NFS 共享存储」两个选项。开源原版和早期单模式版缺少这套功能。此时先备份数据库、密钥、工作负载 YAML 和集群配置，在第 3 步一起升级到自研双模式版，核对启动参数、现有配置和数据库迁移结果。请先[自行构建镜像](../README.md)，示例管理端标签为 `dinky-offline:1.2.4-dual-logs`。合并片段保留原镜像，升级时需一并修改镜像引用。已有两套基础设施且管理端已挂载 NFS 时可直接看第 4、5 步。

**不要对本目录整体执行 apply。** 本页编号按操作顺序排列。01 至 04 和 07 复用上级目录的通用清单，文件名以链接为准。06 是已有 Dinky 的合并片段，07 只贴到 Flink 集群配置，08 是测试 SQL。

## 先替换现场值

| 示例值 | 在哪里改 |
|---|---|
| `dinky-system` | 已有 Dinky 命名空间。修改 05，编辑 06 时进入这个命名空间。 |
| `flink-apps` | 实际 JM/TM 所在的命名空间。03 的 claimRef 和 04 的 metadata 要同时修改。若作业与 Dinky 都在 `pulse`，上述两个命名空间都用 `pulse`。 |
| `dinky-logs` | Agent 所在的命名空间。可单独新建或复用已有空间，01、02 必须一致。 |
| `dinky` | 06 的 containers 中填写已有的 Dinky **容器名**。使用命令时还要核对工作负载的类型和名称。 |
| `nfs.example.invalid`、`/exports/flink-logs` | 替换 03 和 06 中的 NFS 服务器及同一个专用导出目录。 |
| `/data/flink-logs` | 节点上已有日志根目录可沿用。02 的 hostPath、只读 mountPath、LOG_AGENT_ROOT 及页面根目录需一致。 |

示例镜像适用于 Linux/amd64，拉取策略 `Never` 要求每个候选节点预载镜像。也可在 02、06 和 Flink 集群配置中分别改成内网仓库地址及合适的拉取策略。ARM 现场需要对应架构的镜像，不能仅改节点选择器。Flink 镜像要向 `/opt/flink/log` 写文件。示例使用 UID/GID 9999，受信任的初始化镜像需要 sh、mkdir、chown。核对 Dinky 有目标命名空间 Pod 查询权限。

## 1. 配置节点 Agent

1. 在 Kubernetes 管理页进入 Agent 命名空间。创建 Secret，粘贴 [01 · Agent 令牌示例](../02-agent-secret.example.yaml)，在管理页面私下填入 `LOG_AGENT_TOKEN`。建议用 `openssl rand -hex 32` 独立生成 64 个十六进制字符，安全保存，稍后还要在 Dinky 页面填写同一值。已有 Agent 时可直接复用原 Secret。
2. 在同一命名空间创建 DaemonSet，使用 [02 · Agent DaemonSet](../03-agent-daemonset.yaml)。核对镜像、节点选择、污点、宿主机路径和权限。Agent 只读挂载，附加组 9999 需要目录穿越和文件读取权限。托管 Agent 模式的初始化容器需允许以 UID 0 设置目录属主。
3. 对照 Flink 的候选节点逐一检查 Agent Ready。从 Dinky 网络访问 `http://节点IP:18090/healthz`，应收到成功响应。18090 是宿主机端口，18089 是容器端口。限制 Agent 访问来源，示例使用 HTTP，生产需保护令牌传输。修改 Agent Secret 后要滚动更新 DaemonSet，并在 Dinky 同步令牌。

## 2. 给 Flink 准备 NFS 写入卷

先准备一个各节点都能挂载的 NFS 专用日志目录，和 HA、Checkpoint 目录分开。Flink 运行用户要能写入，Dinky 运行用户要能读取和遍历。检查各候选节点有 NFS 客户端。

1. 集群存储管理中使用 [03 · NFS 清单的第一份对象](../04-flink-logs-nfs.yaml) 创建 PV，先确认名称未被占用。示例为 RWX、Retain。
2. 在 JM/TM 所在的命名空间使用 [04 · 同一清单中 `---` 之后的第二份对象](../04-flink-logs-nfs.yaml) 创建 PVC `flink-logs`，确认状态为 `Bound`。如果已有指向同一专用目录的可写 RWX PVC，可跳过 03、04，在页面填写实际 PVC 名称。多命名空间部署要为各作业命名空间准备同名且指向同一目录的 PVC，每份静态 PVC 需对应独立 PV。

**现场排查** 若初始化容器已建好目录，但主容器提示 `failed to prepare subPath`，检查 NFS 的 root_squash 映射权限。映射用户可能需要卷根读和穿越权限，新子目录继承穿越权限。以下示例只适用于支持 POSIX ACL、Flink 用户为 9999、映射用户为 65534 的新空目录。先按现场身份核对，已有目录不要直接套用。

```bash
LOG_EXPORT=/exports/flink-logs
install -d -o 9999 -g 9999 -m 0770 "$LOG_EXPORT"
setfacl -m u:65534:r-x,d:u:65534:--x "$LOG_EXPORT"
getfacl -n "$LOG_EXPORT"
```

## 3. 一次更新已有 Dinky

1. 首次使用时，在 **Dinky 命名空间**创建 [05-dinky-settings-key.example.yaml](05-dinky-settings-key.example.yaml)。用 `openssl rand -base64 32` 生成新的单行文本，填到 `stringData.DINKY_LOG_SETTINGS_KEY`，妥善备份。这把密钥只用于加密数据库里的 Agent 令牌，**不得与 01 共用**。使用 Secret 后，日志加密不需要额外的 Dinky 数据 PVC。
2. 已有密钥时沿用原来源和值。如果已使用持久卷内的 `/opt/dinky/data/.job-log-settings.key`，继续保留原卷和文件，跳过 05 并从 06 移除 `DINKY_LOG_SETTINGS_KEY` 那一项。切勿用随机新密钥覆盖原密钥。
3. 打开现有工作负载的「编辑 YAML」，参考 [06-dinky-logs.patch.yaml](06-dinky-logs.patch.yaml)，向已有 Dinky 容器合并 env、volumeMounts，向 Pod spec 合并 volumes。每个列表按名称合并，保留业务环境变量、ServiceAccount、原有数据卷、探针等。补丁保留原镜像，旧版需要在同一次编辑里另行更新镜像。Dinky 只读挂载 NFS 到 `/mnt/flink-logs`，无需跨命名空间引用作业 PVC。先确认 NFS 可达，挂载失败会阻碍 Dinky 启动。
4. 保存会更新管理端 Pod，单副本会短暂不可访问。待管理端 Ready，检查数据库迁移成功，确认容器实际挂载源和只读选项。已有日志模式设置后，日常切换无需再更新 Dinky。

已有双模式 Deployment 也可以用以下命令代替第 3、4 步的页面编辑。先在本地副本改好容器名、镜像和 NFS 地址，若工作负载为 StatefulSet 则按实际资源类型操作。

```bash
kubectl -n dinky-system patch deployment dinky --type=strategic --patch-file=06-dinky-logs.patch.yaml --dry-run=server -o name
kubectl -n dinky-system patch deployment dinky --type=strategic --patch-file=06-dinky-logs.patch.yaml
kubectl -n dinky-system rollout status deployment/dinky
```

## 4. Dinky 页面配置一次

**配置中心 → 全局配置 → 历史日志**。超级管理员开启功能，先选节点 Agent 保存令牌，切到 NFS 核对并保存，最后选定日常默认模式。页面保留另一模式已保存的设置。

| 页面字段 | 示例值 |
|---|---|
| 节点 Agent | HTTP，端口 `18090`，根目录 `/data/flink-logs`，令牌与 01 相同。令牌不回显，后续留空保留。 |
| Agent 超时 | 连接 2000 ms，读取 5000 ms |
| NFS | 挂载点 `/mnt/flink-logs` 应显示可读，PVC 名 `flink-logs`，日志子目录留空。子目录如需指定，应预先建好。 |
| 两种模式公用 | 日志目录模板 `{app}/{uid}_{pod}`，必须保留 `{uid}` |

**注册中心 → 集群配置 → Kubernetes Application → 公共 Pod 模板**。建议先复制原集群配置。空模板可直接粘贴 [07 · 公共 Pod 模板](../06-flink-pod-template.yaml)。已有模板时，在现有 `metadata.annotations` 中合并下面这一行。

```yaml
dinky.apache.org/job-logs: "managed"
```

保留 `flink-main-container`、业务参数、状态卷、HA、Checkpoint 和调度配置。移除重复的 `/opt/flink/log` 挂载、对应的旧日志卷和日志初始化步骤，保留其他卷。公共模板托管模式下需清空独立 JM/TM 覆盖模板。Dinky 会自动生成日志挂载、初始化步骤和 Pod UID 变量。07 不在 Kubernetes 页面单独创建。

## 5. 交叉验收

1. 保存 Agent 模式，用上述集群配置运行 [08-check.sql](08-check.sql)。核对实际 JM/TM 的日志卷为 hostPath，记录执行实例 A。
2. 改成 NFS 并保存，用同一公共模板、独立任务名和不同的 `kubernetes.cluster-id` 再运行一次，记为 B。核对实际 JM/TM 挂载为 PVC，且 NFS 中出现各自 UID 对应的目录和有内容的文件。
3. 在「运维中心 → 作业列表 → 历史 → 历史日志」分别查看 A、B。验证能预览、下载、打包，且作业完成、Pod 释放后仍能查询。示例 SQL 生成 1300 条测试数据后结束，写入 blackhole，无需外部业务数据。
4. 恢复期望的全局默认模式，再打开两个历史实例。A 应仍从 Agent 读取，B 应仍从 NFS 读取。保存全局配置影响接下来所有采用托管模板的新提交，验收期间注意其他人的提交。若暂不希望切换默认值，可先在测试环境完成两次提交。

切换不迁移已有文件，不改正在运行的 Pod，也不会自动补录启用前缺少索引的旧执行。现有任务要采用新挂载时，按现有生产流程安排从可恢复状态重新提交。旧 Agent 或共享卷仍须保留到对应日志不再需要为止。
