# Dinky 1.3.0 双模式历史日志验收

本次在两台 Linux/amd64 Kubernetes 节点上升级已有自研管理端，使用真实 Flink 1.18.1 作业、MySQL、节点 Agent 和 NFS。管理端版本为 `dinky-offline:1.3.0-logreview6`。保留原有作业，未重启其 Flink Pod。默认模式已恢复为 Agent。

## 运行及历史验证

| 执行实例 | 作业 | 模式 | 验证结果 |
| --- | --- | --- | --- |
| 7 | dinky-live-meter-1226 | 原有 Agent 模板 | 持续运行。2 JM、2 TM 均可预览和下载。升级和切换过程中 Pod 重启次数均为 0。 |
| 8 | dinky-nfs-log-demo | 托管 NFS | 持续运行。2 JM、2 TM 分布在两台节点上，使用专用 PVC。切回 Agent 后仍显示 NFS，4 个文件均可读取和打包。 |
| 9 | dinky-agent-log-check | 托管 Agent | 1300 条输入后 FINISHED。1 JM、1 TM 已释放，仍可读原日志，ZIP 校验通过。 |
| 10 | dinky-nfs-log-check | 托管 NFS | 860 条输入后 FINISHED。1 JM、1 TM 已释放，保留 97,794 和 55,376 字节文件。管理端与 NFS 服务端字节数一致，ZIP 校验通过。 |

后三份作业共用集群配置 `dinky-managed-log-template`，使用同一个带托管注解的公共模板。每次提交的标识和 Pod UID 分开保存。Agent 的实际挂载为 hostPath，NFS 使用 `flink-logs` PVC，Dinky 只读挂载 `/mnt/flink-logs`。更换默认模式后没有移动文件。

## 配置与操作

- 浏览器登录后，从「配置中心 → 全局配置 → 历史日志」切到 NFS 并保存，再切回 Agent，留空保留原令牌。页面已验证配置状态和已保存目录的可读性。令牌通过同一保存接口加密写入，设置响应未回显明文，检查本次管理端容器日志未发现该令牌。
- 浏览器打开 NFS 实例的历史日志，加载四个文件，自动刷新两次请求通过，单独下载及多选 ZIP 下载通过。预览返回正文，未请求额外的归档和专项诊断面板。
- 后端专项 Maven 构建通过，47 个用例中 39 个在 Windows 执行，8 个平台相关用例跳过。在 Linux 测试节点另跑 14 个 NFS 和配置用例，覆盖前述跳过项，14 个通过。独立 Agent 测试 10 个通过。前端生产构建成功。
- 18 份 YAML 文件共 19 份文档已解析，应用资源通过 kubectl 客户端 dry-run，两个补丁通过本地合并校验。现场使用现有 Deployment 进行升级验证，未另建一套空库全新安装。其他数据库及 ARM 镜像未实测。

## 遇到的问题

- 更新前，管理端因 Flink S3 类路径缺失重启，补充镜像内现成的依赖后恢复。新镜像已带所需链接。
- 首个 NFS 演示作业的 kubelet 因 root_squash 无法完成 subPath 挂载，等待期间提交客户端超时。修正专用日志卷目录 ACL 后，原提交自动完成，未重复提交。后续短作业按同一模板直接成功。操作步骤见[接入与排查](README.md)。
- NFS 新生成的日志可能短时间为 0 字节。应待文件写入和挂载端元数据更新后刷新。共享卷或旧 Agent 不可达时无法替代原文件。此次没有验证存储服务故障切换或 NFS 服务端高可用。
- 原作业的历史累计一次检查点触发失败，发生于管理端升级前的启动阶段，后续检查点正常完成。NFS 演示采样时 7 次检查点成功、0 次失败。
- NFS 短作业退出时，环境原有的 Flink HistoryServer 写执行图提示不支持 `rs:` 文件系统。保留了原全局配置。若需要原生 HistoryServer 查看执行图，需单独核对 `jobmanager.archive.fs.dir` 与 HistoryServer 的可访问存储。这里读取的 JM/TM 日志不依赖执行图归档，终态查询已独立通过。
