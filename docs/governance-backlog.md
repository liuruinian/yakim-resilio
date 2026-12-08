# 治理框架未尽事项收口

本文件记录历次「本批未尽事项」的最终归属：哪些已补、如何验证，哪些**明确不做**以及为什么。
刻意区分「已做」与「不做」，避免用「以后再说」把缺口糊过去。

## 本轮已闭合

| 事项 | 实现 | 证据 |
|---|---|---|
| 降级事件（仅降级放行发射） | `SharedQuotaEvents` + `SharedQuotaFailureHandler` 仅对 `Degraded` 发事件 | 单测 + `redis-gate` 真实连接拒绝用例，事件序列恰为 `[FAIL_OPEN, LOCAL_FALLBACK]` |
| 三适配器降级响应头 | `QuotaResponseMark` 统一头名与取值；Servlet/WebFlux/Gateway 同一规则 | 三端单测 + **`http-probe`：集群内真实拦截器 + 权威不可用 → 响应头实测** |
| 降级指标桥接 | starter 双端装配 `MeterRegistry` → `resilio.shared.quota.degraded`（标签 quota/policy） | 装配测试（有/无 registry） |
| 投影定时驱动 | `@Scheduled` 双层开关、异常吞掉保调度线程、多副本靠 epoch CAS | 真机 `AUTO_PROJECTION_OK`（保存后 pending，25s 自动同步） |
| 投影失败指标 | `resilio.shared.quota.projection.failures`（标签 reason=UNAVAILABLE/CONFLICT） | 单测：失败计数与健康不计数 |
| 多副本会话 | `sa-token-redis`，会话落 quota-redis | 同一 token 在两个 Pod 均 200（`SHARED_SESSION_OK`） |
| Redis Cluster 集群侧 | 6 节点 hostname 通告；`cluster-gate` 演练槽路由与 `CLUSTER FAILOVER` | slot=14503，从节点提升后跨节点读写正常 |
| Redis Cluster 客户端侧 | `ClusterConnectivityProbe` + 集群内 Job（`RESILIO_ACTION=probe-cluster`） | Job 日志 `CLUSTER_PROBE_OK` |
| 脚本缓存（EVALSHA） | 由 Spring Data `DefaultScriptExecutor` 负责：首次 EVAL 后 EVALSHA，NOSCRIPT 回退 | `redis-gate` 用例断言 `INFO commandstats` 含 `cmdstat_evalsha` |
| 清状态键迁移工具 | `python scripts/local-integration.py quota-clean`，默认只统计，删除需 `RESILIO_CLEAN_APPLY=true`；仅动 `{resilio:q:*` | 只统计模式实跑；删除路径需显式开关 |

## 明确不做（附理由与触发条件）

### 1. BlockHound 运行期无阻塞断言

**不做原因**：BlockHound 依赖运行期字节码插桩，在 JDK 17/21 上需要 JVM 参数与 agent 自附加，
在 Windows + Docker Desktop 的本地测试链里不稳定；现有层面已有两层证据——WebFlux/Gateway 单测
证明响应式链路返回 `Mono` 且不在调用线程阻塞，`redis-gate` 的响应式用例在真实 Redis 上跑通。

**触发条件**：引入更高保真的性能门禁（如压测环境常驻）时再接入，届时在独立 profile 里加
`blockhound` 依赖与 `-XX:+AllowReducedSignal`，只对响应式模块生效，不影响 SDK 默认构建。

### 2. 出站阈值与签名快照统一

**不做原因**：这不只是读配置的问题——出站熔断阈值要与入站共用同一份签名快照，需要在
`RuleDocument` 协议里新增出站段落并提升 `schemaVersion`，同时兼容 v1/v2 信封、更新
`RuleCodec.signingBytes` 的固定序列化域、推进 SDK 端 schema 支持矩阵。属于协议级变更，
必须单独立批并配套迁移与回滚方案；仓促合入会直接破坏既有 18 项发布闭环验收。

**触发条件**：需要「出站阈值也纳入审批与签名治理」时立项，前置条件是协议 schemaVersion 3
设计与双版本共存策略。

### 3. 真实外部 IdP

**不做原因**：本机没有可用的 OIDC issuer。控制面已支持 OIDC 验签路径并有测试 IdP 覆盖
（真 RSA + JWKS），生产接入属于部署决策，不是代码缺口。

## X-Forwarded-For 信任的部署契约

登录限速的 IP 维度依赖客户端地址；地址解析在**配置层**与**部署层**各有一道闸：

| 闸门 | 位置 | 行为 |
|---|---|---|
| 配置闸 | `ClientIpResolver` 构造器 | `trust-forwarded-for=true` 而未列 `trusted-proxies` → 抛错，**上下文启动失败**（实测 Pod CrashLoopBackOff，日志含「拒绝启动」） |
| 部署闸 | `scripts/local-integration.py:assert_forwarded_for_contract` | 开启信任且 `svc/control-plane` 类型不是 ClusterIP → `SystemExit`，阻止绕过代理直连 |

解析算法不是「取第一段」：开启信任时从右向左跳过可信代理，取第一个不可信跳点；全链可信时取最左。
两个实测过的状态：

- `true` + `trusted-proxies=127.0.0.1` + ClusterIP → 启动日志「信任已开启，可信代理=[127.0.0.1]」，deploy 输出「部署契约满足」
- `true` + 空代理 → 新 Pod CrashLoopBackOff，旧副本继续服务（滚动更新语义）

默认仍为 `false`（按 remoteAddr 计频）。开启信任时**入口代理必须覆写而非追加**该头；
若代理只是追加，右向左算法能挡住内层伪造，但最左值仍可能是客户端自填内容。

**演示陷阱（真踩到过）**：用 `kubectl set env deployment/control-plane KEY=...` 临时注入的覆盖项，
`kubectl apply -f control-plane.yaml` **不会**删掉它（apply 只清理「上次 apply 有、本次没有」的字段）。
于是改回 ConfigMap 后新 Pod 仍然 CrashLoop。正确收尾是先 `set env KEY-` 显式移除，再 deploy 收敛。

## 结论

方案文档规划的全部批次、以及历次遗留的高/中优先级事项均已完成并有真机证据。
上表「明确不做」的三项都是有触发条件的主动决策，不是遗漏。
