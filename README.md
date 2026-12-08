# yakim-resilio

自研治理框架：**纯 Java 准入内核 + Spring 生态适配器 + 独立治理控制面**。
提供 GCRA 限流、COUNT/TIME 熔断、并发隔离、Lease、共享配额（Redis）与签名规则发布。

当前版本 `0.1.0-SNAPSHOT`。坐标：`com.yakim.middleware.resilio:*`。

## 生产可用性（先读这一节）

不要用「能不能上生产」一句话回答，按层判断：

| 层 | 结论 | 依据与缺口 |
|---|---|---|
| **SDK（core / spring / webflux / gateway / circuitbreaker / redis）** | **可用于生产低风险场景** | 真实 PG/Redis/Redis Cluster 验收、18 项端到端发布闭环、core 行覆盖 96.7%；缺长稳压测与吞吐数据 |
| **控制面（control-plane + console）** | **适合内部 / 预发**，不建议直接承载跨团队生产 | 缺真实外部 IdP（仅测试 IdP 覆盖 OIDC 验签）、缺 Helm/HA 清单、版本兼容承诺；共享配额为最终一致，**不承诺零超发** |
| **部署编排（scripts/ + deploy/）** | 仅本机 Docker Desktop | 硬编码 `desktop-linux`、`https://127.0.0.1:`、节点名白名单；生产需另写 Helm |

上线前必须自行补齐：外部 IdP 接入与密钥轮换演练、目标环境的 HA 部署清单、压测与长稳基线、发布版本与兼容策略。

## 5 分钟跑起来

前置：JDK 17+、Maven 3.8.2+。以下命令在仓库根目录执行。

```bash
# 1) 把 SNAPSHOT 装进本地仓库（demo 以普通依赖方式引用 starter）
mvn -B -ntp -Pcontrol-plane -DskipTests install

# 2) Spring MVC demo：零外部依赖
mvn -B -ntp -Pcontrol-plane -pl yakim-resilio-example-spring-mvc spring-boot:run
```

另开终端：

```bash
curl -i localhost:8080/api/demo/a        # 200
curl -i localhost:8080/api/demo/b        # 200
curl -i localhost:8080/api/demo/c        # 429 + Retry-After + {"error":"RATE_LIMITED",...}
curl -i localhost:8080/api/demo/mapped/1 # 200（无注解，靠路由模板映射）
curl -i localhost:8080/api/demo/public/ping  # 200（未声明治理，不受拦截）
curl -i 'localhost:8080/api/demo/outbound?fail=true'  # 200 {"result":"fallback"}（出站熔断 fallback）
```

```bash
# 3) WebFlux demo：零外部依赖
mvn -B -ntp -Pcontrol-plane -pl yakim-resilio-example-spring-webflux spring-boot:run
# 同样两次 200、第三次 429；/public/ping 不受治理
```

### demo 的 profile

| 命令 | 演示 | 外部依赖 |
|---|---|---|
| 默认 | properties 策略源、`@Governed`、路由映射、出站熔断 | 无 |
| `-Dspring-boot.run.profiles=quota` | 共享配额 + 主体头 + 降级头 | Redis、`RESILIO_SUBJECT_HMAC`、控制面已投影配额 |
| `-Dspring-boot.run.profiles=signed`（仅 MVC） | 签名快照策略源 | Nacos、控制面发布、验签公钥 |

`signed` / `quota` 起不来是**预期**：SDK 在缺少有效策略或配额权威时按 `fail-on-missing-policy` 拒绝，不做静默放行。

## 用在自己的应用里

### 依赖

```xml
<dependency>
    <groupId>com.yakim.middleware.resilio</groupId>
    <artifactId>yakim-resilio-spring-boot-starter</artifactId>
</dependency>
<!-- 按运行时选一个或多个适配器：它们是 optional，不会被 starter 传递引入 -->
<dependency>
    <groupId>com.yakim.middleware.resilio</groupId>
    <artifactId>yakim-resilio-webflux</artifactId>          <!-- 或 spring-cloud-gateway / spring-cloud-circuitbreaker -->
</dependency>
```

starter 自带 MVC 适配器（`yakim-resilio-spring`）与 `adapter`；WebFlux、Gateway、CircuitBreaker、Redis 共享配额、rule-nacos **必须显式引入**。漏引 WebFlux 适配器时启动会报 `@ConditionalOnMissingBean did not specify a bean ...`——这是类型缺失，不是条件写错。

### 最小配置（properties 源，仅本地/应急）

```yaml
resilio:
  spring:
    enabled: true                  # 总开关，默认 false；关闭时不注册任何拦截器
    policy-source: properties
    fail-on-missing-policy: true   # 声明了治理却无策略：拒绝（false 则放行并放弃保护）
    mvc:
      enabled: true
      route-resources:             # 键必须是路由模板，不能用原始 URI
        "[/api/demo/mapped/{id}]": demo.mapped
    policies:
      "[demo.request]":            # 方括号转义资源键（Spring 配置绑定要求）
        policy-id: demo-policy
        max-concurrent-calls: 4
        rate-rules:
          - policy-id: demo-rate
            permits: 1
            period: 5s
            burst: 2
        circuit:                   # 可选；不写则不启用熔断
          window-type: COUNT
          window-size: 4
          min-calls: 2
          failure-rate-bps: 5000   # 基点：5000 = 50%
          slow-call: 200ms
          slow-call-rate-bps: 10000
          open: 60s
          half-open-max-calls: 1
          half-open-max: 30s
```

```java
@Governed(resource = "demo.request", policyId = "demo-policy")   // policyId 校验配置漂移
@GetMapping("/api/demo/{id}")
public Object demo(@PathVariable("id") String id) { ... }
```

生产规则请用 `policy-source: signed-snapshot`（Nacos 中经 Ed25519 签名的快照），`properties` 只用于本地/应急——否则会出现第二个规则管理入口。

## 配置参考

| 属性 | 默认 | 说明 |
|---|---|---|
| `resilio.spring.enabled` | `false` | 总开关 |
| `resilio.spring.policy-source` | `properties` | `properties` \| `signed-snapshot`，必须显式 |
| `resilio.spring.fail-on-missing-policy` | `true` | 无有效策略时拒绝 |
| `resilio.spring.mvc.enabled` | `true` | MVC 拦截器 |
| `resilio.spring.mvc.route-resources` | 空 | 路由模板 → 资源键 |
| `resilio.spring.reactive.route-resources` | 空 | WebFlux 只能用模板（拿不到注解） |
| `resilio.spring.gateway.route-resources` | 空 | routeId → 资源键；未列入的路由放行 |
| `resilio.spring.circuitbreaker.enabled` | `false` | 注册阻塞/响应式 `CircuitBreakerFactory` |
| `resilio.spring.shared-quota.enabled` | `false` | 开启但无法构建 gate 时启动失败 |
| `resilio.spring.shared-quota.subject-header` | `X-Resilio-Subject` | 网关必须剥离并重写该头 |
| `resilio.spring.shared-quota.fail-on-missing-subject` | `true` | 缺主体 → 400 |
| `resilio.spring.shared-quota.subject-secret` | 空 | Base64，≥32 字节 |
| `resilio.spring.shared-quota.rules[]` | 空 | 每项含 `resource/environment/domain/quota-id/failure-policy` |

`shared-quota` 的阈值**不在应用配置里**：权威参数存 Redis 配置键，由控制面发布并投影。

## 行为语义（接入必读）

**准入顺序**：熔断探针 → 并发 → 速率 → Lease；共享配额排在本地准入之后（本地已拒的请求不消耗全局额度）。

**拒绝响应**：三端一致，`{"error":"<CODE>","retryAfterSeconds":N}`，不含规则与资源键。

| 原因码 | HTTP |
|---|---|
| `RATE_LIMITED` | 429 + `Retry-After` |
| `CONCURRENCY_LIMITED` / `CIRCUIT_OPEN` / `NO_POLICY` / `POLICY_MISMATCH` | 503 |
| `SHARED_QUOTA_UNAVAILABLE` | 503 |
| `SUBJECT_MISSING` | 400 |

**结果分类**：2xx/3xx → SUCCESS；5xx 或异常 → FAILURE；4xx → CANCELLED（不计依赖失败）；共享配额/限流自身拒绝记 CANCELLED，不会把自己算成熔断失败。

**Lease 至多完成一次**：MVC 在 `afterCompletion` 完成，Servlet 异步再分派复用首次 Lease；WebFlux 每订阅独立取额、`doFinally` 只释放一次、`CANCEL` 不计失败。

**Guard 不能在运行期重建**：按稳定资源预建并复用 `LocalGuard`；重建冒充热更新会让熔断与债务状态瞬间清零。

## 共享配额（跨 Pod）

- 单次 `EVAL` 内完成「读权威配置 → Redis 时间 → GCRA 判定 → 写债务」，无读后写竞态；脚本由 Spring Data 以 EVALSHA 复用（NOSCRIPT 自动回退）。
- 状态键与配置键同 slot（`{resilio:q:<hash>}`），Cluster 下不跨槽。
- 三种故障策略必须显式：`FAIL_CLOSED` / `LOCAL_FALLBACK` / `FAIL_OPEN`，没有默认值。
- 降级放行会在响应头写 `X-Resilio-Quota-Degraded: <POLICY>`，并计数 `resilio.shared.quota.degraded`（标签 `quota`、`policy`）。
- 主从切换会丢已确认扣减：**这是最终一致，不是账本**。

## 控制面

定位：内部治理服务。启动职责由 `RESILIO_ACTION` 决定：`serve`（默认）/ `migrate` / `bootstrap` / `probe-cluster` / `probe-http`。

- **数据库**：Flyway V1–V7，业务副本 `flyway.enabled=false`，升级由独立 migration Job 执行。
- **鉴权**：机器凭据（`/api/v1/**`）与管理台会话（`/console/api/**`，Sa-Token，Redis 共享）分离；会话登录支持用户名/密码（PBKDF2，迭代次数可配并支持登录时透明升级），连续失败按用户 5 次 / 来源 IP 20 次（300s 窗口）返回 429。
- **`X-Forwarded-For` 信任**：默认关闭（按 `remoteAddr` 计频）。开启必须同时列 `trusted-proxies`，否则启动失败；`deploy` 还会校验 Service 为 ClusterIP。解析从右向左跳过可信代理，不是「取第一段」。
- **审批**：`enabled` 只让审批接口可用，`enforce-release` 才强制发布前置；闸门按 `(action, targetRef=application id, payloadHash)` 三元组匹配。四个必踩的坑见 [docs/console-api-contracts.md](docs/console-api-contracts.md)。
- **配额**：发布（PG，epoch 原子递增）与投影（Redis，epoch CAS）分离；投影有手动端点与 15s 定时驱动，Redis 丢键时以 `ABSENT` 重试自动恢复。
- **审计**：`resilio.security_audit` 记录 actor/action/result/reason/target，通过与被拒都记；账号变更同样入审计。
- **账号管理**：管理台「用户」页签可增删角色、启停、重置密码；不提供删除（审计主体需要保留）。

## 运维

| 关注点 | 位置 |
|---|---|
| 降级 | 响应头 `X-Resilio-Quota-Degraded`；指标 `resilio.shared.quota.degraded{quota,policy}` |
| 投影 | `resilio.shared.quota.projection.failures{reason=UNAVAILABLE\|CONFLICT}` |
| 健康 | `/actuator/health`；控制面 readiness 含 `db` |
| 审计 | `resilio.security_audit`（含 DENIED 与 target） |
| 迁移 | `RESILIO_ACTION=migrate` 的独立 Job |

## 本地联调（仅 Docker Desktop）

```bash
mvn -B -ntp -Pcontrol-plane verify
python scripts/local-integration.py preflight        # 只读环境核对
python scripts/local-integration.py middleware       # PG/Nacos + 凭据
python scripts/local-integration.py middleware-gate  # 鉴权/CAS/订阅/重启持久化
python scripts/local-integration.py deploy           # 迁移、seed、控制面、SDK
python scripts/local-integration.py verify           # 18 项发布闭环验收
```

专项闸门：`redis-gate`（Lua/故障策略/EVALSHA）、`quota-gate`（PG+Redis 投影链）、`cluster-gate`（6 节点槽路由与主从切换）、`http-probe`（集群内真实拦截器 + 降级头）、`demo-gate`（集群内跑两个 Spring demo：准入/拒绝/fallback/降级头）、`quota-clean`（清配额状态键，默认只统计）。

脚本只操作带本项目 label 的资源；`deploy` 要求先过 `middleware-gate`，且拒绝部署比源码旧的 jar。

## 模块

| 模块 | 内容 |
|---|---|
| `core` / `testkit` / `bom` | 纯 JDK 内核、确定性测试工具、SDK 版本管理（默认构建集） |
| `rule-protocol` / `rule-nacos` | Ed25519 信封、Nacos 订阅与 last-good |
| `adapter` | 策略来源、拒绝码、共享配额门面 |
| `spring` / `webflux` / `spring-cloud-gateway` / `spring-cloud-circuitbreaker` | 四种运行时适配 |
| `redis` | 共享配额 Lua 引擎（GCRA + epoch CAS） |
| `spring-boot-starter` | 自动装配；适配器为 optional |
| `control-plane` / `console` | 治理服务 + Vue3 管理台 |
| `example-local` | 编程式（非 Spring）样例 |
| `example-spring-mvc` / `example-spring-webflux` | **Spring 接入样例**（本文 5 分钟快速开始用的就是它们） |

`rule-*`、`adapter`、各适配器、`redis`、`control-plane`、三个 example 仅在 `-Pcontrol-plane` 下构建。

## 已知边界

- 不支持：动态 subject（MVC 之外）、跨请求重试、SSE 独立超时、Feign 专用适配（走 CircuitBreaker 合约间接支持）、Gateway demo。
- `@Governed` 只对 MVC 生效；WebFlux/Gateway 只能按路由模板。
- 出站熔断阈值走 Spring Cloud 标准配置，尚未与签名快照统一（两个配置入口）。
- 配额不承诺零超发；控制面无 HA 清单与真实 IdP。
- 覆盖率不等于压测：并发正确性有测试，吞吐/延迟/内存无基线数据。

## 许可证

[Apache License 2.0](LICENSE)。
