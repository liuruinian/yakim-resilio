# yakim-resilio

自研限流熔断项目，目标架构为「纯 Java 轻量治理内核 + Spring 生态适配器 + 独立治理控制面」。

当前版本：`0.1.0-SNAPSHOT`，处于基础框架建设阶段，尚非完整治理平台。

## 工程结构

| 模块                                  | 当前内容                                                 |
|-------------------------------------|------------------------------------------------------|
| `yakim-resilio-bom`                 | SDK 制品版本管理，不覆盖宿主 Spring 版本                           |
| `yakim-resilio-core`                | 纯 JDK GCRA、COUNT/TIME 熔断、并发隔离、多规则 AND、Lease、参数热更新与两阶段提交 |
| `yakim-resilio-testkit`             | 虚拟时钟、确定性与并发测试                                        |
| `yakim-resilio-rule-protocol`       | 严格 JSON、Ed25519 签名信封、SDK 消息；Jackson 不进入 core         |
| `yakim-resilio-rule-nacos`          | Nacos 订阅、验签、last-good、注册/心跳/ACK 客户端                  |
| `yakim-resilio-control-plane`       | Spring Boot 3.5.16 控制面：发布事务、Outbox、治理 API、迁移入口       |
| `yakim-resilio-spring`              | `@Governed` 注解、MVC 拦截器、拒绝映射；不含 Boot                  |
| `yakim-resilio-spring-boot-starter` | 条件装配、配置元数据、`signed-snapshot` 策略来源                    |
| `yakim-resilio-adapter`            | 策略来源、拒绝码与结果分类、共享配额门面（主体判定抽象）；无 Web 与 Redis 依赖 |
| `yakim-resilio-webflux`            | WebFlux 适配：订阅时准入、每订阅独立 Lease、取消/错误只终结一次           |
| `yakim-resilio-spring-cloud-gateway` | Gateway 适配：以 routeId 为稳定资源键，路由前非阻塞准入             |
| `yakim-resilio-spring-cloud-circuitbreaker` | Spring Cloud CircuitBreaker 合约（阻塞/响应式）+ 单一 provider 守卫 |
| `yakim-resilio-redis`               | 共享配额判定引擎：Lua GCRA、权威配置 epoch CAS、三种故障策略 |
| `yakim-resilio-example-local`       | 编程式接入样例（非 Spring 适配器），仅在本地联调使用                       |

`rule-protocol`、`rule-nacos`、`adapter`、`spring`、`spring-boot-starter`、`webflux`、`spring-cloud-gateway`、`spring-cloud-circuitbreaker`、`redis`、`control-plane`、`example-local` 仅在 `control-plane` profile
中参与构建；默认 SDK 构建仍只有 BOM、core、testkit。

父工程坐标为 `com.yakim.middleware.resilio:yakim-resilio-parent`。Java 包名保留 `com.yakim.middleware.resilio`
，环境变量仍采用 `RESILIO_*` 前缀。

## 构建与测试

要求 JDK 17+、Maven 3.8.2+；统一按 Java 17 编译。

```bash
# 纯 Java SDK，不解析控制面的 Spring/数据库依赖
mvn -B -ntp verify

# 包含控制面并生成可执行 JAR
mvn -B -ntp -Pcontrol-plane verify
```

现有 244 项测试（SDK 77、协议 8、SDK 运行时 9、Spring MVC 29、WebFlux 16、Gateway 12、CircuitBreaker 20、starter 17、共享配额 28、控制面 28）覆盖 GCRA、熔断窗口与状态机、半开竞争及跨代占用、Lease
至多一次完成、参数更新冲突/溢出回退、速率规则增删重排、多资源两阶段提交、v1/v2
信封兼容、last-good 恢复、ACK 身份与目标校验、三种入站适配的准入生命周期，以及 CircuitBreaker 合约（fallback 不掩盖失败、失败计数、半开恢复、每订阅独立结算、单一 provider 冲突即启动失败）。本地
Java 17.0.16、21.0.10 均已通过全部测试及控制面打包；CI 配置包含 Java 17/21 SDK 构建和 Java 17 控制面构建。

可选覆盖率检查（不增加 core 运行依赖）：

```bash
mvn -B -ntp org.jacoco:jacoco-maven-plugin:0.8.12:prepare-agent verify org.jacoco:jacoco-maven-plugin:0.8.12:report-aggregate
```

报告位于 `yakim-resilio-testkit/target/site/jacoco-aggregate/index.html`；本批 core 行覆盖率 96.7%、分支覆盖率
87.9%。覆盖率不替代 jcstress、压测或长稳验证。

## 控制面配置边界

控制面启动需配置 `RESILIO_DB_URL`、`RESILIO_DB_USERNAME`、`RESILIO_DB_PASSWORD`，不提供默认数据库凭据。

- 业务端口默认 `8080`；管理端口默认 `127.0.0.1:8081`，仅暴露 health。
- Flyway 默认禁用，数据库升级由独立 migration Job 执行（`RESILIO_ACTION=migrate`）。
- 治理 API 与临时认证只在 `local-integration` profile 注册；其他 profile 不开放这些路由，也没有匿名回退。
- 当前已有一张 schema 的最小迁移脚本、发布/ACK API 和 Outbox，但尚无管理台、正式 OIDC/RBAC/审批，不作为生产治理服务部署。

## 当前能力边界

按稳定资源预建并复用 `LocalGuard`，不可逐请求创建，也不可通过重建 Guard 模拟热更新。原四参 `LocalPolicy`
构造方式保留，默认不启用熔断；五参构造可配置 `CircuitPolicy`。

- 准入顺序：熔断探针→并发→速率→Lease。后续拒绝归还探针及并发，不退回先前已消耗的速率额度。
- `Lease` 只能在真实任务结束后完成或关闭；未执行业务使用 `close()`（UNKNOWN），取消和 UNKNOWN
  不计成功/失败/慢调用。逻辑超时、取消信号或中断不等于底层任务停止。
- 熔断比例采用基点，`5000` 表示 50%；失败率或慢调用率达到阈值即触发。半开任一失败/慢调用重开，完整非慢成功才关闭；旧代结果只释放占用，不污染新代统计。
- COUNT 精确保留最近 N 个有效结果；TIME 使用 N
  个固定宽度时间桶，整桶淘汰，窗口边缘误差小于一个桶宽。状态及超时在准入/完成时惰性推进，无后台定时任务；`circuitStatus()`
  只读取最近状态。
- `snapshot()` 返回从 0 开始的本地 revision；`update(expectedRevision, nextPolicy)` 原子安装参数，返回 `PolicyUpdate`。本地
  revision 尚不是平台发布版本；`Lease.snapshot()` 始终保留准入版本。
- 仅支持同资源、同策略 ID、同速率规则 ID/顺序的参数调整。规则增删、重排、身份迁移、熔断启停返回 `UNSUPPORTED_CHANGE`
  ；版本冲突、债务溢出拒绝整次更新。
- 并发降额保留真实占用，跨代物理探针不被重置。窗口结构或慢阈值变化重建统计；熔断参数变化切换 epoch，但不关闭
  OPEN/HALF_OPEN、不改变本轮截止时间。
- 速率债务采用 `D' = max(D, ceil(D × 新interval / 旧interval))`，不按新 burst
  截断。反复升降速率可能累计保守债务，超出安全范围返回 `DEBT_OVERFLOW`，不静默清零。

动态 subject、OFF/OBSERVE、共享配额的入站接线、管理台、正式身份与审批，以及正式 Helm/HA
仍待实现。资源级屏障的争用成本及其他性能指标尚未实测。

## 本地真实发布闭环（local-integration）

已在专用 namespace `yakim-resilio-local` 用真实 PostgreSQL 16、Nacos 3.2.4、双控制面副本和双 SDK
实例验证发布链路。完整命令与验收明细见[实施方案第三批记录](yakim-resilio_自研治理框架实施方案.md)。

```bash
mvn -B -ntp -Pcontrol-plane verify
python scripts/local-integration.py preflight        # 只读环境核对
python scripts/local-integration.py middleware       # 部署 PG/Nacos 与凭据
python scripts/local-integration.py middleware-gate  # 鉴权/CAS/订阅/重启持久化闸门
python scripts/local-integration.py deploy           # 迁移、seed、控制面、SDK
python scripts/local-integration.py verify           # 真实发布与故障验收
```

约束与边界：

- 仅支持单应用 `local/integration/demo-local`、单资源 `demo.request`、`LOCAL` 模式与参数调整；规则增删、重排、身份迁移、熔断启停会被拒绝。
- 初始 revision 0 的签名 seed 只能由一次性初始化 Job 在 worker
  未启动时创建；已初始化流丢失配置时拒绝重建，不降级为无条件 `publish`。
- SDK 首次启动必须取得不低于注册时最低 revision 的合法规则才 Ready；只有已验签的 last-good 支持离线重启。
- 篡改恢复只能在暂停 worker 后，用 PG 保存且重新验签的当前发布物写回专用 DataId，并记录审计。
- 本次凭据、会话与签名密钥均为本地随机生成并在运行时注入；bearer 会话不等于生产工作负载身份，不替代 TLS/OIDC/RBAC。
- 验收脚本只操作本项目 namespace 和带 ownership 标签的资源，不删除 PVC，不影响其他工作负载。

## Spring MVC 接入（本批切片）

只支持 Servlet MVC；WebFlux 与 Gateway 见下文各自的配置方式。默认不装配，必须显式开启。

```yaml
resilio:
  spring:
    enabled: true                       # 显式开关，默认 false
    policy-source: signed-snapshot      # properties | signed-snapshot
    fail-on-missing-policy: true        # 显式声明的资源无策略时拒绝
    mvc:
      enabled: true
      route-resources:
        "[/api/demo/{id}]": demo.request
    # policy-source=properties 时的本地/应急固定策略（键需用括号转义）
    policies:
      "[demo.request]":
        policy-id: demo-policy
        max-concurrent-calls: 8
        rate-rules:
          - policy-id: demo-rate
            permits: 100
            period: 1s
            burst: 20
```

```java
@Governed(resource = "demo.request", policyId = "demo-policy")
@GetMapping("/api/demo/{id}")
public String demo(@PathVariable long id) { ... }
```

行为边界：

- 资源解析优先级：方法 `@Governed` → 控制器类型 `@Governed` → 路由模板映射；三者都未命中时请求不受干预。路由映射只匹配路由模板，不使用原始
  URI。
- 准入顺序：`preHandle` 取额，`afterCompletion` 完成。Servlet 异步再分派复用首次 Lease，不重复取额，最终只完成一次。
- 结果分类：2xx/3xx → SUCCESS，5xx 或异常 → FAILURE，4xx → CANCELLED（不计依赖失败）。
- 拒绝映射：`RATE_LIMITED` → 429 + `Retry-After`；`CONCURRENCY_LIMITED`/`CIRCUIT_OPEN`/`NO_POLICY`/`POLICY_MISMATCH` →
  503。响应体只有稳定原因码，不含规则、资源键或堆栈。
- 不使用 AOP，因此无自调用、private/final 方法与代理失效问题；非 MVC 代码直接使用 `LocalGuard`。
- `signed-snapshot` 不需要单一 `resource-key`：可用资源集合完全由当前已验签快照决定，快照增删资源后自动生效。
- 显式声明治理但无有效策略时默认拒绝（`fail-on-missing-policy=false` 可改为放行并放弃保护）。
- `properties` 策略源仅用于本地/应急；生产日常规则应使用 `signed-snapshot`，避免出现第二个规则管理入口。

未做：跨请求重试、SSE/流式请求的独立超时、Feign 适配。complete 依赖 `afterCompletion`，容器未分派完成时无额外保底释放。

## WebFlux 与 Gateway 接入

两者与 MVC 共用同一个策略来源（`resilio.spring.policy-source`）与 `fail-on-missing-policy`，但资源键来源不同：
WebFilter 阶段无法获取处理器注解，只能按路由模板匹配；Gateway 使用路由表里的 routeId。

```yaml
resilio:
  spring:
    enabled: true
    policy-source: signed-snapshot
    fail-on-missing-policy: true
    reactive:                      # WebFlux
      route-resources:
        "[/api/demo/{id}]": demo.request
    gateway:                       # Spring Cloud Gateway
      route-resources:
        orders-route: gateway.orders
```

行为边界：

- **订阅时准入**：`Mono.defer` 保证每次订阅单独取额，组装阶段不占用；同一 Publisher 订阅两次得到两个独立 Lease。
- **只终结一次**：`doFinally` 按信号分类——`ON_ERROR` → FAILURE，`CANCEL` → CANCELLED（不计依赖失败），正常完成按状态码分类。Lease 自身幂等，重复回调不会二次释放。
- **无阻塞**：准入只做内存 CAS 与短临界区，不发起任何阻塞调用，可直接运行在 event loop 上。
- **Gateway 只治理显式配置的路由**：未列入 `gateway.route-resources` 的路由原样放行，避免把网关全部流量默认拒绝。
- **拒绝响应**：与 MVC 一致（429/503 + 稳定原因码），且不会调用后续过滤器链，业务不会被触发。
- **WebFlux 与 Gateway 已支持主体维度**：共享配额排在本地准入之后，主体由 `ReactiveSubjectResolver` 取（默认读同一个请求头），
  不用 ThreadLocal；需要 `@Governed` 仍请用 MVC 适配器。
- **配额拒绝必须释放本地占用**：WebFlux/Gateway 在返回 429/503 前先 `lease.complete(CANCELLED)`，
  否则并发位会泄漏（已有专门用例：并发位设为 1，配额拒绝后第二个请求仍能走到配额判定）。

## 出站熔断与 Feign

通过实现 Spring Cloud 公共 `CircuitBreakerFactory` 合约接入，因此同样适用于 Feign
（`feign.circuitbreaker.enabled=true` 时由 Spring Cloud OpenFeign 从容器取该 Bean）。

```yaml
resilio:
  spring:
    circuitbreaker:
      enabled: true        # 默认关闭；开启后注册阻塞与响应式两个工厂
```

```java
resilioCircuitBreakerFactory.configure(b -> b
        .setSlidingWindowSize(20)
        .setMinimumNumberOfCalls(10)
        .setFailureRateThreshold(50f)          // 百分比
        .setWaitDurationInOpenState(Duration.ofSeconds(10))
        .setPermittedNumberOfCallsInHalfOpenState(3), "orderClient#query");
```

行为边界：

- **fallback 不掩盖失败**：先记录失败再调用 fallback，两次 fallback 成功也会正常打开熔断（方案红线 7）。
- **单一 provider**：启用时会注册一个启动期守卫，容器内出现两个 `CircuitBreakerFactory`（例如同时引入 Resilience4j）直接启动失败，不靠 Bean 顺序选一个。
- **配置在首次使用时固化**：与内核“状态不随重配置重置”一致；之后的 `configure` 只影响尚未创建的 id。
- **响应式语义**：`Mono`/`Flux` 每订阅独立取额，`CANCEL` 只记 CANCELLED 不计失败。
- **比例单位**：对外是百分比（0~100]，转换到内核基点时夹到 1~10000，0 不会被当作“禁用”。
- 未做：按响应码/业务码自动判定失败（由调用方决定是否计入）、`maxWaitDurationInHalfOpenState=0`（内核要求正值）、与签名快照统一的出站阈值（当前走 Spring Cloud 标准配置）。

## 控制面鉴权（OIDC + RBAC）

默认沿用静态开发令牌（与既有验收行为一致）；显式开启后改用 OIDC 访问令牌：

```yaml
resilio:
  security:
    enabled: true
    issuer: https://idp.example/realms/resilio
    audience: resilio-control-plane
    jwks-uri: https://idp.example/realms/resilio/protocol/openid-connect/certs
    actions: release:write,quota:write,quota:read   # 逐个端点声明，未列出的一律拒绝
    roles: resilio-admin         # 允许的角色，逗号分隔
```
行为边界：

- **只支持 RS256，且算法在验签前固定**：不让令牌头里的 `alg` 决定验签方式，避开 `alg=none` 与 HS256 密钥混淆两类绕过（已有专门用例）。
- **角色只认 `roles` 声明**：不把 `scope` 当角色，否则 scope 与角色的权限面会失控。
- **验签失败 401、权限不足 403**：混成一个码会让客户端在无权限时反复刷新令牌，把 IdP 打满。
- **未声明的操作默认拒绝**：新增端点忘了配角色时结果是 403，而不是默认放行。
- **动作由调用点传入**：`AdminAuthorizer.authorize(auth, action)`，不在 bean 上焊死单一 action——
  否则一个进程里多个端点等于共用一个权限点（发布端点与配额端点已分离）。
- **审计通过与被拒都记**（`resilio.security_audit`）：只记失败看不出「谁曾经有权限」。
  审计写入失败**不改变鉴权结果**，只告警——把观测缺陷放大成可用性故障不划算。
- **JWKS 刷新失败沿用上一次成功的公钥**：令牌本身有 `exp`，风险有限；首次取不到公钥则直接失败。
- 未做：真实 IdP 的发现文档（`/.well-known/openid-configuration`）、密钥轮换演练、多算法协商、刷新令牌与控制台登录、审批流与 SQL 审计导出。

- 验证方式是用 JDK 生成的 RSA 密钥对 + `com.sun.net.httpserver` 曝出的 JWKS 充当测试 IdP，令牌全部真签真验；篡改载荷、过期、错 issuer/audience、未知 kid、`alg=none` 均被拒。

## 共享配额（Redis）

跨 Pod 的总量控制。单次 `EVAL` 内完成「读权威配置 → 取 Redis 时间 → GCRA 判定 → 写债务」，不存在读后写竞态。

```java
var keys = new SharedQuotaKeys(subjectSecret);            // HMAC-SHA256，至少 32 字节
var evaluator = new SharedQuotaEvaluator(keys, new RedisSharedQuotaStore(stringRedisTemplate));
var guard = new SharedQuotaGuard(evaluator, new SharedQuotaFailureHandler(
        keys, QuotaFailurePolicy.LOCAL_FALLBACK, ref -> fallbackRate));

// 控制面投影（expectedEpoch=-1 表示键不存在）
guard.publish(ref, new SharedQuotaConfig(7, 5, 1_000_000, 3, "gcra"), -1);
QuotaDecision decision = guard.decide(ref, subject);       // Allowed / Limited / Degraded / Rejected
```

行为边界：

- **同 slot**：配置键与全部主体状态键共用 `{resilio:q:<hash>}`，Cluster 下不会跨 slot。
- **一律用 Redis 服务端时间**：多 Pod 墙钟偏差不会破坏共享语义；等待值也来自服务端。
- **时间单位是微秒**：Lua 只有双精度，纳秒级 epoch 会丢精度；同时校验 `(burst-1)*step <= 2^52`，超限直接拒绝发布。
- **epoch 单调**：`publish` 只接受严格更大的 epoch；重放返回 `STALE`，并发写返回 `CONFLICT`，都不能盲目重试同一次写入。
- **状态跨配置变更保留**：改参数沿用已有 TAT，收紧配置立即生效，不会因换配置重新发满突发。
- **算法标签必须匹配**：状态里记录写入它的算法标签，不一致返回 `ALGORITHM_MIGRATION_REQUIRED`（走故障策略），禁止两种算法混算同一份状态。
- **三种故障策略显式声明**：`FAIL_CLOSED` / `LOCAL_FALLBACK` / `FAIL_OPEN`，没有默认值；`LOCAL_FALLBACK` 必须给出独立的每实例速率，沿用全局速率等于每实例放大总量。
- **只用 EVAL 不用 EVALSHA**：脚本全文每次下发，换来「确定只执行一次」；改缓存必须连同 `NOSCRIPT` 重发一起改。
- **当前已接入 Servlet MVC**：
  `SharedQuotaInterceptor` 排在本地准入之后（本地已拒绝的请求不再消耗全局额度），主体由
  `SubjectResolver` 取，默认实现读约定请求头。WebFlux/Gateway 的主体维度尚未接线。
- **不承诺零超发**：主从切换或故障转移会丢失已确认的扣减，Redis 侧不是强一致的账本。

### MVC 接线配置

```yaml
resilio:
  spring:
    enabled: true
    shared-quota:
      enabled: true                       # 默认关闭
      subject-header: X-Resilio-Subject   # 网关必须剥离并重写该头
      fail-on-missing-subject: true       # 缺主体则 400，不做匿名回落
      subject-secret: ${RESILIO_SUBJECT_HMAC:}   # Base64，至少 32 字节
      fallback: { permits: 1, period: 1s, burst: 1 }   # 仅 LOCAL_FALLBACK 使用
      rules:
        - resource: login:sms             # 必须与本地准入解析出的资源键一致
          environment: prod
          domain: login
          quota-id: sms-code
          failure-policy: FAIL_CLOSED     # 无默认值，必须显式声明
```

- 规则用**列表 + 显式 `resource` 字段**，不用 `Map<资源键, 规则>`：资源键常含 `:`，而 `:` 在 .properties 里是键值分隔符，会把键截断。
- 开启 `shared-quota` 但拿不到 `SharedQuotaGate`（例如缺少 Redis 客户端且未自行提供）时**启动失败**，不静默放行。
- 拒绝码区分：确知额度不足 `429 RATE_LIMITED`；权威不可用且策略关闭 `503 SHARED_QUOTA_UNAVAILABLE`；缺主体 `400 SUBJECT_MISSING`。
- 自有拒绝（含共享配额超额）在 `afterCompletion` 里记为 `CANCELLED` 而非 `FAILURE`，不会把自己限流算成熔断失败。
- `LOCAL_FALLBACK` 降级放行时**不会在响应中体现**，接入指标前不要把它当成已受保护。

### 配额配置从哪里来

控制面提供发布与投影两个动作（仅 `local-integration` profile，且需 `resilio.shared-quota.enabled=true`）：

```bash
# 发布：只落 PG，epoch 由存储层原子递增，调用方不能指定
POST /api/v1/shared-quotas
{"environment":"prod","domain":"login","quotaId":"sms-code",
 "permits":5,"periodMicros":1000000,"burst":3,"tag":"gcra"}

# 投影：把待生效配置写进 Redis（epoch CAS）
POST /api/v1/shared-quotas/project?limit=50
```

- **发布与投影分开**：发布是短事务且可重放；绑在一起会出现「PG 已提交、Redis 写失败、调用方重试」的半可用状态。
- **epoch 只能单调递增**：递增在单条 UPSERT 里完成（`epoch = q.epoch + 1`），不是先读再写。
- **只有 APPLIED / STALE 推进 `projected_epoch`**：`CONFLICT`（Redis 版本比控制面认知更新，说明有人绕过控制面改过）与 `UNAVAILABLE` 一律保留待投影，下一轮重试。
- **定时驱动未做**：投影需要调度器或运维触发，本批只给手动端点。
- 参数校验复用 `SharedQuotaConfig`，确保「控制面允许发布的参数」与「Lua 能安全计算的参数」是同一套。
- **两套 epoch 哨兵必须对齐**：PG 用 `projected_epoch = 0` 表示「从未投影」，Redis 脚本要求「键不存在」传 `-1`；直接把 `0` 传下去会被判成 `CONFLICT`（已由真实闸门抓到）。

真实 PG + Redis 验收：

```bash
python scripts/local-integration.py quota-gate
```

该项 8 条用例在真实 PostgreSQL 16 与真实 Redis 7.4 上运行：迁移 DDL 与部分索引、同一配额 epoch 严格递增、
16 线程并发发布不重号、参数取最新一次、投影游标只前进不回退、失败不推进进度、
重复投影判为 `STALE`，以及**发布 → 投影 → Lua 判定**的完整链路（`burst=2` 时只放行两次）。
缺少 `RESILIO_TEST_DB_*` / `RESILIO_TEST_REDIS_URI` 时直接失败。

真实 Redis 验收（K8s 内一次性部署 + 端口转发）：

```bash
python scripts/local-integration.py redis-gate
```

该项 13 条用例覆盖突发与等待、20 并发不超额、主体隔离与 TTL、一个步长后恢复、epoch 单调/并发冲突、收紧配置不白送突发、算法标签迁移、缺失配置与 Redis 不可达的策略行为、响应式与阻塞语义一致、响应式投影，以及**响应式门面按规则自带策略分派**（FAIL_CLOSED 与 LOCAL_FALLBACK 给出不同结论）。缺少 `RESILIO_TEST_REDIS_URI` 时测试直接失败，不会静默跳过。

控制面另有真实 PG/Redis 闸门（含迁移 DDL 与鉴权审计表）：

```bash
python scripts/local-integration.py quota-gate
```

11 条用例覆盖 V2/V3 迁移 DDL、部分索引、epoch 递增与 16 线程并发、投影游标、重复投影判 STALE、
发布→投影→Lua 全链路，以及审计表的 GRANTED/DENIED 落库与 **数据库层 CHECK 约束**（不合法的 result 写不进去）。

详细路线见 [实施方案](yakim-resilio_自研治理框架实施方案.md)。方案中的宿主项目与本地文件链接属于设计依据，并非本仓库的运行依赖。

## 许可证

[Apache License 2.0](LICENSE)。
