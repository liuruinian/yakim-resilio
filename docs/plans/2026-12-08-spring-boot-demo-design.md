# Spring Boot 接入 Demo + README 重写 设计文档

日期：2026-12-08　状态：已确认（用户选择“尽可能覆盖功能”，范围选 B：MVC + WebFlux）

## 1. 背景与目标

仓库已具备 SDK（core / spring / webflux / gateway / circuitbreaker / redis）与控制面，但**没有可运行的 Spring Boot 接入样例**：`example-local` 是编程式（非 Spring）样例，README 又存在与实现相反的描述。外部接入方无法在 5 分钟内跑起来。

目标：

1. 新增两个可独立启动的 demo 模块（MVC 全功能、WebFlux 响应式）；
2. README 重写为对外使用文档，与实现一致；
3. 明确写出生产适用性结论与缺口，不做“生产就绪”的过度承诺。

## 2. 生产适用性结论（写入 README 首节）

- **SDK 可用于生产低风险场景**：准入内核、三种入站适配器、出站熔断、共享配额均有真机证据（真实 PG/Redis/Cluster、18 项端到端验收、96.7% 行覆盖）。
- **控制面适合内部/预发**：当前缺真实 IdP、HA/Helm 清单、长稳压测、版本兼容承诺；配额为最终一致，不承诺零超发。
- 判定依据与证据指针在 README 用表格列出，不靠形容词。

## 3. 模块设计

### 3.1 `yakim-resilio-example-spring-mvc`

依赖：`yakim-resilio-spring-boot-starter`、`spring-boot-starter-web`、`spring-boot-starter-actuator`。

| profile | 演示内容 | 外部依赖 |
|---|---|---|
| `local`（默认） | `@Governed` 方法/类级、路由模板映射、429/503 拒绝体、出站熔断、Micrometer 指标 | 无 |
| `signed` | `policy-source=signed-snapshot` | Nacos + 控制面 |
| `quota` | `shared-quota` 共享配额、主体头、降级头 | Redis |

端点最小集：`GET /api/demo/{id}`（注解）、`GET /api/demo/mapped/{id}`（仅路由映射）、`GET /api/demo/slow`、`GET /api/demo/error`、`GET /api/demo/outbound`（用 `resilioCircuitBreakerFactory` 包住 slow）。

### 3.2 `yakim-resilio-example-spring-webflux`

依赖：starter + `spring-boot-starter-webflux` + actuator。`local` 演示路由模板映射与“每订阅独立取额”，`quota` 演示响应式配额、拒绝前释放本地占用、降级头。

刻意**不**演示 `@Governed`：WebFilter 阶段拿不到处理器注解，README 必须点明该限制，避免照 MVC 写法误用。

### 3.3 装配约束

- 两个模块都只依赖 starter 坐标，不复制治理代码；
- 均挂在 `control-plane` profile 下，默认 SDK 构建不受影响；
- 配置一律用 `resilio.spring.*` 真实属性名，profile 文件与 README 保持一致。

## 4. 测试计划

- MVC：随机端口启动，断言“突发用尽 → 429 + Retry-After”“未声明资源不受干预”“出站熔断打开后 fallback 且指标增长”。
- WebFlux：断言“同一 Publisher 订阅两次得到两个独立额度”“配额拒绝后并发位不泄漏”（历史缺陷回归）。
- 全部随 `mvn -Pcontrol-plane verify` 执行，并入现有 CI job，不新增加速器。

## 5. README 重写大纲

生产适用性 → 5 分钟快速开始（SDK / MVC demo / WebFlux demo）→ 配置参考表（开关、默认值、必填性）→ 运维（指标、降级头、审计、Flyway/Job）→ 已知边界与不支持清单 → 模块与测试矩阵。

必须修正的旧描述：管理台与 OIDC（已实现）、定时投影（已实现）、WebFlux 主体维度（已接线）、EVALSHA（实际使用并有断言）。

## 6. 假设与不做

- 不做 Gateway demo（routeId 语义用 README 配置片段 + 既有单测表达）；
- 不做签名快照的自动化 e2e（依赖控制面发布流程，README 给出步骤即可）；
- 不新增发布流程/版本策略（属独立的发布工程化工作）。
