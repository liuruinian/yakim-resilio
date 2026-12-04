# yakim-resilio（瑞希利奥）详细技术实施方案

## 一、方案结论与首期范围

建议将 yakim-resilio 定位为：**纯 Java 轻量治理内核＋Spring 生态适配器＋独立治理控制面**。

项目名称统一为 `yakim-resilio`，GitHub 仓库为 <https://github.com/liuruinian/yakim-resilio>，Maven
模块及制品采用 `yakim-resilio-*` 前缀。

统一 Maven groupId：`com.yakim.middleware.resilio`。Java 包名、`RESILIO_*` 环境变量、数据库
schema、配置协议命名及宿主桥接模块命名保持原约定；当前本地工作目录为 `e:\yakim-resilio`。

根据已确认的需求，V1 同时交付：

- 本地限流、Redis 集群共享限流、熔断、并发隔离、超时协同与业务降级扩展。
- 编程式、注解式、Spring MVC、WebFlux、Spring Cloud Gateway、OpenFeign 接入。
- 完整治理平台：资源发现、规则管理、校验模拟、审批、灰度发布、实例 ACK、回滚、监控、告警、权限与审计。
- Kubernetes Helm 部署、本地集群验证、滚动升级和故障演练。
- scoc-service 的渐进接入、旧能力兼容与回退方案。

配额采用双模式：默认 `LOCAL`，关键资源按需启用 `REDIS_SHARED`。**治理平台和集群限流都属于首期，不后置到 V2。**

“更轻、更好用、更高性能”是需要测试证明的目标，不是已经成立的结论。Sentinel 本身也支持轻量嵌入、信号量隔离和可选控制台，不能通过不公平对比宣称全面超越。

### 1.1 轻量的具体含义

1. 本地数据面无网络调用、无每请求日志、无每资源线程池。
2. core 零第三方运行时依赖，Spring、Nacos、Redis、Reactor、监控分别按需引入。
3. 控制面不进入业务请求路径；控制面离线不影响已经装载合法规则的本地保护。
4. 平台首期只建设一种应用服务：Control Plane，内部包含发布工作者；前端构建产物可随服务镜像交付，不强制增加一个前端服务。
5. 复用已有 PostgreSQL、Nacos、Redis；Prometheus/Alertmanager 未部署时，通过可选观测 profile 安装，其资源成本单独列入验收。
6. 同时衡量 SDK 依赖体积、启动时间、运行内存、线程/连接数量和平台运维成本，不能只展示一个很小的 core JAR。

### 1.2 首期明确不做

不做 Service Mesh、Sidecar、Operator/CRD、多语言 SDK、多地域强一致配额、Token Server、令牌租赁、自适应限流、线程池隔离和自动重试。保留扩展接口，但不预先实现这些系统。

日调用量、金额预算、短信防刷业务规则和 nonce 防重放不是通用速率限制的同义词，不能随着迁移被删除。

## 二、当前项目依据与兼容基线

### 2.1 已核实的技术基线

| 项目                   | 当前基线                                        | yakim-resilio 处理方式             |
|----------------------|---------------------------------------------|--------------------------------|
| Java                 | 17                                          | core 使用 `--release 17`，不依赖虚拟线程 |
| Spring Boot          | 3.5.16                                      | 首个强制兼容目标                       |
| Spring Cloud         | 2025.0.0                                    | 首个强制兼容目标                       |
| Spring Cloud Alibaba | 2025.0.0.0                                  | 只在宿主集成层考虑，不进入 core             |
| Nacos Client         | 3.2.4                                       | 复用宿主客户端，避免重复长连接                |
| Resilience4j         | 2.2.0                                       | 迁移兼容对象及性能对照组                   |
| 前端                   | Vue 3、Vite、TypeScript、Pinia、Reka UI、ECharts | 管理台沿用技术体系，不另换 React            |

依据：[根 POM](file:///e:/scoc-service/pom.xml)、[前端依赖](file:///e:/scoc-service/cmp-scoc-fe-ultimate/package.json)。

Spring 官方矩阵确认 Cloud 2025.0 对应 Boot 3.5.x，Gateway/OpenFeign 4.3.x、Spring Cloud CircuitBreaker 3.3.x。精确到 Boot
3.5.16＋Cloud 2025.0.0 的兼容性仍必须通过 CI 验证，不能关闭兼容检查或偷偷更换用户指定版本。

本方案不假定已知本地 K8s 版本、节点容量、StorageClass、Redis 服务端版本、Prometheus 安装情况；这些是 M0 环境清点内容。

### 2.2 现有治理并非空白

- 网关已有 Redis ZSET 精确滑窗，支持 IP、用户、租户及 API 组合维度。
- common-core 已有 Redisson 分布式限流注解及 Resilience4j registry。
- resource-server 强制传递 Resilience4j 和 Spring Cloud CircuitBreaker Resilience4j provider。
- Feign 已启用 CircuitBreaker，存在 `FallbackFactory` 合约。
- OpenAPI、Agent、短信模块还有独立配额与安全保护。
- system 服务已经提供限流管理页面对应 API，直接修改 Nacos。

因此 yakim-resilio 是一次**治理能力统一与迁移**，不能只新增一个 starter 后假设旧能力自然退出。

需要特别处理的已有行为：

1. [RateLimitGlobalFilter](file:///e:/scoc-service/cmp-scoc-integration/cmp-scoc-gateway-boot-starter/src/main/java/com/tywl/cmp/scoc/common/gateway/ratelimit/RateLimitGlobalFilter.java)
   采用首条匹配；[网关配置](file:///e:/scoc-service/nacos-config/local/cmp-scoc-apigateway.yaml) 首条为 `/**`
   ，后续登录、用户、租户等精细规则会受到遮蔽。改成多规则叠加会改变实际效果，不能宣称原数字直接导入就是无损迁移。
2. 旧过滤器使用 `Mono<Void>` 后的 `switchIfEmpty`，且 Redis 异常恢复覆盖业务链。新实现必须将准入结果与业务执行分开，并用测试保证业务链不会因空完成或业务异常被重复调用。
3. [公共配置](file:///e:/scoc-service/nacos-config/local/application-common.yaml) 的 Feign 连接超时为 5 秒、读取超时 10
   秒、TimeLimiter 15 秒。不能引入 1 秒默认超时误杀现有订单等调用。
4. 现有 Actuator 默认只暴露 health，监控接入不能破坏已有管理端安全边界。

## 三、技术路线和总体架构

### 3.1 路线比较

| 路线                      | 收益                 | 代价                | 结论           |
|-------------------------|--------------------|-------------------|--------------|
| 自研纯 Java 内核＋可选插件        | 语义、依赖、性能和 API 自主可控 | 并发正确性和长期维护投入最大    | 采用           |
| 包装 Resilience4j         | 交付最快，可复用成熟能力       | 无法形成自主内核优势，平台仍需自建 | 作为迁移参照，不作为内核 |
| 独立 Token Server／Sidecar | 容易统一跨语言入口          | 增加网络路径、进程和高可用依赖   | V1 不采用       |

不 fork Sentinel，不将 Resilience4j 包装后称为自研内核。第三方实现可研究、对照，不复制授权不清晰的代码。

### 3.2 独立产品边界

yakim-resilio 使用独立源码仓库、父 POM、发布版本和 BOM，不继承 scoc-service 父 POM，不依赖 `com.tywl.cmp.scoc`。

scoc-service 拟新增 `cmp-scoc-integration/cmp-scoc-resilio-boot-starter/`，负责身份、响应格式、配置约定等桥接；该桥接继续遵守宿主项目命名和包规范，不属于通用内核。

控制面采用 Spring Boot 3.5.16、PostgreSQL、MyBatis、Flyway，按包内 COLA 分层，查询与命令分离。没有必要为控制面再拆六个微服务，也不把
SDK 内核套成业务六层架构。

### 3.3 数据流

```text
研发 / SRE / 审计员
       │
       ▼
yakim-resilio Console ── OIDC ── scoc-auth-server
       │
       ▼
yakim-resilio Control Plane（单体，多副本）
       ├── PostgreSQL：规则、审批、发布、授权、审计、Outbox
       ├── Outbox Worker ──► Nacos：签名规则发布物
       ├── Outbox Worker ──► Redis：共享配额权威配置
       └── 查询 Prometheus / 对接 Alertmanager
                         ▲
                         │ 注册、心跳、ACK
业务 Pod                 │
  MVC / WebFlux / Gateway / Feign / 注解
                         │
                  Admission Pipeline
                         │
              ┌──────────┴──────────┐
              ▼                     ▼
         纯 Java Core          可选 Redis 插件
      本地限流/熔断/并发         集群共享配额
              │
      Micrometer 内网指标 ──► Prometheus

SDK ← Nacos 订阅；本地保留 Last Good Snapshot
```

- PostgreSQL 是管理真相；Nacos 是传输及发布物，不形成双写管理源。
- Redis 是共享配额执行权威，不是普通可随意驱逐的缓存。
- Prometheus 存时序，不替代发布状态和审计数据库。
- SDK 主动通信，平台不需要反向访问每个业务 Pod。
- 控制面、Nacos 故障时，已有合法规则继续工作；Redis 故障只影响启用共享限流的规则。

### 3.4 Maven 模块

| 拟新增模块                                              | 职责                                         |
|----------------------------------------------------|--------------------------------------------|
| `yakim-resilio-bom`                                | 统一 yakim-resilio 制品版本；不强行覆盖宿主全部 Spring 依赖  |
| `yakim-resilio-core`                               | 资源、策略、准入协议、本地 GCRA、熔断和并发隔离，仅 JDK           |
| `yakim-resilio-reactor`                            | 订阅级保护、Reactor Context、终止与取消处理              |
| `yakim-resilio-spring`                             | 方法注解、AOP、扩展点、启动期编译与校验                      |
| `yakim-resilio-spring-boot-autoconfigure`          | 条件装配、配置元数据、诊断                              |
| `yakim-resilio-spring-boot-starter`                | 最小接入聚合，不默认携带所有插件                           |
| `yakim-resilio-webmvc`、`yakim-resilio-webflux`     | 分别处理 Servlet 和 Reactive 入站生命周期             |
| `yakim-resilio-spring-cloud-gateway`               | 路由资源标识、可信身份桥接、响应式拦截                        |
| `yakim-resilio-spring-cloud-circuitbreaker`        | 公开 CircuitBreaker Factory API 适配及 Feign 合约 |
| `yakim-resilio-rule-nacos`                         | 配置订阅、验签、版本检查、本地缓存                          |
| `yakim-resilio-redis`                              | Spring Data Redis 同步/异步执行适配、Lua、共享配额协议     |
| `yakim-resilio-micrometer`                         | 有界指标及事件输出                                  |
| `yakim-resilio-control-plane`                      | 管理 API、发布工作流、授权、审计、Outbox                  |
| `yakim-resilio-console`                            | 独立 Vue 应用工程，构建产物可打包到控制面镜像                  |
| `yakim-resilio-testkit`、`yakim-resilio-benchmarks` | 虚拟时钟、契约测试、并发测试、基准                          |

Redis 插件复用宿主连接工厂，Nacos 插件复用可用的 `ConfigService`；条件装配必须覆盖“无 Redis、无 Reactor、无 Nacos”类路径测试。SDK
不额外开启每资源线程池或独立 HTTP 管理服务器。

## 四、资源模型、规则协议与易用性

### 4.1 统一概念

| 概念        | 含义                        |
|-----------|---------------------------|
| Resource  | 被保护的操作，例如路由、Feign 方法、业务方法 |
| Subject   | 调用主体，例如租户、用户、AK、IP        |
| Policy    | 限流、熔断、并发和故障策略组合           |
| Quota     | 具有稳定 ID 的配额执行域            |
| Snapshot  | 不可变、可校验的完整发布快照            |
| Admission | 本次是否准入及结构化原因              |
| Lease     | 已准入调用的占用和完成句柄             |
| Outcome   | 原调用的成功、失败、慢调用、取消等结果       |

资源名称必须低基数、稳定：Gateway 使用 routeId＋配置模板，MVC/WebFlux 使用路由模板，Feign 使用接口及方法签名。原始
URL、订单号、query、用户 ID 不能直接成为资源名。

匹配模板无法在早期过滤器取得时，使用明确的路由分组；不能把尚未模板化的路径无限登记为资源。

### 4.2 策略字段

V1 策略至少包含：

- 身份：`policyId`、`resourceSelector`、`subjectDimensions`、owner。
- 运行方式：`OFF / OBSERVE / ENFORCE`。
- 限流：`LOCAL / REDIS_SHARED`、平均速率、周期、burst、稳定 `quotaId`。
- 熔断：窗口类型、大小、最小样本数、失败率、慢调用阈值、OPEN 时长、半开试探数。
- 并发：`maxConcurrentCalls`，V1 等待队列为零。
- 失败策略：`FAIL_CLOSED / LOCAL_FALLBACK / FAIL_OPEN`。
- 降级配额：独立的每实例保底速率和 burst。
- 容量预算：资源数量、subject 数量、溢出策略。
- 发布信封：`schemaVersion`、`revision`、hash、签名、最低 SDK 能力、作用域。

阈值为零不兼任“禁用”“全部拒绝”两种含义。启停和强制拒绝使用显式字段，普通阈值采用明确的正值约束。

规则匹配采用多条 AND，每资源首期限额为 8 条。没有“后面的宽规则覆盖前面的安全规则”的隐含语义；冲突在发布前提示或拒绝。

不支持任意 SpEL、Groovy、动态 Java 脚本。参数提取使用注册的白名单 Extractor；提取器不允许任意网络或数据库访问。

### 4.3 接入体验

提供三种接入方式：

1. 编程式准入与完成 API，覆盖普通 Java 及非 Feign 客户端。
2. 注解只声明资源名、策略引用和显式降级入口，不把整套规则写在代码中。
3. MVC、WebFlux、Gateway、Feign 自动集成，普通端点不要求逐个写注解。

启动时验证规则、fallback 签名、提取器及冲突。清楚说明 AOP 自调用、private/final 方法等限制，提供编程式替代。

提供四个样例：MVC＋Feign、Gateway＋WebFlux、Redis 共享配额、K8s 灰度发布。易用性验收为：在依赖环境已就绪时，新开发者能在 30
分钟内完成接入、观察规则、发布一条保护策略并验证拒绝原因。

### 4.4 错误协议

内核返回结构化结果，不在每次正常拒绝时强制构造完整异常堆栈。

- 额度不足：HTTP 429，可附合理的 `Retry-After`。
- 熔断或并发容量不足：HTTP 503。
- Redis 不可用且拒绝：HTTP 503，区分于确知额度不足。
- 出站治理超时：按适配协议映射；Gateway 可映射为 504，不强制覆盖所有业务语义。

scoc 桥接输出现有 `R` 格式。外部响应不泄露内部规则、Redis key 或堆栈；内部事件保留完整拒绝链路以便诊断。

## 五、本地限流与热路径设计

### 5.1 默认算法：GCRA

采用 GCRA，以单个 `AtomicLong` 保存理论到达时间 TAT；使用相对单调时间，不假设 `System.nanoTime()` 为正值。

设平均速率为 r、桶容量为 B、计时单位每秒为 U，取 `T = ceil(U / r)`。单位成本请求在时间 t 满足 `t >= TAT - (B - 1) × T`
才准入，CAS 更新为 `max(t, TAT) + T`。

B 表示包含当前请求的总突发容量，不使用含糊的“额外 burst”。其语义是平均速率＋突发，不是“任何滑动窗口只能有 N 次”。

实现要求：

- 时间、速率、小数解析使用确定性规则和保守舍入。
- 校验乘加溢出、极小速率、长时间空闲及计时器回绕。
- CAS 重试不分配对象；高竞争下验证 CPU 占用，不能仅报告单线程数字。
- 无逐请求时间戳列表，无定时补充 token 的每资源任务。
- JVM 重启导致本地状态丢失，所以本地模式不承担持久配额账本职责。

对现有安全敏感精确滑窗规则，V1 保留旧实现作为明确的迁移兼容路径；未经语义确认，不自动改成 GCRA。需要完整替代时再交付独立命名、独立压测的滑窗算法插件。

### 5.2 快照和状态分离

规则在后台执行“解析→校验→预编译→原子交换快照”。请求持有所属快照及状态句柄直到完成，不在执行中混合不同策略。

算法运行状态独立于快照：热更新不能清空令牌债务、并发计数或熔断状态。参数更新通过代际协议和短重配置屏障处理，不能把两个独立原子变量的更新当作事务。

速率变化保守转换未偿还债务；缩小 burst 不能删除已经形成的债务。窗口类型等结构性变化必须明确统计重建策略，不能顺带强制关闭已打开的熔断器。

### 5.3 高基数防护

静态资源和动态 subject 分别设预算。首轮验证配置采用每 SDK 1,000 静态资源、10,000 动态 subject，实际可配置。

- key 使用无歧义编码，敏感值采用 HMAC/脱敏，不能只替换冒号造成碰撞。
- 身份缺失进入有界匿名桶或拒绝，不能“取不到身份就放行”。
- 活跃、有债务、OPEN 或有在途调用的状态不能被普通 LRU 丢弃后重新创建。
- 只有语义安全的空闲状态可回收；满容进入共享 overflow 桶或拒绝。
- 回收使用共享调度器、有界批次，防止清理本身造成长暂停。

## 六、Redis 集群共享配额

### 6.1 原子判定

采用 Lua GCRA，常量级运行状态。脚本一次完成读取权威参数、时间处理、判断、扣额和 TTL 更新。

- 使用 Redis `TIME`，不用业务 Pod 各自墙钟作共享配额依据。
- 使用经过精度验证的微秒或分段表示；epoch 纳秒超出 Lua number 整数精度，禁止直接使用。
- TTL 至少覆盖剩余债务，不提前过期重发 burst。
- 脚本命令数有界，不在请求路径全量遍历 subject。
- 同步客户端供 MVC，异步客户端供 Reactor；event loop 禁止阻塞。

Redis 时间仍可能跳变：回拨按上次时间保守处理，明显前跳告警或触发指定故障策略。数学上界必须注明时钟假设。

### 6.2 配额权威与键设计

每个 quota 的配置 key 和主体状态 key 使用同一 Redis Cluster hash tag。稳定身份包含环境、配额域和 `quotaId`，不包含 release
revision、Pod ID 或服务版本。

配置保存权威参数与 epoch，脚本读取该配置；SDK 不能将自己缓存的旧阈值写回 Redis。控制面通过单调 epoch CAS 更新投影。

这样可以避免：旧 Pod 使用高阈值、新 Pod 使用低阈值，共同操作一份计数却没有统一判定标准。

代价必须公开：同 quota 的主体状态集中同 slot，热点 quota 受单分片容量限制，不会随 Redis 分片数线性提速。确需分片时必须显式拆配额域，并承认已经改变总量语义。

Redis 也要设置 quota 级 subject 数量预算和分批回收索引，不能仅限制 SDK 内存而任由远端 key 无限增长。

### 6.3 故障策略

| 策略             | 行为              | 适用情况            |
|----------------|-----------------|-----------------|
| FAIL_CLOSED    | 不可用或结果未知则拒绝     | 登录防刷等敏感资源、额度优先  |
| LOCAL_FALLBACK | 使用独立每实例保底额度     | 普通业务、可用性优先但仍需保护 |
| FAIL_OPEN      | 放行并明确上报未受共享配额保护 | 经审批的特定资源        |

普通业务建议 LOCAL_FALLBACK，敏感资源建议 FAIL_CLOSED；每条共享规则发布时必须明确选择。

本地保底值必须独立配置，不能把全局 1,000 QPS 原样复制给每个 Pod。未配置合法保底值时拒绝发布该策略。

降级期间不再保证全局额度；本地总量受 Pod 数、重启和流量分布影响。平台必须展示 DEGRADED 状态及降级流量，不能继续标称严格共享限流。

### 6.4 超时和重复执行

Redis 超时代表执行结果未知，默认不重试、不补偿退款。客户端自动重连、超时重放行为必须显式检查。

`NOSCRIPT` 可在确定未执行时加载并重发；明确未执行的重定向可按协议处理。无法确认是否执行的故障不能重新扣额。

Redis 错误恢复只包围准入存储调用，不能包围业务执行。一旦取得允许结果，业务错误直接进入结果分类，不进入 Redis 降级逻辑。

### 6.5 一致性边界

1. 正常单主、固定策略和状态完整时可验证准入约束。
2. Redis 异步复制故障切换可能丢失已确认扣额，不能承诺金融级零超发。
3. Redis 使用专用 ACL 和键空间，优先独立实例，配置 `noeviction`；OOM/容量满按故障策略处理。
4. 多规则跨 slot 逐项执行，可能前面扣额、后面拒绝；接受保守少放，不承诺跨 slot 全有全无，不盲目退款。
5. 多 Pod 共享 quota 的参数变更由权威配置统一生效，不能按 Pod 灰度出两套总额度。
6. 灰度使用独立租户/资源域或影子流量。共享域保持同一 quota；不能为灰度加版本后缀多造一个桶。
7. V1 将限流算法、subject 维度、共享范围和 quotaId 的变更视为迁移操作，不开放无缝热切换。需要受控停流、排空并等待旧债务消退后统一切换，界面明确提示维护窗口。

如果将来要求故障切换仍绝对不超发，需要另行选择共识型配额服务及可用性取舍，不把这一目标含糊地归给 Redis Lua。

## 七、熔断、并发隔离和生命周期

### 7.1 熔断状态机

每实例本地维护 `CLOSED → OPEN → HALF_OPEN → CLOSED/OPEN`。熔断状态不放到 Redis 做全局共享，避免一次局部故障放大全服务故障及增加请求
RTT。

V1 支持 COUNT/TIME 窗口、minCalls、失败率、慢调用率、OPEN 时长、半开最大试探数和半开最长驻留时间。

实现采用有界环形结构和短临界区维护一致决策统计，锁内不得执行网络、回调或业务逻辑。OPEN 快速拒绝路径可使用只读状态检查；半开取探针必须原子化。

使用 epoch/permit 标识防止旧调用完成后污染新代际。取消或未开始的探针归还但不记成功；探针失败打开熔断器，达到完整成功条件才关闭。加入恢复
jitter，避免所有 Pod 同时探测下游。

LongAdder 可用于观测计数，不用于非原子 reset 后的精确熔断判定。先验证正确性，再决定是否值得做分片统计等复杂优化。

默认建议保护出站依赖，不自动对所有入站 Controller 启用熔断。

### 7.2 结果分类

- 技术异常、HTTP 5xx 可计失败。
- HTTP 4xx、业务拒绝、本地限流和用户取消默认不计依赖失败。
- `R.fail` 必须按业务域配置，不把所有业务失败统一当作依赖故障。
- 原调用失败先记录；fallback 成功不覆盖该失败。
- fallback 默认不递归进入同一资源；需保护时使用单独策略。
- 非 Feign 出站调用使用编程式接口接入，不能宣称 Feign 适配已经覆盖所有 HTTP 客户端。

迁移初始阈值参考当前配置：COUNT 10、minCalls 5、失败率 50%、OPEN 10 秒、半开试探 3。新服务模板可以另定，但不静默改变旧服务阈值。

### 7.3 并发隔离与准入顺序

采用非阻塞本地并发令牌，满额立即拒绝。V1 不建立每资源线程池和等待队列。

准入顺序固定为：可信身份/资源解析→熔断检查与探针→并发令牌→速率规则→业务执行→结果分类与释放。

后续准入失败，释放已取并发令牌和未使用探针；已消耗速率额度不退款。

同步任务直到真实返回才释放并发。调用方超时、Future cancel 或线程 interrupt 不证明底层任务已经停止，也不撤销外部副作用。

默认不自动重试。迁移时同时清点 Feign、Gateway、HTTP 客户端已有重试，避免多层重试放大流量或重复提交订单。

### 7.4 Reactor、Servlet Async 与流式请求

- Reactor 在订阅时准入，不在 Publisher 组装时扣额。
- 每个订阅独立 lease，完成、错误、取消和迟到回调只能终结一次。
- 使用 Reactor Context，不靠 ThreadLocal 跨调度器传递身份。
- 取消发生在异步 Redis 回复前，不得在迟到的允许回复后继续执行业务。
- Servlet async dispatch 不重复准入，通过异步生命周期完成清理。
- 流式请求在订阅存续期间占用并发；首包、idle 和 overall timeout 分开。
- SSE 不默认以整个会话时长判定慢调用。
- 对无法保证物理取消的底层任务，不能仅凭逻辑取消就释放真实占用；适配器要明确能力边界。

### 7.5 Feign 与安全链适配

实现 Spring Cloud 公共 `CircuitBreakerFactory` 合约，必要时提供 Reactive Factory；不依赖 Resilience4j
实现，也不是只包装 `Feign.Client`。

保留已有 `FallbackFactory` 行为，覆盖正常、异常、熔断拒绝、超时和 fallback
自身失败测试。当前 [RemoteUserFallbackFactory](file:///e:/scoc-service/cmp-scoc-api/cmp-scoc-api-system/src/main/java/com/tywl/cmp/scoc/api/system/RemoteUserFallbackFactory.java)
是直接验收对象。

V1 同一服务只启用一个 provider，以服务为单位迁移；不引入复杂的同 JVM 多 provider 路由。拒绝“两个 Factory 都注册，靠偶然 Bean
顺序工作”。

北向 JWT、南向 AK/SK 和 Kong 身份使用各自鉴权后的可信结果。不能相信用户提交的租户 Header，也不能把私有 IP 自动等同可信代理。Gateway
GlobalFilter 与 Spring Security WebFilter 是两条不同链，不能直接比较 order 值推断鉴权先后。

## 八、治理平台与数据模型

### 8.1 页面与角色

| 页面    | 必须具备的能力                                  |
|-------|------------------------------------------|
| 工作台   | 应用健康、覆盖率、拒绝率、配置延迟、降级和告警                  |
| 应用与实例 | SDK 版本、能力、PodUID、bootId、在线状态、实际 revision |
| 资源目录  | 自动发现、owner、保护状态、维度与基数预算                  |
| 策略管理  | 模板、双模式限流、熔断、并发、失败策略、冲突检查                 |
| 发布中心  | Diff、审批、灰度、目标集、ACK、部分失败、回滚               |
| 运行观测  | 放行/拒绝、耗时、熔断、并发、Redis 故障状态                |
| 事件与审计 | 变更证据、拒绝原因采样、审批轨迹、导出                      |
| 权限与集成 | 应用授权、机器身份、Nacos/Redis/监控/告警集成            |

角色按真实工作拆分：研发负责接入和草稿；SRE/发布者负责审批、生产发布和处置；审计员只读查看。生产高风险变更实施作者/审批人分离。

“模拟”分成两个功能：确定性的规则匹配/阈值校验，以及基于影子观测的影响估计。后者不是未来业务结果的确定预测。

### 8.2 PostgreSQL 表

使用独立 schema，例如 `resilio`，不直接写入 scoc 的业务数据表。

| 表              | 核心字段/约束                                           |
|----------------|---------------------------------------------------|
| application    | workspace、env、appKey、owner；作用域内 appKey 唯一         |
| resource       | applicationId、resourceKey、类型、维度、预算；应用内唯一          |
| rule_draft     | policyId、JSONB 内容、schemaVersion、contentHash、乐观锁版本 |
| policy_release | 不可变 payload、BIGINT revision、hash、签名、审批和状态         |
| release_target | 发布目标、实例代际、Redis 投影状态、超时/退役证据                      |
| instance       | app、PodUID、bootId、SDK 能力、心跳、期望与实际 revision        |
| ack            | release、实例代际、checksum、结果/原因；重复上报幂等                |
| outbox         | 聚合 ID、事件、幂等键、租约、重试次数、下次执行时间                       |
| audit          | 操作人、作用域、动作、Diff/hash、理由、审批与请求关联                   |
| grant          | 主体、角色、workspace/env/app 授权范围                      |

主键统一 UUID，revision 使用 BIGINT。发布流内 `(applicationId, env, revision)` 唯一；JSONB 保存结构化正文，常用查询字段单独建列。

索引覆盖作用域、状态、心跳时间和待执行 Outbox。已发布内容不可原地修改；草稿采用乐观锁。

控制面采用 MyBatis 持久化和 Flyway 增量迁移，数据库升级走独立 migration Job，不由全部 Pod 同时执行。审计、关键变更和 Outbox
在同一 PostgreSQL 事务写入。

### 8.3 管理 API

遵守当前项目 WAF 约束，查询 GET，写入 POST：

- `GET /api/v1/applications`、`/resources`、`/instances`。
- `POST /api/v1/rule-drafts/create`、`/{id}/update`、`/{id}/validate`、`/{id}/simulate`。
- `POST /api/v1/releases/create`、`/{id}/approve`、`/{id}/publish`、`/{id}/advance`、`/{id}/rollback`。
- `GET /api/v1/releases/{id}`、`/{id}/acks`、`/audits`、`/events`。
- `POST /api/v1/rules/{id}/archive`。
- SDK：`POST /sdk/v1/register`、`/heartbeat`、`/ack`。

写命令携带 `Idempotency-Key`，并发敏感命令携带 `expectedRevision`。同键不同内容返回冲突，不重复发布。所有 API
做服务端作用域校验，不能只隐藏前端按钮。

## 九、规则发布、灰度、回滚与离线运行

### 9.1 单一发布链路

```text
DRAFT → VALIDATED → APPROVED → PUBLISHING
                                     ├→ PARTIAL
                                     ├→ APPLIED
                                     └→ FAILED
```

1. 校验 schema、提取器、冲突、基数、SDK 能力和变更风险。
2. PG 事务写 release、target、audit 和 outbox。
3. 工作节点领取有租约任务；至少一次投递，幂等执行。
4. Redis 共享参数通过单调 epoch CAS 投影。
5. Nacos 使用 CAS 发布签名 JSON，内容含 revision 和 hash。
6. SDK 验签、校验能力、预编译并原子切换。
7. SDK 立即 ACK：revision＋checksum＋PodUID＋bootId＋结果。
8. 平台分别展示 Redis 实际投影和 SDK 实际应用状态，达到目标条件才 APPLIED。

Nacos 建议按环境 namespace 隔离，group 使用 `RESILIO`，DataId 使用 `resilio-${application}-policy.json`，与应用普通 YAML
分开；不通过 `@RefreshScope` 重建限流器。

### 9.2 部分发布和旧任务防护

PG、Nacos、Redis 没有跨存储事务。某一步成功而另一步失败时，不能只回退数据库状态就假装运行时已恢复。

- 发布任务按应用发布流串行协调。
- Nacos 内容 CAS＋revision 防止旧工作者覆盖新发布。
- Redis epoch 单调检查防止旧参数覆盖新参数。
- SDK 拒绝低版本、hash 不符、签名无效或不支持的快照。
- PARTIAL 页面显示哪个投影成功、哪些实例拒绝、超时或未确认。
- 补偿和回滚都创建更高 revision/epoch，承载旧策略内容，不把版本号倒退。

### 9.3 灰度与实例变动

本地规则可按稳定发布分组进行灰度；共享配额遵守完整 quota 域，不以 Pod 分组拆成两份额度。

发布记录目标快照，新生 Pod 必须加载所属组期望版本才 Ready。失联不是应用成功，也不是自动退役：平台分别展示目标覆盖率、在线 ACK
率和未确认实例。

超时默认暂停扩大发布，允许人工查看差异后继续或回滚。自动回滚只针对明确的发布安全失败，不能根据一条可能由主动保护导致的拒绝率上升盲目回滚。

### 9.4 启动和离线规则

建议心跳 15 秒并加 jitter，60 秒判离线；ACK 在应用后立即发送，不等待心跳。

- 已运行 SDK 断开控制面/Nacos，继续运行 Last Good Snapshot。
- 缓存内容带 scope、签名、revision、schemaVersion，不仅是本地裸 JSON。
- K8s `emptyDir` 不跨 Pod 重建，提供签名 ConfigMap seed，路径约定 `/etc/resilio/bootstrap-policy.json`。
- 关键资源首次启动没有合法规则或达不到部署规定的最低 revision 时不 Ready，不无声放行。
- seed 签名正确不代表最新，必须校验最低 revision 和允许的有效期策略。
- 本地 emergency 配置若存在，必须是显式、可审计、有有效期的部署动作，不能形成第二个日常规则管理入口。

首轮发布性能目标：10 应用、100 实例、单应用快照不超过 1 MiB 时，健康环境 SDK 应用延迟 p95≤5 秒、p99≤15 秒；这是待验证目标，ACK
覆盖不足不能算发布完成。

## 十、安全与可观测性

### 10.1 身份和授权

平台采用 OIDC Authorization Code＋PKCE，优先复用 scoc-auth-server；以标准 issuer、audience、claims 和授权范围对接，不硬编码
scoc 私有角色。

M0 核对 OIDC discovery、PKCE、claims、注销和机器客户端能力，必要时作为接入前置改造，不假定已有登录服务就完全具备这些配置。

- 平台权限范围是 workspace/env/app。
- 业务请求的 tenantId 只是流量主体，和管理租户不是同一个概念。
- 普通业务租户管理员不获得整个平台阈值写权。
- SDK 机器身份采用 TLS＋应用级 client_credentials，只能注册、心跳和 ACK 自己的应用。
- Nacos 读写账号分离；Redis 最小 ACL；密钥通过 K8s Secret 注入并支持轮换。
- 发布签名使用 Java 17 支持的 Ed25519，信封含 keyId；SDK 只需信任公钥集合，签名私钥不进入业务 Pod。
- 强制关闭保护/放行需要审批、理由、TTL 和审计；TTL 到期恢复由 SDK/权威配置执行，不能仅依赖控制面定时任务。

IP/用户/手机号不进入无界标签或普通 INFO 日志。HMAC 主体键的密钥轮换必须有过渡方案，否则会造成全量新桶。

### 10.2 指标与事件

Micrometer 指标覆盖：准入、拒绝、原调用失败、fallback、慢调用、并发、熔断转换、Redis 延迟和不确定结果、降级、配置应用延迟、subject
容量和遥测丢弃。

标签限于有界的 app/resource/rule/outcome/reason；不默认使用 user、IP、原始 tenant 或每个 release revision。meter
在启动/规则编译时受控登记，不能逐请求注册。

拒绝事件采样、聚合、异步输出，有界队列满可丢遥测并计数；**审计不能随遥测丢弃**，必须与管理事务一起持久化。

完整平台使用 Prometheus 提供时序查询，Alertmanager 提供告警分组、抑制和通知。控制面不自建时序数据库。

### 10.3 管理端安全

保持当前 Actuator 默认安全策略。为 metrics 使用独立内网 management port、无公网 Ingress 的 Service、NetworkPolicy
和只允许监控访问的安全链。

不开放 `env`、heapdump、任意配置写入等端点；SDK 不为了管理台再开一个公开管理端口。

## 十一、Kubernetes 部署与故障演练

### 11.1 交付形态

Helm 提供 `local` 和 `ha` values：

- local：单副本控制面，支持连接现有依赖；可选安装演示依赖与观测组件。
- ha：控制面 2～3 副本、Pod 反亲和、PDB、明确的滚动策略；PG/Nacos/Redis 使用独立高可用部署。
- 前端静态资源可随控制面镜像交付；大型场景再独立 CDN/Nginx，不作为首期必需进程。
- 提供应用样例 Deployment、Service、ConfigMap seed、Secret 引用、NetworkPolicy、ServiceMonitor/PodMonitor 可选模板。
- 不安装 Operator、CRD，不要求 Service Mesh。

### 11.2 运行约束

- Downward API 注入 PodUID，进程启动生成 bootId。
- 控制面 SIGTERM 停止领取新 Outbox，完成或释放租约。
- 业务 Pod 先停止接新请求，再有界 drain；流式业务明确最大等待与取消策略。
- liveness 检查进程，不把 Redis/Nacos 故障变成所有 Pod 重启。
- readiness 检查初始化和必需策略；运行中的共享限流故障通常按资源故障策略处理，避免同时摘除全部实例。
- HPA 参考 CPU、在途压力、发布队列等，不把被限流后的吞吐当作需求真相。
- 控制面初始资源可从 request 500m/512Mi、limit 2CPU/2Gi 起步，必须压测调整，不代表容量承诺。
- 构建 amd64/arm64 镜像，生成 SBOM、镜像签名和依赖许可证清单。

### 11.3 必做演练

1. 业务副本 3→10→3，验证 LOCAL 总量变化与 REDIS_SHARED 总量稳定性的区别。
2. 滚动更新期间新 Pod 加载规则、实例代际变更、ACK 和退役。
3. Nacos/控制面离线，已运行数据面继续保护。
4. Redis 超时、主节点故障、Cluster 重定向、脚本缓存丢失和容量满。
5. 配置乱序、并发发布、重复 Outbox、部分 ACK、SDK 拒绝不兼容 schema。
6. 慢下游、持续 5xx、恢复与半开探测。
7. 客户端取消、迟到 Redis 回复、同步任务不响应中断。
8. 突发高基数主体、单热点 quota、长连接和 24 小时长稳。

用户本地 K8s 是这些验证的执行环境，但本轮仅制定方案，不部署、不修改集群。

## 十二、scoc-service 接入与迁移清单

### 12.1 工程改动位置

| 现有位置或拟新增位置                                                                                                                                            | 实施内容                                                  |
|-------------------------------------------------------------------------------------------------------------------------------------------------------|-------------------------------------------------------|
| [根 pom.xml](file:///e:/scoc-service/pom.xml)                                                                                                          | 导入 yakim-resilio BOM，建立兼容与依赖检查                        |
| [integration/pom.xml](file:///e:/scoc-service/cmp-scoc-integration/pom.xml)                                                                           | 加入拟新增 `cmp-scoc-resilio-boot-starter`                 |
| 拟新增桥接 starter                                                                                                                                         | 适配可信身份、R 响应、已有客户端、宿主约定；MVC/Reactive 条件隔离              |
| [gateway starter](file:///e:/scoc-service/cmp-scoc-integration/cmp-scoc-gateway-boot-starter/)                                                        | 将限流 owner 切换为 yakim-resilio，保留路由、染色和灰度能力              |
| [common-core](file:///e:/scoc-service/cmp-scoc-integration/cmp-scoc-common-core/)                                                                     | 处理 registry、DistributedRateLimit 注解兼容和自动配置            |
| [resource-server](file:///e:/scoc-service/cmp-scoc-integration/cmp-scoc-resource-server/)                                                             | 隔离旧 R4j provider 传递依赖，迁移异常处理，不破坏认证链                   |
| [公共配置](file:///e:/scoc-service/nacos-config/local/application-common.yaml)                                                                            | 明确 provider、超时、yakim-resilio bootstrap 与安全 metrics 配置 |
| [网关管理 Controller](file:///e:/scoc-service/cmp-scoc-system/src/main/java/com/tywl/cmp/scoc/system/adapter/web/apigateway/GatewayConfigController.java) | 被接管范围的旧限流写入口只读/跳转，服务端拒绝旧入口双写                          |
| [网关命令服务](file:///e:/scoc-service/cmp-scoc-system/src/main/java/com/tywl/cmp/scoc/system/app/service/impl/GatewayConfigCommandServiceImpl.java)        | 不再直接发布已经移交给 yakim-resilio 的规则；其他网关配置不替换               |
| [OpenAPI starter](file:///e:/scoc-service/cmp-scoc-integration/cmp-scoc-openapi-boot-starter/)                                                        | QPS 逐项迁移；日量和 nonce 保留                                 |
| [Agent 模块](file:///e:/scoc-service/cmp-scoc-agent/)                                                                                                   | 评估对话用户/租户限流与流式并发，保留成本预算                               |
| [SMS starter](file:///e:/scoc-service/cmp-scoc-integration/cmp-scoc-sms-boot-starter/)                                                                | 保留手机号/IP 防刷和业务安全语义，未经确认不换滑窗语义                         |
| [前端](file:///e:/scoc-service/cmp-scoc-fe-ultimate/)                                                                                                   | 提供治理入口；旧限流编辑页对已接管范围停止写入                               |

注意，现有 Servlet 异常处理器将旧分布式限流异常与 R4j 条件装配关联。去除 R4j 时必须迁移这类兼容处理，不能只删除 JAR
后让剩余旧注解拒绝变成 500。

### 12.2 迁移顺序

1. 建立资源清单、实际旧语义、业务 owner、配额 scope 和新旧对应关系。
2. yakim-resilio 以 OBSERVE 运行，旧实现继续裁决；影子业务不重复执行。
3. Redis 影子使用独立 key 和容量预算，禁止扣现网额度。
4. 从 Gateway 低风险只读资源开始，逐服务切换 owner，不先全量替换登录/订单受理。
5. Feign 按服务切换 provider，验证 FallbackFactory、超时及业务结果分类。
6. 迁移 MVC/方法注解，再评估 OpenAPI/Agent/SMS 的通用部分。
7. 完成回滚演练与观察期后，才逐模块去除旧依赖。

一次请求可以受不同阶段的多道保护，但同一 quota 必须指定唯一执行位置，避免入口和后端重复扣同一业务额度。

影子结果存在反事实限制：被旧保护拒绝的请求没有真实下游结果，不能把这部分请求当成功样本计算新熔断器效果。

### 12.3 回滚

- 保留旧配置快照和明确的 provider/owner 开关，但不允许新旧平台同时写。
- 回滚规则通过新 revision 发布旧内容。
- provider 回滚按服务执行，不能启动两套切面叠加裁决。
- 写接口验证幂等、迟到成功、超时和客户端重试，yakim-resilio 不承诺撤销已经发生的副作用。
- 移除 R4j 前检查全 reactor dependency tree、AutoConfiguration.imports、异常处理与现有 FallbackFactory 测试。
- 路由、灰度染色、nonce、日预算、短信黑名单不在清理目标内。

## 十三、测试与性能验收

### 13.1 正确性优先

| 测试层       | 内容                                               |
|-----------|--------------------------------------------------|
| 单元/模型     | JUnit、虚拟时钟；GCRA 边界、精度、溢出、规则匹配                    |
| 并发        | jcstress/Lincheck；CAS、半开探针、代际、重复释放、热更新           |
| Spring 集成 | MVC/Reactive 独立类路径、条件装配、Feign Factory、fallback   |
| Reactive  | StepVerifier、BlockHound；取消、迟到回复、双订阅、背压、SSE       |
| 中间件       | Testcontainers Redis/PG/Nacos；脚本、CAS、Outbox、重启恢复 |
| 真实 K8s    | Redis Cluster 故障、HPA、滚动、网络隔离和控制面离线               |
| 长稳        | 24 小时检查堆、线程、连接、meter、subject 与拒绝事件增长             |
| 安全        | 越权发布、ACK 冒充、签名篡改、身份伪造、跨租户与管理端暴露                  |

固定策略、状态不丢失、同一稳定时钟域内，GCRA 应满足保守上界 `A(Δ) ≤ B + floor(Δ/T)`
。与外部物理时间比较时额外报告计时精度和时钟偏差；主从切换、状态丢失和本地保底场景单独量化，不套用稳态证明。

### 13.2 待验证的工程目标

| 指标       | 初始目标及条件                                                |
|----------|--------------------------------------------------------|
| core 体积  | JAR≤300 KiB，第三方运行时依赖为零                                 |
| 限流原语     | 预分配稳态 0 B/op，单线程平均≤300 ns                              |
| 组合准入/完成  | 无竞争平均≤2 μs；单独报告热点争用                                    |
| SDK 状态堆  | 1k 资源＋10k subject 场景新增堆≤64 MiB                         |
| HTTP 端到端 | 同负载同 CPU 下，低时延样例 p99 增量≤1 ms；实际业务 p99 增量≤5%，分别作为固定口径测试 |
| Redis 限流 | 同 AZ、网络条件满足时，新增准入 p99≤2 ms                             |
| 规则传播     | 100 实例健康环境 p95≤5 秒、p99≤15 秒                            |
| 对比改善     | 常用等价本地路径 CPU 或延迟改善20%，作为优化目标而非发布宣传既成事实                 |

上述均为候选验收目标，M0 固定硬件、JDK、工作负载和计算口径后才能测试。原语 0 B/op 不代表注解、HTTP、Redis 完整路径零分配。

### 13.3 公平压测方法

对照组：无保护、yakim-resilio、固定 GA 版本 Sentinel、当前 Resilience4j 2.2.0、项目原 Redis ZSET。

- 相同 JDK、CPU、GC、指标开关、请求模型和保护语义。
- GCRA 与精确滑窗不等价时分别报告，不用算法语义差异制造胜负。
- JMH 多 fork/warmup，线程 1/8/32/64，单热点/多资源，GC profiler。
- 限流正确性测试与极高速准入开销测试分开，不能让相同限额自然封顶的吞吐掩盖真实成本。
- 用 JFR/async-profiler/JOL 分析分配、锁争用和堆结构。
- k6 open model 验证 HTTP，报告 dropped iterations，避免 coordinated omission。
- 分开统计允许请求延迟、拒绝延迟、允许吞吐和拒绝率；不能靠快速拒绝大量业务让整体 p99 看起来更好。
- SDK 与完整治理平台的资源消耗分别报告。

未达到性能目标时，交付真实报告和优化清单；不得删除正确性保护、改变算法语义或关闭竞品指标以获得漂亮数字。

## 十四、实施阶段、工期与交付门槛

建议团队：3 名后端分别主责内核/适配/平台，1 名前端，QA/SRE 部分投入并安排交叉评审。预计 12～16 周；个人实施明显更长，不能按两周业务功能估算。

| 阶段           | 参考时间     | 交付物                                             | 退出门槛                                  |
|--------------|----------|-------------------------------------------------|---------------------------------------|
| M0 基线与环境     | 第1周      | K8s/存储/Redis/Nacos/PG/OIDC/观测清单，旧规则和性能基线，协议 ADR | 关键环境已确认，规则有 owner，压测口径冻结              |
| M1 内核及薄闭环    | 第1～3周    | 本地 GCRA、lease、熔断/并发骨架；最小规则页→发布→SDK→ACK→指标       | 并发不变量通过，三周内跑通完整链路的最小切片                |
| M2 Spring 适配 | 第3～6周    | MVC/WebFlux/Gateway/Feign/注解、scoc 桥接和样例         | 业务至多执行一次，无 event loop 阻塞和 provider 冲突 |
| M3 Redis 模式  | 第4～7周    | Lua、权威配置、epoch、故障策略、容量保护                        | 稳态上界通过，未知结果不重扣，故障语义可重复                |
| M4 完整治理平台    | 第2～10周并行 | 8类页面、RBAC、审批、Diff、灰度、ACK、回滚、审计、告警               | 完整治理闭环和越权测试通过，不把功能欠账后移                |
| M5 K8s/性能/故障 | 第9～13周   | Helm local/ha、基准报告、混沌测试、24h长稳、Runbook           | 生命周期和故障证据完整，性能结论真实可复现                 |
| M6 灰度及 GA    | 第12～16周  | 影子报告、分服务迁移、回滚演练、依赖退出与发布包                        | 完整平台、共享配额、K8s验收全部通过后发布1.0.0           |

版本建议：0.1.x 验证内核与薄闭环，0.5.x 完成适配和共享配额，0.9.x 完整平台 Beta，1.0.0 才承诺稳定 API/规则协议。阶段版本不是把用户确认的
V1 范围缩减。

最终交付应包含：BOM与SDK、控制面镜像、管理台、四类接入样例、Helm、数据库迁移、OpenAPI契约、规则JSON
Schema、兼容矩阵、基准报告、故障报告、迁移/回滚手册及运维Runbook。

### 实施检查表

- [ ] 固定语义、环境、资源 owner 和压测基线。
- [ ] 建立独立 yakim-resilio 仓库、BOM、模块依赖边界和兼容 CI。
- [ ] 完成内核状态机、限流、并发、代际与模型测试。
- [ ] 完成 Spring/Reactive/Feign 适配及恰好一次清理测试。
- [ ] 完成 Redis 权威配额、故障策略和 Cluster 验证。
- [ ] 完成平台、发布协议、权限、审计与离线启动机制。
- [ ] 完成 Helm、观测、压测、故障演练和长稳。
- [ ] 完成 scoc 影子、分服务切换、回滚与旧依赖退出。

## 十五、不可妥协的设计红线

1. 限流组件不能因为自身恢复逻辑重复执行业务。
2. 本地配额不是集群配额；Redis 降级后不能继续承诺总量约束。
3. 精确滑窗与 GCRA 不等价，安全敏感规则不得静默替换。
4. Redis 超时不能通用重试扣额；主从切换不能承诺绝对零超发。
5. 配置变更不能清空债务、并发或熔断状态。
6. 逻辑超时和取消不等于底层任务已停止。
7. fallback 成功不能掩盖原调用失败。
8. 规则发布必须可验证实际应用，不能只凭 Nacos 写成功就显示全量生效。
9. 回滚使用更高版本，不倒退 revision；旧任务不能覆盖新规则。
10. 关键资源无合法配置不得静默放行；SDK 不信任外部伪造身份。
11. 旧平台不能双写，业务日预算和 nonce 不能误删。
12. 没有实测证据，不宣称“全面超过 Sentinel”。

## 参考依据与当前状态

- [Spring Cloud 官方兼容矩阵](https://github.com/spring-cloud/spring-cloud-release/wiki/Supported-Versions)
- [Spring Cloud OpenFeign：CircuitBreaker、fallback 与重试说明](https://docs.spring.io/spring-cloud-openfeign/reference/spring-cloud-openfeign.html)
- [Redis Cluster 一致性及 hash slot 约束](https://redis.io/docs/latest/operate/oss_and_stack/reference/cluster-spec/)
- [Sentinel 官方能力说明](https://sentinelguard.io/en-us/docs/introduction.html)
- [scoc DDD/COLA 编程规范](file:///e:/scoc-service/docs/DDD-COLA架构编程规范.md)

设计阶段已核对项目相关代码和配置，当时未实施 yakim-resilio、未执行性能测试、未部署
K8s、未修改业务代码。所有性能数值都是待验证目标；本方案用于设计确认和后续实施拆分。

## 基础地基实施记录（0.1.0-SNAPSHOT）

以下为首次落地时的历史记录；后续已按用户确认统一项目和模块名称，并衔接用户创建的 GitHub 仓库及已有 README/LICENSE。

本批仅交付 M0/M1 的工程与本地准入基础，不代表任何完整里程碑验收通过。

- 已建立独立 Git 工程、父 POM、BOM、core、testkit 和可选 control-plane 模块；未创建提交或远端仓库。
- `mvn -B -ntp verify` 构建纯 Java SDK；`mvn -B -ntp -Pcontrol-plane verify` 包含控制面。BOM 不导入 Spring/JUnit 版本，core
  的非测试依赖由 Enforcer 禁止。
- `LocalGuard` 按固定资源预建复用，采用并发令牌→最多 8 条本地 GCRA 规则 AND→Lease；准入不执行业务，拒绝不构造异常，后续拒绝退并发但不退速率额度。
- `Admission.Allowed.lease()` 仅在真实任务结束后调用 `complete(Outcome)`；同步调用可用 try-with-resources 兜底为
  UNKNOWN，不能在异步任务尚未完成时关闭 Lease。
- 策略目前仅支持启动期固定配置，禁止通过重建 Guard/Limiter 模拟热更新。尚无熔断、动态 subject、OFF/OBSERVE、签名快照、热更新代际或共享限流。
- 控制面已建立包内 COLA 边界、Boot 3.5.16、MyBatis/Flyway/PostgreSQL 依赖及启动入口。尚无数据库表/迁移脚本、管理
  API、OIDC/RBAC、Outbox 或 UI，不能作为可用治理平台部署。
- 控制面运行需配置 `RESILIO_DB_URL`、`RESILIO_DB_USERNAME`、`RESILIO_DB_PASSWORD`；应用副本默认不执行
  Flyway。独立管理端口默认仅绑定回环地址并暴露 health，liveness 不依赖数据库，readiness 检查数据库。
- 本地 JDK 21 使用 `--release 17` 构建；15 项确定性/并发测试通过，完整 profile 打包成功。`jdeps` 输出仅 `java.base`，core
  字节码 major version 为 61。已配置 Java 17/21 CI，尚未取得远端 CI 或本地 Java 17 运行证据。
- 未执行 Spring Cloud 兼容测试、数据库联调、性能压测、jcstress、现网接入或 K8s 部署；未修改 scoc-service。

下一批优先补齐熔断代际、规则与状态分离协议及测试，再打通最小发布→SDK→ACK 闭环；后续适配器按方案逐模块新增，避免把空模块误认为已实现能力。

## 第二批：内核补齐设计与交付（0.1.0-SNAPSHOT）

- 范围限于 core/testkit：COUNT/TIME 熔断、半开探针与代际隔离、Lease 集成，以及本地规则参数更新；不包含 Redis、平台发布、UI、现网接入或
  K8s。
- 采用资源级短重配置屏障协调准入、完成与更新；不使用全局锁，不在锁内执行业务、网络或用户回调。core 继续仅依赖 JDK。
- 准入顺序为熔断探针→并发→速率→Lease。后续拒绝归还未使用探针及并发；速率额度不退款。Lease 至多一次完成；取消、UNKNOWN 不算成功，旧
  epoch 完成不得污染新代际。
- 熔断包含最小样本、失败率/慢调用率、OPEN 等待及恢复 jitter、半开探针上限和最长驻留时间；采用有界窗口及单调时钟。
- 不可变策略快照与运行状态分离；本地更新携带 expectedRevision，校验或转换失败保留旧版本及状态。并发降额保留真实占用；速率变化保守转换债务；参数更新不能关闭已
  OPEN 的熔断器。
- 本批仅支持同资源、同规则身份的参数调整，规则增删、身份迁移、熔断启停明确拒绝。窗口结构变化重建统计并隔离旧代际，但保留保护状态。
- 验收覆盖半开竞争、迟到完成、取消与重复释放、更新冲突、债务保留、并发降额及计时回绕；性能目标仍须独立实测，不将同步设计视为已达标。
- 设计及实际交付记录维护在本方案内，不另建设计文档；本批不自动提交或推送 Git。

### 本批实际交付

- 已实现 `CircuitPolicy`、有界 COUNT/TIME 窗口、`CLOSED/OPEN/HALF_OPEN` 状态机及恢复 jitter；失败率/慢调用率以整数基点比较。TIME
  整桶淘汰，边缘误差小于桶宽。
- `LocalGuard` 集成熔断与资源级屏障；`Lease` 保留准入 `PolicySnapshot`。未执行的调用使用 UNKNOWN 关闭；取消/UNKNOWN
  不记样本；时钟或随机源故障仍释放真实已终止的占用。耗时按完成采样计算，迟到记账不额外计入慢调用。
- 半开成功额度、当前 epoch 占用与跨代物理探针分别维护。半开超时、窗口切换、半开降额和重复完成均不得重置尚在执行的探针占用。
- `update(expectedRevision, nextPolicy)` 提供本地原子参数更新和结构化拒绝；本地 revision 从 0
  递增，不等同于平台签名发布版本。全部债务转换成功后才安装新参数；旧 Lease 继续持有原快照。
- 速率状态以 `D' = max(D, ceil(D × 新interval / 旧interval))` 保守转换；更新期使用 JDK BigInteger 防止中间乘法溢出，热路径不使用
  BigInteger。反复升降速率可能积累保守债务，超过安全范围拒绝更新并保留旧状态。
- 熔断参数变化隔离旧 epoch；窗口结构或慢阈值变化重建统计，其余已完成统计可保留。OPEN/HALF_OPEN 的本轮截止时间不变，新等待参数在下次进入对应状态时使用。
- 保留原四参 `LocalPolicy` 构造及准入/完成 API 的源码用法；熔断默认未启用。规则增删、重排、身份迁移和熔断启停仍需后续受控迁移方案。

### 验证证据与剩余边界

- 测试从 15 项增至 66 项：原有 15 项、本地熔断 30 项、参数更新 21 项，全部通过；包含 2,000 步独立 COUNT
  参考模型、虚拟时钟回绕、半开并发争抢、500 次更新与并发准入/完成交错等场景。
- 本地 Java 17.0.16 与 Java 21.0.10 执行 `mvn -B -ntp -Pcontrol-plane verify` 均通过；Java 21 纯 SDK 构建及 JaCoCo
  聚合检查通过。core 行覆盖率为 351/363（96.7%），分支为 232/264（87.9%）；报告在 testkit 的 `target/site/jacoco-aggregate/`
  ，未加入运行依赖。
- `jdeps --print-module-deps` 仍仅输出 `java.base`，字节码 major version 为 61；本次未新增第三方运行依赖。以上为本地证据，不代表已取得远端
  CI 结果。
- 尚未执行 jcstress/Lincheck、JMH、24 小时长稳、数据库联调或 K8s；资源级锁争用成本尚未量化。测试通过不代表完整 M1 或 V1 验收完成。
- 下一批推进最小发布→SDK→ACK 闭环，需补齐签名发布信封、快照校验及编译、平台/SDK 版本映射与失败 ACK；动态
  subject、OFF/OBSERVE、Redis、Spring 适配和治理平台仍按原路线实施。

## 第三批：真实中间件发布→SDK→ACK 闭环（0.1.0-SNAPSHOT）

### 环境与安全边界

- 执行环境为外部维护的 Docker Desktop `docker-desktop` 上下文（Kubernetes v1.31.1、3 节点、默认 `standard` local-path
  StorageClass）。检查期间集群曾由外部重启，API 端口从 `55676` 变为 `58529`；本次未重启、重建或修改集群配置。
- 全部资源限定在专用 namespace `yakim-resilio-local`，并要求 `app.kubernetes.io/part-of=yakim-resilio`
  与 `resilio.yakim.io/environment=local-integration` 两个 ownership 标签；遇到同名但非本项目资源即停止。未修改
  default/kube-system，未删除 PVC，未重启节点。
- 数据库、Nacos 账号、管理/机器凭据、SDK 会话与 Ed25519 密钥均在运行时随机生成并经 Secret 注入，不写仓库、不打印。仅暴露
  ClusterIP 与本机回环 port-forward，无 Ingress/NodePort。

### 模块与协议

- 新增 `yakim-resilio-rule-protocol`：Jackson 严格模式（拒绝重复/未知字段、标量强转、浮点转整型、尾随内容、`null`）、1 MiB
  长度上限、Ed25519 信封与 `SdkMessages`；Jackson 未进入 core。
- 新增 `yakim-resilio-rule-nacos`：真实 Nacos 订阅、验签、`SignedPolicyRuntime` 应用器与 `NacosPolicyClient`
  ；复用宿主 `ConfigService`，关闭时只移除自有监听，不关闭宿主客户端。
- 新增 `yakim-resilio-example-local`：纯 Java 编程式样例，真实调用 `LocalGuard`/`Lease`，提供业务、只读诊断与独立存活/就绪端点；不是
  Spring 自动适配器。
- 根 POM 将四个新模块纳入 `control-plane` profile，默认 SDK 构建仍只有 BOM/core/testkit；BOM 增加协议与 Nacos 制品版本。
- 签名字节采用固定域标识 `yakim-resilio/release/v1`、固定字段顺序、长度前缀、大端整数与排序后的能力集合，覆盖 schema
  版本、作用域、revision、能力、keyId 与 payload checksum；payload 以原始 UTF-8 字节 Base64 传递，外层 JSON 顺序不影响验签。

### 控制面与一致性

- 迁移脚本 `V1__local_release.sql`
  建立 `application`、`policy_release`、`instance`、`release_target`、`ack`、`outbox`、`audit` 七张表；`policy_release`
  由数据库触发器拒绝修改已发布正文、信封、checksum、幂等键与创建时间。
- 发布在单个 PostgreSQL 事务内完成幂等键校验、`FOR UPDATE` 分配 revision、写入不可变 release、冻结当前在线代际目标、Outbox
  与审计；后置 Outbox 写入失败时整个事务回滚。
- 首次 revision 0 的签名 seed 由 `RESILIO_ACTION=bootstrap` 的一次性 Job 在 worker 未启动时写入，读回验签并与 PG
  核对；已初始化流丢失配置时拒绝重建，不降级为无条件 `publish`。
- Outbox 双 worker 按应用流串行领取：PG 租约 30 秒、每 10 秒续租、递增 fence；网络调用在事务外执行，CAS 后统一 read-back
  判定，结果未知不重发写、也不凭返回值标记成功。旧 fence 与新代际写入均被数据库条件拒绝。
- ACK 由服务端会话反查实例代际；错误 PodUID/bootId、越域、错误 checksum、非目标实例和越权管理调用分别返回
  403/409，不以请求正文自报身份为准。重复成功 ACK 不计数，成功状态不被迟到失败覆盖。

### SDK 应用规则

- 单写者串行应用：验签与版本校验通过后，首次构建 `LocalGuard`，后续调用 `update`，成功后才更新平台 revision→本地 revision
  映射并原子落盘；落盘失败不撤销已应用规则，只重试持久化。
- 低版本、同版本异 hash、不支持的结构变更、无效策略全部拒绝并保留 Last Good；同版本同内容只重报成功 ACK，不重复更新、不清债。
- 首次启动必须取得不低于注册时最低 revision 的合法规则才 Ready；只有已验签的 last-good 支持控制面/Nacos
  离线重启，存活探针不依赖依赖可用性。

### 验收证据（本地真实环境）

- 中间件闸门：真实 Nacos 3.2.4 的管理员初始化、只读账号被拒写、namespace 级订阅权限、非空 MD5 CAS 与 gRPC
  订阅通知全部通过；PostgreSQL 与 Nacos 各自重启后，写入标记与管理员口令均保留。
- 发布闭环：真实 PG 事务→Nacos→双 SDK 应用→双 ACK 达到 APPLIED；同键同内容幂等、同键异内容 409、并发 expectedRevision
  仅一个胜者、回滚使用更高 revision。
- 故障与拒绝：篡改签名、错误作用域、未知 schema、不支持能力、同版本异 hash、无效策略、低版本均被 SDK 拒绝并保留 Last
  Good；投递成功但未回写 PG 时由租约接管 read-back 确认；旧 fence 写入被拒绝。
- 代际与离线：单 Pod 缺席时发布停留 PARTIAL 且新 Pod 不顶替旧目标；无合法最低版本的新实例只存活不就绪；控制面与 Nacos
  同时离线期间继续保护，SDK 重建后从 PVC 的 Last Good 恢复，依赖恢复后新发布闭环再次成功。
- 共 18 个真实验收用例通过，脱敏证据在 `target/local-integration-report/`。本地 85 项自动化测试（SDK 66、协议 5、SDK 运行时
  6、控制面 8）在 Java 17.0.16 与 21.0.10 下均通过；`jdeps` 仍仅 `java.base`，core 字节码 major version 61。

### 本批未尽事项

- 仅覆盖单应用、单资源、`LOCAL` 模式与参数调整；规则增删/重排、身份迁移、熔断启停、多资源原子快照仍需受控迁移方案。
- 未实施正式 OIDC/RBAC/审批、管理台、SQL 审计导出、Redis 共享配额、Spring/Reactive/Feign 适配与正式 Helm/HA；`kind`
  本地网络不提供已验证的 NetworkPolicy 强隔离。
- 本地 bearer 会话与 PodUID 绑定不等于生产工作负载身份证明，不替代 mTLS/SPIFFE；当前 K8s 清单是联调用 Kustomize，不是 M5
  交付的 Helm 包。
- 未执行 jcstress/Lincheck、JMH、24 小时长稳与多节点故障演练；控制面/Redis 性能与资源占用尚未量化。本批不代表完整 M1 或 V1
  验收通过。

## 第四批：Spring MVC 适配切片（对应 M2）

### 范围选择

- 785–790 列出的未尽事项分属四个方向：多资源快照协议、Spring 适配、Redis 共享配额、性能与 Helm。本批取 Spring
  适配，因为它是“让真实业务服务能用上”的前置。
- 只做 Servlet MVC。WebFlux（含 event loop 阻断与取消语义）、Gateway、Feign 不在本批，不宣称已支持。

### 模块与依赖边界

- 新增 `yakim-resilio-spring`：`@Governed`
  注解、`GovernedInterceptor`、`GovernedExceptionResolver`、`AdmissionResults`、`GovernancePolicySource`
  与 `FixedPolicySource`；只依赖 core 与 `spring-webmvc`，不引入 Boot；`jakarta.servlet-api` 为 provided。
- 新增 `yakim-resilio-spring-boot-starter`：`@AutoConfiguration`、`@ConfigurationProperties`、`signed-snapshot`
  策略来源；`rule-nacos` 为 optional 依赖。
- 两模块只进入 `control-plane`（全量）构建 profile；默认 `mvn verify` 仍只构建 BOM/core/testkit，core 仍零第三方运行依赖。

### 关键决策与理由

- **不用 AOP**：拦截器从 `HandlerMethod` 直接读注解，绕开自调用、private/final 方法与代理失效等一整类限制；非 MVC
  代码继续直接用 `LocalGuard`。
- **策略来源显式二选一**：`properties`（启动期固定 Guard，标明本地/应急）或 `signed-snapshot`
  （复用第三批发布链路）。不提供隐含默认与静默双源，避免形成第二个规则管理入口。
- **缺失策略的处理分离**：`@Governed` 显式声明但无有效策略时默认拒绝（`fail-on-missing-policy`）；MVC
  路由模式下未列入的路径直接放行，不对外宣称已受保护。
- **注解可声明期望 `policyId`**：非空且与来源提供的 ID 不一致时返回 `POLICY_MISMATCH`，用于发现配置漂移；来源不提供 ID
  时跳过校验（已在代码注释与 README 说明）。

### 生命周期与拒绝语义

- `preHandle` 取额并写入请求属性，`afterCompletion` 按 `AdmissionResults` 分类完成；通过 `AsyncHandlerInterceptor` 实现。
- Servlet 异步：首次分派准入后属性已存在，异步再分派直接复用，不重复取额；`afterConcurrentHandlingStarted`
  不释放占用（请求转异步时仍占用）。`Lease` 自身幂等，重复完成不会二次释放。
- 分类规则：2xx/3xx → SUCCESS；5xx 或异常 → FAILURE；4xx → CANCELLED，不记为依赖失败。
- 拒绝映射：`RATE_LIMITED` → 429
  且向上取整写 `Retry-After`；`CONCURRENCY_LIMITED`/`CIRCUIT_OPEN`/`NO_POLICY`/`POLICY_MISMATCH` →
  503。拒绝异常不携带堆栈，响应体仅含稳定原因码。
- `GovernedExceptionResolver` 实现 `HandlerExceptionResolver` 并以最低 order 注册，只处理自身异常，其余异常返回 null
  交回宿主解析链，不改变宿主错误契约；通过 `WebMvcConfigurer.configureHandlerExceptionResolvers` 接入，不依赖 Bean 顺序巧合。

### 验收证据

- 新增 23 项测试（`-spring` 17、`-spring-boot-starter` 6），全部通过：
    - 放行时业务恰好执行一次且并发释放；拒绝时业务零执行；
    - 会话内并发占满 → 503 `CONCURRENCY_LIMITED`；
    - 连续 5xx 触发 `CIRCUIT_OPEN` 503；连续 4xx 不触发熔断（证明 CANCELLED 不计失败）；
    - 业务异常只向上抛出一次且占用释放；
    - 未注解端点不受治理（不调用策略来源）；
    - 显式声明但无策略 → 503 `NO_POLICY`，可配置改为放行；
    - `policyId` 漂移 → 503 `POLICY_MISMATCH`，且不消耗额度；
    - 路由模板映射可治理未注解端点，且只匹配模板不匹配原始 URI；
    - **异步再分派只准入一次、业务执行一次、最终释放一次**；
    - 条件装配：默认不注册；非 Web 应用不注册；缺策略或参数非法时启动失败；`mvc.enabled=false`
      只关拦截器不关策略源；`signed-snapshot` 缺运行时时启动失败。
- 全量 108 项测试在 Java 17.0.16 与 21.0.10 均 BUILD SUCCESS；默认 SDK 构建仍 66 项通过；`jdeps` 仍仅 `java.base`。

### 本批未尽事项

- 未做 WebFlux、Spring Cloud Gateway、OpenFeign 适配，也未验证 event loop 阻断、响应式取消与背压；M2 退出条件中的“无 event
  loop 阻塞”尚未取证。
- 未做 SSE/流式请求的首包/idle/overall 超时分离；流式场景下并发占用将贯穿整个会话。
- 完成依赖 `afterCompletion`；容器未走到该回调时没有额外保底释放，也未实现跨请求重试或幂等重放。
- `properties` 策略源是本地/应急能力，尚无有效期、审计与强制下线约束；正式环境必须使用签名发布链路。
- 仍不做多资源原子快照（787）、Redis 共享配额、管理台与正式 Helm/HA（788–790）。

## 第五批：多资源原子快照与规则增删（对应 787）

### 范围与语义

- 787 要求多资源快照与规则增删不得部分生效。本批交付：一份快照可包含 1～32 个资源；资源集合、速率规则均可增删重排；整份快照要么全部生效，要么全部不变。
- 仍不支持：资源键与 `policyId` 的热迁移、熔断启停切换。后者会静默重置已 OPEN 的熔断器，与本方案红线 5 冲突。

### core：两阶段提交

- `LocalGuard` 新增 `stage(expectedRevision, next)` 与 `commit(staged)`，以及静态 `commitAll(List<StagedPolicy>)`；`update()` 保留为单资源入口，仍在同一屏障内完成预检与安装，因此并发调用仍只有一个胜者（已用 32 线程回归覆盖）。
- `stage` 无副作用：只做身份、revision、债务预转换与窗口预分配；`StagedPolicy` 为不透明令牌，构造器私有，只能由同一 Guard 提交。
- `commitAll` 按资源键排序后一次性锁住所有涉及屏障，提交阶段不做网络、不分配、不可失败；并发请求要么看到全部旧参数，要么看到全部新参数，不存在跨资源混合窗口。
- 速率规则改为按 `policyId` 匹配：已有规则保守迁移债务，新规则满桶起步，删除的规则丢弃其债务。后者与参数变更不同，已在审计与文档中区分。

### 协议：v2 兼容 v1

- `RuleDocument` 允许 1～32 个资源、资源键唯一；`compileAll()` 逐个校验，`compile()` 对多资源快照显式报错，避免误用。
- 新增 `schemaVersion 2` 与能力 `local.multi.v1`；`schemaVersion 1`（`local.single.v1`）仍可验证，保证第三批已部署数据不需要重新发布。
- 能力校验保持严格：声明了本 SDK 未知能力即拒绝；v1 不能承载多资源快照，v2 声明单资源能力也会被拒。
- 发布端默认输出 v2。

### 运行时与控制面

- `SignedPolicyRuntime` 从单 Guard 改为 `Map<resourceKey, (guard, localRevision)>`：先对所有资源预检，全部成功后统一提交，再一次性交换资源集合。
- 被移除的资源从集合中摘除后不再服务；已持有的 `Lease` 仍指向旧 Guard，可正常完成且只释放一次（已测试），回退重发时新建 Guard。
- `tryAcquire(String resourceKey)` 按资源取额；`resourceKeys()` 与 `view().resourceCount` 暴露当前集合；本地 revision 报最大值以兼容单资源语义。
- 控制面去掉“同身份”限制，改为计算新增/移除资源集合并写入审计 `detail`；发布仍保持单事务、幂等、expectedRevision 与 Outbox 语义不变。
- Spring 适配去掉 `resilio.spring.snapshot.resource-key`：可用资源集合由当前快照决定。

### 验收证据

- 测试从 108 增至 119 项（SDK 66→70、协议 5→8、SDK 运行时 6→9、Spring 23→24、控制面 8），Java 17.0.16 与 21.0.10 均 BUILD SUCCESS；默认 SDK 构建 70 项通过；`jdeps` 仍仅 `java.base`。
- 新增关键回归：stage 不改变状态、commitAll 全量生效并回报 revision、重复令牌与过期令牌被拒、速率规则增删重排、快照内单资源债务溢出拒绝整份快照且其他资源参数不变、移除资源后在途 Lease 仍可完成、重复下发不重复取额、v1 信封仍可验证。

### 本批未尽事项

- 未在真实 K8s 集群重跑 18 项验收；已将 v1 兼容矩阵与多资源用例放在单测层。真实环境仍为第三批的 v1 数据，需要一次重新发布才能切到 v2。
- 删除速率规则会直接丢弃该规则债务，属于放宽而非保守迁移；发布前的人工审阅与审计记录是当前唯一约束，尚无自动风险评分。
- 未做资源数上限以外的基数预算（静态资源 1,000、动态 subject 10,000 仍未建模）、未做 Redis 共享配额、管理台与正式 Helm/HA。

## 第六批：WebFlux 与 Gateway 适配（补全 M2 数据面）

### 范围与结构

- 第四批只做了 Servlet MVC；本批补 WebFlux 与 Spring Cloud Gateway，M2 的“无 event loop 阻塞”有了可测证据；Feign 与 CircuitBreakerFactory 仍留到下一批（provider 合约与 M2 退出条件相关）。
- 新增 `yakim-resilio-adapter`：抽出 `GovernancePolicySource`、`FixedPolicySource`、`RejectionCode`、`AdmissionResults`。这三项原本在 `-spring` 里，而 `-spring` 依赖 spring-webmvc；若不复用则 WebFlux/Gateway 只能复制策略来源或强行引入 MVC。
- 新增 `yakim-resilio-webflux`（依赖 adapter + spring-webflux）与 `yakim-resilio-spring-cloud-gateway`（依赖 adapter + spring-cloud-gateway-server）。

### 关键决策

- **资源键来源与 MVC 不同**：WebFilter 阶段取不到 `HandlerMethod`，故只能按路由模板匹配（`PathPattern`，不用原始 URI）；Gateway 直接用路由表的 `routeId`，稳定且低基数。
- **Gateway 只治理显式列入的路由**：未列入 `gateway.route-resources` 的路由原样放行。网关一旦默认 fail-closed，新增未登记路由会直接影响全站。
- **订阅时准入**：`Mono.defer` 保证每次订阅单独取额；同一 Publisher 多次订阅得到多个独立 Lease，与方案“每个订阅独立 lease”一致。
- **终止语义**：`doFinally` 按信号分类，`CANCEL` → CANCELLED（不计依赖失败），`ON_ERROR` → FAILURE，正常完成按响应码分类；Lease 自身 CAS 去重保证重复回调不二次释放。
- **无阻塞**：准入仅内存 CAS 与短临界区，无 I/O、无 ThreadLocal 传播，可直接跑在 event loop。
- **装配拆分**：把策略来源 bean 从 Servlet 自动配置中抽出为 `ResilioPolicySourceAutoConfiguration`（与 Web 类型无关），Servlet/Reactive/Gateway 三类自动配置共用同一条源与同一份配置；`-webflux` / `-spring-cloud-gateway` 在 starter 中是 optional 依赖，不在类路径时对应自动装配自动跳过。

### 验收证据

- 新增 18 项测试：WebFlux 10 项（放行一次并释放、未匹配路由不受治理、429 + Retry-After、503 并发、缺策略拒绝/可放行、错误计失败、4xx 不计失败、取消只释放一次且不开熔断、每订阅独立 Lease），Gateway 8 项（同组语义 + routeId 未列入不治理 + 无路由属性直接放行）。
- 全量 137 项测试在 Java 17.0.16 与 21.0.10 均 BUILD SUCCESS；默认 SDK 构建 70 项通过；`jdeps` 仍仅 `java.base`。

### 本批未尽事项

- Feign 与 Spring Cloud `CircuitBreakerFactory` 适配未做，M2 退出条件中的“provider 冲突”尚未取证。
- 未做 SSE/流式请求的首包/idle/overall 超时分离；流式场景下并发占用贯穿整个会话。
- WebFlux 未做身份维度（未使用 Reactor Context 传递主体）；需按真实身份分桶时仍待设计。

## 第七批：出站熔断与 Feign 适配（关闭 M2）

### 合约核实

- 以本地 `spring-cloud-commons:5.0.0`（对应 Spring Cloud 2025.0.0）的字节码为准：`CircuitBreakerFactory<CONF, CONFB extends ConfigBuilder<CONF>>` 继承 `AbstractCircuitBreakerFactory`，`configure(consumer, ids...)` 由基类实现（`configBuilder(id)` → consumer → `build()` → 写入内部 map），`create(id)` 与 `configureDefault` 子类实现；`CircuitBreaker` 只要求 `run(Supplier, Function)`，`ReactiveCircuitBreaker` 要求 `run(Mono, Function)` 与 `run(Flux, Function)`。
- 该版本没有现成的 `CircuitBreakerConfig` 类，因此配置类型由本适配器自定义，不复制 Resilience4j 代码。

### 实现

- core 新增 `LocalCircuitBreaker`：只含熔断语义的独立熔断器，复用内部状态机；同一 `Permit` 只能结算一次，重复结算被忽略；凭证跨实例使用直接报错。
- 新增 `yakim-resilio-spring-cloud-circuitbreaker`：阻塞与响应式两个工厂、`ResilioCircuitConfig`（百分比语义）、`CircuitOpenException`、`CircuitBreakerProviderGuard`。
- Feign 不需要单独包装 `Feign.Client`：开启 `feign.circuitbreaker.enabled` 后，Spring Cloud OpenFeign 从容器取 `CircuitBreakerFactory`，本适配器即生效。

### 关键决策

- **先记账再走 fallback**：先 `complete(FAILURE)` 再调 fallback，因此“fallback 成功”不会掩盖原调用失败（红线 7）；已用“两次 fallback 成功仍能打开熔断”验证。
- **不自动择一 provider**：自动配置刻意不加 `@ConditionalOnMissingBean`；两个 `CircuitBreakerFactory` 共存时由启动期守卫直接失败，把冲突暴露在部署阶段，而不是靠 Bean 顺序在流量上裁决。
- **配置在首次使用时固化**：与内核“重配置不得重置状态”一致；后续 `configure` 只对尚未创建的 id 生效，已在文档与注释声明。
- **百分比 → 基点夹到 1~10000**：避免 `0` 被误读为禁用；`maxWaitDurationInHalfOpenState=0`（Resilience4j 的“不限”）无法表达，已在配置类注释与 README 标注。
- **取消只记 CANCELLED**：响应式取消不计入失败，避免客户端断连把上游“熔断”掉。

### 验收证据

- 新增 29 项测试：core 7（阈值触发与重试建议、半开探针、取消不记成功、重复结算被忽略、跳实例凭证被拒、慢调用单独触发、熵源采样），CircuitBreaker 20（阻塞 9：成功/异常/失败优先于 fallback/开路不调用上游/半开恢复/按 id 隔离/默认值/状态跨 create 共享/非法阈值创建期失败；响应式 6：Mono 成功、错误先记账再 fallback、取消不记失败、开路抛 `CircuitOpenException`、Flux 完成、每订阅独立；守卫 5：无/单 provider 通过、两类冲突各自失败、阻塞+响应式可共存），starter 2（开关默认关闭、冲突导致启动失败）。
- 全量 166 项测试在 Java 17.0.16 与 21.0.10 均 BUILD SUCCESS；默认 SDK 构建 77 项通过；`jdeps` 仍仅 `java.base`。

### 本批未尽事项

- 未包含完整 Spring Cloud OpenFeign 端到端集成测试（需假服务端、负载均衡器）；本批验证的是 Feign 所依赖的 `CircuitBreakerFactory` 合约调用序列。
- 未做按响应码/业务码（如 `R.fail`）自动判定失败：当前由调用方决定是否计失败；方案要求的业务域配置仍未建模。
- 出站阈值目前来自 Spring Cloud 标准配置，尚未与签名快照统一；入站快照与出站配置仍是两条配置路径。
- M2 的“无 event loop 阻塞”已有 WebFlux/Gateway 单测证据，但尚未做 BlockHound 级别的运行期断言。

## 第八批：Redis 共享配额（判定引擎 + 真实 Redis 验收）

### 范围与取舍

本批交付**跨 Pod 共享配额的判定引擎**，而非端到端接线：`GovernancePolicySource.acquire(String resourceKey)` 没有 subject 维度，入站适配器的 subject 注入是独立设计（方案中的动态 subject 一节），不能在同一个切片里假装完成。因此本批产物是可被上层调用的 `QuotaDecision`，MVC/WebFlux/Gateway 的接线留待 subject 维度落地后一并做。

### 实现

- 新增 `yakim-resilio-redis`（`control-plane` profile）：`SharedQuotaRef`（环境/域/quotaId 三段稳定身份）、`SharedQuotaKeys`（hash tag + HMAC 主体摘要）、`SharedQuotaConfig`（权威参数 + 精度校验）、`SharedQuotaScripts`（`code:value` 结果编码）、`RedisSharedQuotaStore` / `ReactiveSharedQuotaStore`、`SharedQuotaEvaluator`、`SharedQuotaFailureHandler`、`SharedQuotaGuard` / `ReactiveSharedQuotaGuard`。
- 两份 Lua：`shared-quota-evaluate.lua`（读配置 + `TIME` + GCRA + 写债务 + TTL）与 `shared-quota-project.lua`（epoch 单调 CAS 投影）。
- 本地闸门新增 `scripts/local-integration.py redis-gate`：在 `yakim-resilio-local` 内起一次性 Redis 7.4（关持久化），按既有方式从本机镜像库导入各节点 containerd，端口转发后跑 failsafe 验收；缺少 `RESILIO_TEST_REDIS_URI` 时测试直接失败，不静默跳过。

### 关键决策

- **时间用微秒而非纳秒**：Lua 只有双精度，纳秒级 epoch 约 `1.7e18`，超 `2^53`；微秒级约 `1.7e15` 仍在安全区，并在构造期强制 `(burst-1)*step <= 2^52`，超限拒绝发布而不是运行期丢精度。
- **脚本返回单字符串 `code:value`**：阻塞与响应式客户端对数组结果的映射语义不同，统一成一条 bulk string 避免两侧解析分叉。
- **用 `EVAL` 而非 `EVALSHA`**：全文下发换来「确定只执行一次」；改缓存必须连同 `NOSCRIPT` 一次性重发一起改，不能只换命令。
- **状态跨配置变更保留 TAT**：换参数不清空、不换算债务，直接沿用绝对时间的 TAT 与新容忍窗口。收紧配置立即受限（已用真实 Redis 断言：发满 3 次后把步长从 200ms 收到 100ms，下一次立刻拒绝），不会因换配置白送一次突发；换算公式在 Lua 里会溢出双精度，故不采用。
- **算法标签记录在状态里**：标签不一致返回 `ALGORITHM_MIGRATION_REQUIRED` 走故障策略，禁止两种算法混算同一份状态；换算法必须迁移。
- **故障策略无默认值**：`FAIL_CLOSED` / `LOCAL_FALLBACK` / `FAIL_OPEN` 必须显式声明；`LOCAL_FALLBACK` 构造期强制提供独立的每实例速率，且保底条目数有上限，满容后拒绝新主体而不是淘汰已有桶。
- **只吞「权威不可用」**：`SharedQuotaUnavailableException` 与 `DataAccessException` 走降级；未知返回码、非法 subject 等编码缺陷原样抛出，不被降级掩盖。
- **投影不做降级**：`STALE` / `CONFLICT` 必须由调用方读取现存 epoch 后重新决策，不能重试同一次写入。

### 验收证据

- 新增 28 项单测（键布局与同 slot CRC16、配置精度与参数校验、三种策略与保底容量、结果翻译与异常边界）+ 11 项真实 Redis 验收（突发与等待、20 并发不超额、主体隔离与 TTL、一个步长后恢复、epoch 单调/并发冲突、收紧配置不白送突发、算法标签迁移、缺失配置与不可达 Redis 的策略行为、响应式与阻塞一致、响应式投影）。
- `python scripts/local-integration.py redis-gate` 在本地 K8s 集群内跑通，报告写入 `target/local-integration-report/redis-gate.json`。
- 全量 194 项测试 BUILD SUCCESS；默认 SDK 构建仍通过；`git diff --check` 干净。

### 本批未尽事项

- **未接入入站适配器**：需要 subject 维度（方案中的动态 subject/JWT 声明映射）先在 `GovernancePolicySource` 上落地。
- **仅验证单节点 Redis**：Cluster 的同 slot 特性用 CRC16 单测断言，主从切换下的丢扣减只用文档声明（不承诺零超发）；真实 Cluster 与主从切换演练未做。
- **控制面未写入共享配额**：`SharedQuotaEvaluator.publish` 已可用并有真实 Redis 验证，但控制面的发布 API / SQL 投影尚未接上，且出站阈值与共享配额配置仍是两条路径。
- 改算法/改身份需要人工清状态键，尚无自动化迁移工具；`EVALSHA` 脚本缓存与 `NOSCRIPT` 重发未做。

## 第九批（前半）：共享配额的 Servlet MVC 接线

### 范围与取舍

本批只做「判定引擎 → 真实请求」这一段：主体抽取、MVC 拦截器、装配与启动期校验。
**控制面的配额发布 API 与 SQL 投影尚未实现**，目前配额参数只能由测试或外部工具调用
`SharedQuotaEvaluator.publish` 写入，所以「谁改阈值」这个闭环还差一半。

### 依赖方向

`QuotaDecision` / `SharedQuotaRef` / `QuotaFailurePolicy` 从 `-redis` 下沉到 `-adapter`，
新增 `SharedQuotaRule`、`SharedQuotaRuleSource`、`SharedQuotaGate`（均为纯 JDK）。
否则 `-spring` 为了调 Redis 判定会被迫依赖 `spring-data-redis`，凡是使用 MVC 的项目都要多背一个 Redis 客户端。

### 实现

- `-adapter`：新增 `quota` 包（门面与规则），不引入任何 Web / Redis 类型。
- `-redis`：`RuleBasedSharedQuotaGate` 按规则自带的故障策略分派到三个 `SharedQuotaGuard`。
- `-spring`：`SubjectResolver` + `HeaderSubjectResolver`；资源解析抽成 `GovernedResources`，
  本地准入与共享配额共用同一套解析，避免两道闸保护到不同资源而无人发现。
- `-spring-boot-starter`：`ResilioSharedQuotaAutoConfiguration`，默认关闭；提供 Redis 实现或由使用方自行提供 `SharedQuotaGate`。

### 关键决策

- **排在本地准入之后**（order 0 vs 10）：本地已拒绝的请求不应再消耗一份全局额度。
- **自有拒绝不计为依赖失败**：`afterCompletion` 中 `GovernedRejectionException` 记为 `CANCELLED`，
  否则自己的限流会把自己熔断。
- **不匿名回落**：配置了规则却取不到主体时直接 `400 SUBJECT_MISSING`，
  不用 IP 或 anonymous 凑一个主体——那会把总量控制静默降级成来源级限流。
- **开启但拿不到 gate 就启动失败**：宁可部署失败，也不静默放行后仍对外声称已受保护。
- **规则用列表而不用 Map**：资源键常含 `:`，而 `:` 在 .properties 里是键值分隔符；
  已用测试实际复现过 `rules.[login:sms]` 被截断成 `rules.login` 导致绑定失败。
- **每条规则自带故障策略**：登录防刷用 `FAIL_CLOSED`、普通业务用 `LOCAL_FALLBACK`，因此门面收的是整条规则。

### 验收证据

- 新增 16 项测试：`-spring` 12（无规则不调权威、超出治理范围跳过、主体来源与自定义头、`429` 带重试建议、
  `503` 不复用额度不足、缺主体拒绝与可显式放宽、路由模板命中、**原始 URI 绝不作为资源键**），
  starter 4（默认关闭、开启但无 gate 启动失败、规则绑定生效、缺 failure-policy 启动失败）。
- 全量 210 项测试 BUILD SUCCESS。

### 本批未尽事项

- **控制面发布 API 与 SQL 投影未做**（本批另一半）；目前阈值只能通过代码/工具写入 Redis。
- **WebFlux 与 Gateway 的主体维度未接线**：`ReactiveSharedQuotaGuard` 已存在，但缺少 `SubjectResolver` 的响应式版本与装配。
- **降级不可观测**：`LOCAL_FALLBACK` / `FAIL_OPEN` 放行时无指标、无响应头，接入指标前不要当成已受保护。
- 端到端只有单测证据，尚未用真实 Redis 跑一次「请求 → 拦截器 → Lua」的完整链路。

## 第九批（后半）：控制面发布 API 与 epoch 投影

### 实现

- `V2__shared_quota.sql`：`resilio.shared_quota` 表，含 `epoch`（目标版本）与 `projected_epoch`（Redis 已生效版本），
  以及 `WHERE projected_epoch < epoch` 的部分索引。**刻意不复用 `resilio.outbox`**：那张表用 `release_id` 唯一外键强绑
  `policy_release`，复用它必须给已有发布链路加判别列。
- 领域：`SharedQuotaSpec`（参数校验直接复用 `SharedQuotaConfig`）、`SharedQuotaStore`、`SharedQuotaSink`。
- 应用：`SharedQuotaService` 的 `publish`（只落 PG）与 `project`（逐行独立结算）。
- 基础设施：`SharedQuotaMapper`（UPSERT 内递增 epoch）、`SharedQuotaJdbcStore`、`SharedQuotaRedisSink`、`SharedQuotaConfiguration`。
- 适配：`SharedQuotaController` 提供 `POST /api/v1/shared-quotas`、`POST /api/v1/shared-quotas/project`、`GET /api/v1/shared-quotas/{env}/{domain}/{id}`。

### 关键决策

- **发布与投影拆成两个动作**：发布短事务且可重放；绑在一起会出现「PG 已提交、Redis 写失败、调用方重试」的半可用状态。
- **epoch 在单条 UPSERT 内递增**（`epoch = q.epoch + 1`）：避免先读再写让两个并发发布拿到同一版本号。
- **应用层不认识 Redis**：`SharedQuotaSink` 是领域端口，`SharedQuotaRedisSink` 才碰 Redis；
  因此投影语义可以在没有 PG/Redis 的环境里单测。
- **只有 APPLIED / STALE 推进进度**：`CONFLICT` 保留待投影并记原因（说明有人绕过控制面改过配置），
  `UNAVAILABLE` 保留待投影下一轮重试；绝不把失败写成完成。
- **默认关闭**：属性缺失即不装配，否则既有本地联调环境会因为「没有 Redis」而启动失败；
  开启后缺 Redis 客户端或 HMAC 密钥一律启动失败。

### 验收证据

- 新增 8 项真实验收 `SharedQuotaPostgresIT`（真实 PostgreSQL 16 + 真实 Redis 7.4，闸门 `python scripts/local-integration.py quota-gate`）：
  迁移 DDL 与部分索引、同一配额 epoch 严格递增、16 线程并发发布不重号、参数取最新一次、
  投影游标只前进不回退、失败不推进进度、重复投影判为 `STALE`、发布→投影→Lua 判定完整链路。
- 新增 5 项单测（假 store 下的投影语义），全量 215 项 BUILD SUCCESS。

### 真实闸门拓到的两个 bug（单测与假实现永远拓不到）

1. **MyBatis 不能把 `Optional` 当作查询返回类型**：`Optional<Map<String,Object>>` 会让 MyBatis 尝试反射构造
   `Optional` 而报 `InaccessibleObjectException`。改为返回可空 `Map`，由存储实现在边界处包 `Optional`。
2. **两套 epoch 哨兵值不一致**：PG 用 `projected_epoch = 0` 表示「从未投影」，而 Redis 脚本要求
   「键不存在」传 `-1`。直接把 `0` 传下去会被判成 `CONFLICT`，首次投影永远不成功。
   修正：`SharedQuotaEvaluator.ABSENT_EPOCH = -1`，由 `SharedQuotaRedisSink` 在边界处转换。

（另：`spring-boot:repackage` 会把模块 artifact 换成 fat jar，failsafe 必须显式指定 `classesDirectory`，
否则连本模块的类都找不到。）

### 未尽事项

- **迁移未走 Flyway**：验收直接用迁移文本执行 DDL，避免改动本地库已有的迁移历史；
  真实部署时仍由 Flyway 执行，首次部署需要盯一眼。
- **无定时驱动**：投影需要调度器或运维触发；本批只给手动端点。
- **WebFlux/Gateway 主体接线、降级指标未做**。

## 第九批（收尾）：WebFlux 与 Gateway 的主体接线

### 依赖方向

主体与配额抽象放在 `-webflux`（`ReactiveSubjectResolver`、`ReactiveSharedQuotaGate`、`SharedQuotaBinding`），
网关模块依赖 `-webflux` 复用同一套抽象，而不是再写一份「主体从哪里取」。
`-redis` 不反向依赖 `-webflux`：它在 `-redis` 里只提供 `RuleBasedReactiveSharedQuotaGate`，
由 starter 用方法引用适配成 `ReactiveSharedQuotaGate`。

### 关键决策

- **不能用 ThreadLocal**：WebFlux 上一个线程处理多个请求，用 ThreadLocal 会把 A 请求的主体传给 B 请求，
  小流量下根本测不出来。因此主体只通过显式参数传递。
- **配额拒绝必须先释放本地 Lease**：两个适配器都在返回 429/503 前调用 `lease.complete(CANCELLED)`，
  否则并发位会泄漏——而且泄漏后表现为「偶发 503」，极难归因。
- **按规则自带策略分派**：曾一度在响应式门面里写死 `FAIL_CLOSED`，这会让声明 `LOCAL_FALLBACK` 的业务
  在 Redis 抖动时被全量拒绝，而声明 `FAIL_OPEN` 的登录防刷又等于没有防护。改为 `RuleBasedReactiveSharedQuotaGate`
  按 `rule.failurePolicy()` 分派，三个 `ReactiveSharedQuotaGuard` 在启动期建好。
- **降级不切调度器**：本地保底是纯 CPU 的 GCRA 计算，可以直接在 event loop 上完成。

### 验收证据

- 新增 10 项测试：WebFlux 6（配额拒绝释放本地并发位、503 区别于 429、缺主体 400、缺主体可放宽且不调门面、
  无规则不调门面、主体与整条规则透传），Gateway 4（routeId 映射、429+释放、缺主体 400、未列入路由不治理）。
- 新增 6 项补充测试：`-redis` 真实 Redis 2（响应式门面按规则策略分派、响应式路径与阻塞共享同一份 Lua），
  starter 4（默认不装配、开启但无 gate 启动失败、规则绑定进 `GovernedWebFilter`、缺 failure-policy 启动失败）。
- 闸门：`redis-gate` 13 项真实验收全绿；全量 229 项 BUILD SUCCESS。

### 未尽事项

- 降级指标仍未接；`LOCAL_FALLBACK` 在响应式侧默认无保底速率（starter 传 null），
  判定会落到「未配置」而拒绝——语义安全，但不是使用者预期的行为，需接配置化保底速率。
- 无「WebFilter → 门面 → 真实 Redis」的整链端到端（现有真实验收覆盖门面与 Lua，不覆盖过滤器与其装配）。

## 第十批（前半）：控制面 OIDC 验签与 RBAC

### 范围与前提

本机没有可用的 OIDC issuer，因此只能用「JDK 生成的 RSA 密钥对 + 本地 HTTP JWKS 端点」充当测试 IdP。
能做到的是：**真实签名与真实验签的完整链路 + 基于声明的授权**。
做不到的是：真实 IdP 的发现文档、密钥轮换演练、多算法协商、刷新令牌与控制台登录。
**不得声称生产安全已就绪。**

### 实现

- 领域新增 `AdminAuthorizer` 端口与 `Principal`；`MachineService.admin` 从「布尔判定」改为「返回主体」，
  调用方无需改动。
- `security` 包：`Jwks`（只接受 RSA/RS256）、`JwtVerifier`（RS256 验签 + iss/aud/exp/nbf/sub）、
  `JwksSource` + `HttpJwksSource` + `CachingJwksProvider`（TTL + 保留 last-good）、
  `RbacPolicy`、`OidcAuthorizer`、`StaticAdminAuthorizer`。
- `SecurityConfiguration`：默认静态令牌（与既有 18 项验收行为一致），`resilio.security.enabled=true` 才切 OIDC。

### 关键决策

- **算法在验签前固定为 RS256**：不让令牌头的 `alg` 决定验签方式，避开 `alg=none` 与 HS256 密钥混淆。
- **角色只认 `roles` 声明**，不把 `scope` 当角色。
- **401 与 403 分开**：令牌不可信 → 401（应重新取令牌）；令牌可信但无权 → 403（重试无用）。
  混成一个码会让客户端在无权限时反复刷令牌。
- **未声明的操作默认拒绝**：授权表遗漏时结果必须是 403，而不是默认放行。
- **JWKS 刷新失败保留 last-good**：首次获取失败仍直接拒绝（没有可信公钥就不能放行）。

### 真实闸门拓到的两个 bug

1. **`split("\\.")` 丢掉尾部空串**：`alg=none` 令牌的第三段为空，被拆成 2 段后报成
   `MALFORMED_TOKEN`，把一个「典型的验签绕过」伪装成了格式错误。改为 `split("\\.", -1)`。
2. **从静态令牌路径照搬的长度区间（39~263）会误伤合法 JWT**：声名一多就会超 263 而被判成
   `BEARER_REQUIRED`；而长度对字符串比较没有任何安全价值。已删除长度限制，只校验前缀与非空。

### 验收证据

- 新增 10 项测试（真 RSA 密钥对 + 真实 HTTP JWKS）：有效令牌提取主体与角色、篡改载荷→`BAD_SIGNATURE`、
  `alg=none`→`UNSUPPORTED_ALG`、错 iss/aud/exp/nbf/缺 exp、未知 kid、非 JWT、RBAC 只读角色不得写、
  未声明操作默认拒绝、401/403 区分、JWKS 刷新失败保留 last-good、首次失败即拒绝。
  全量 239 项 BUILD SUCCESS。

### 未尽事项

- **无真实 IdP**：发现文档、令牌轮换、多算法、OIDC 登录回调与会话均未做。
- **拒绝审计未落库**：目前只返回稳定原因码，未写审计表。
- **只有单一操作粒度**：`action` 是全局一份，尚未按端点细分。

## 第十批（中段）：按端点细分权限 + 拒绝审计落库

### 实现

- `AdminAuthorizer.authorize(auth, action)`：action 由调用点传入。之前焊在 bean 上，
  一个进程里多个端点等于共用一个权限点；现在发布端点用 `release:write`，配额端点用 `quota:write` / `quota:read`。
- `AuditingAdminAuthorizer` 装饰器 + `AuditStore` 端口 + `resilio.security_audit`（V3 迁移）。
- 配置从单个 `action` 改为 `actions` 列表，未列出的操作由 `RbacPolicy` 默认拒绝。

### 关键决策

- **审计通过与被拒都记**：只记失败看不出「谁曾经有权限」，出事时回答不了「他当时做了什么」。
- **审计写入失败不改变鉴权结果**：审计是观测手段，不是准入条件；
  让审计表写不进去变成「管理面全部不可用」，就是把观测缺陷放大成可用性故障。代价是极端情况可能丢条目，因此必须留告警。
- **未认证的主体记 anonymous**：没有可信身份可用，不编造；原因码仍保留，便于排查暴力尝试。

### 验收证据

- 新增 5 项测试：审计（通过记 actor、拒绝记 anonymous+原因码并重新抛出、
  审计失败不把 401 变 500、null 存储降级为 NOOP）+ 按端点 action（只授权 `release:write` 的角色做不了 `quota:write`）。
- 全量 244 项 BUILD SUCCESS。

### 未尽事项

- 审批流、SQL 审计导出、控制台登录仍未做。

### 补验：审计表已并入真实 PG 闸门

`SharedQuotaPostgresIT` 从 8 项扩到 11 项，新增：V3 迁移 DDL 真实执行并建出表与 `security_audit_actor` 索引；
`SecurityAuditMapper.record` 写入 GRANTED/DENIED 并能原样读回（含 `created_at` 默认值）；
以及**数据库层 CHECK 约束**（`result='MAYBE'` 被拒）。
最后一条的意义：如果只在 Java 里枚举结果，一条手工 SQL 就能写进非法状态，审计则不可信。
`python scripts/local-integration.py quota-gate` 全绿。

## 第十批（审批）：状态机与安全规则

### 已确认的产品语义

- 审批范围：**策略发布 + 共享配额变更**（两者都是改全网行为）；只读接口不审批。
- 自审：**默认禁止**，带一个显式开启的应急开关；开启后自审必须写原因，并落 `self_approved` 标记。
- 批准后：**只置状态**，执行仍需另一次 `release:write` 调用。

### 实现

- `V4__approval.sql`：状态 CHECK 约束、待决策部分索引、按 target 追溯的索引。
- 领域：`ApprovalState`（终态不可变）、`ApprovalRequest`、`ApprovalStore`（条件更新）；
- 应用：`ApprovalService`（提交 / 批准 / 驳回 + 全部安全规则 + 审计）。

### 关键决策

- **审批的是内容而不是意图**：批准必须回传提交时的 `payloadHash` 并匹配，否则 `PAYLOAD_CHANGED`。
  只有 action 的审批，等于批完之后换内容也查不出来。
- **条件更新放在存储层**：`WHERE state='PENDING'`，两个审批人并发时恰好一个成功；
  「先查再写」的间隙里第二个审批人必然挤进来。
- **过期惰性判定**：决策与查询时按 `expires_at` 判，不依赖定时任务——
  否则没有调度器的环境永远不过期。
- **驳回必须给原因，但不需要摘要**：驳回什么都不会执行，要求摘要只是仪式感。
- **批准不执行发布**：合并两步等于审批人间接拿到执行权，四眼原则就失效了。

### 验收证据

- 新增 11 项单测（假存储 + 可控时钟）：提交初态与截止时间、默认拒自审、
  应急自审必须写原因且被标记、摘要不符/缺失被拒、驳回需原因、终态不可二次决策、
  过期惰性置 EXPIRED、并发抢决策报告 ALREADY_DECIDED、不存在、拒绝也入审计、TTL 必须为正。
- 全量 255 项 BUILD SUCCESS。

### 未尽事项

- **只有领域与状态机，尚无持久化实现与接口**：`ApprovalMapper` / Controller / 配置尚未写；
  V4 迁移也未在真实 PG 上执行。
- **发布链路还没接审批检查**：目前 `release:create` 不要求持有 APPROVED 的审批单，
  即审批尚未成为发版的强制前置。
- 审批人身份仍来自调用方传入的 subject，未限定「必须持某个权限才能审批」。

## 剩余工作规划（对应 787–790 中尚未完成部分）

按依赖与可验证性排序；每批均要求可独立构建、可单独验收。

| 批次 | 范围 | 主要阻塞/风险 |
|---|---|---|
| 第九批（收尾） | 降级指标、响应式保底速率配置化、投影定时驱动、Flyway 迁移实跑 | 均可在现有模块增量做 |
| 第十批（后半） | 真实 IdP 对接（发现文档/轮换/多算法）、刷新令牌与会话、审批流、SQL 审计导出 | 需可用 OIDC issuer；本机只能用测试 IdP，不能声称为生产安全 |
| 第十一批 | 管理台（8 类页面） | 工作量大；需与后端 API 同步交付，不能只交静态页 |
| 第十二批 | 性能与长稳：jcstress/Lincheck、JMH、k6、24h 长稳、正式 Helm/HA | 需固定硬件与压测口径；24h 长稳无法在单次会话内完成 |
| 待定 | 基数预算（静态资源/动态 subject）、SSE 超时分离、`afterCompletion` 保底释放、删除规则的风险评分、出站阈值并入快照 | 均可在现有模块内增量完成，优先级次于上述功能批次 |

不将“全部补齐”整体声明为已完成：上述每批仍需要独立的实现、测试与验收证据。
