# yakim-resilio
自研限流熔断项目，目标架构为「纯 Java 轻量治理内核 + Spring 生态适配器 + 独立治理控制面」。

当前版本：`0.1.0-SNAPSHOT`，处于基础框架建设阶段，尚非完整治理平台。

## 工程结构

| 模块 | 当前内容 |
| --- | --- |
| `yakim-resilio-bom` | SDK 制品版本管理，不覆盖宿主 Spring 版本 |
| `yakim-resilio-core` | 纯 JDK GCRA、COUNT/TIME 熔断、并发隔离、多规则 AND、Lease 与本地参数热更新 |
| `yakim-resilio-testkit` | 虚拟时钟、确定性与并发测试 |
| `yakim-resilio-control-plane` | Spring Boot 3.5.16 启动入口、包内 COLA 骨架及数据库依赖 |

父工程坐标为 `com.yakim.middleware.resilio:yakim-resilio-parent`。Java 包名保留 `com.yakim.middleware.resilio`，环境变量仍采用 `RESILIO_*` 前缀。

## 构建与测试

要求 JDK 17+、Maven 3.8.2+；统一按 Java 17 编译。

```bash
# 纯 Java SDK，不解析控制面的 Spring/数据库依赖
mvn -B -ntp verify

# 包含控制面并生成可执行 JAR
mvn -B -ntp -Pcontrol-plane verify
```

现有 66 项测试覆盖 GCRA、熔断窗口与状态机、半开竞争及跨代占用、Lease 至多一次完成、参数更新冲突/溢出回退和并发版本一致性。本地 Java 17.0.16、21.0.10 均已通过全部测试及控制面打包；CI 配置包含 Java 17/21 SDK 构建和 Java 17 控制面构建。

可选覆盖率检查（不增加 core 运行依赖）：

```bash
mvn -B -ntp org.jacoco:jacoco-maven-plugin:0.8.12:prepare-agent verify org.jacoco:jacoco-maven-plugin:0.8.12:report-aggregate
```

报告位于 `yakim-resilio-testkit/target/site/jacoco-aggregate/index.html`；本批 core 行覆盖率 96.7%、分支覆盖率 87.9%。覆盖率不替代 jcstress、压测或长稳验证。

## 控制面配置边界

控制面启动需配置 `RESILIO_DB_URL`、`RESILIO_DB_USERNAME`、`RESILIO_DB_PASSWORD`，不提供默认数据库凭据。

- 业务端口默认 `8080`；管理端口默认 `127.0.0.1:8081`，仅暴露 health。
- Flyway 默认禁用，后续数据库迁移由独立 Job 执行。
- 当前尚无数据库迁移脚本、治理 API、认证授权、Outbox 或管理台，不作为可用治理服务部署。

## 当前能力边界

按稳定资源预建并复用 `LocalGuard`，不可逐请求创建，也不可通过重建 Guard 模拟热更新。原四参 `LocalPolicy` 构造方式保留，默认不启用熔断；五参构造可配置 `CircuitPolicy`。

- 准入顺序：熔断探针→并发→速率→Lease。后续拒绝归还探针及并发，不退回先前已消耗的速率额度。
- `Lease` 只能在真实任务结束后完成或关闭；未执行业务使用 `close()`（UNKNOWN），取消和 UNKNOWN 不计成功/失败/慢调用。逻辑超时、取消信号或中断不等于底层任务停止。
- 熔断比例采用基点，`5000` 表示 50%；失败率或慢调用率达到阈值即触发。半开任一失败/慢调用重开，完整非慢成功才关闭；旧代结果只释放占用，不污染新代统计。
- COUNT 精确保留最近 N 个有效结果；TIME 使用 N 个固定宽度时间桶，整桶淘汰，窗口边缘误差小于一个桶宽。状态及超时在准入/完成时惰性推进，无后台定时任务；`circuitStatus()` 只读取最近状态。
- `snapshot()` 返回从 0 开始的本地 revision；`update(expectedRevision, nextPolicy)` 原子安装参数，返回 `PolicyUpdate`。本地 revision 尚不是平台发布版本；`Lease.snapshot()` 始终保留准入版本。
- 仅支持同资源、同策略 ID、同速率规则 ID/顺序的参数调整。规则增删、重排、身份迁移、熔断启停返回 `UNSUPPORTED_CHANGE`；版本冲突、债务溢出拒绝整次更新。
- 并发降额保留真实占用，跨代物理探针不被重置。窗口结构或慢阈值变化重建统计；熔断参数变化切换 epoch，但不关闭 OPEN/HALF_OPEN、不改变本轮截止时间。
- 速率债务采用 `D' = max(D, ceil(D × 新interval / 旧interval))`，不按新 burst 截断。反复升降速率可能累计保守债务，超出安全范围返回 `DEBT_OVERFLOW`，不静默清零。

动态 subject、OFF/OBSERVE、签名快照及远端规则发布、Redis 共享配额、Spring/Reactive/Feign 适配、发布与 ACK 闭环、UI 和 Kubernetes 部署仍待实现。资源级屏障的争用成本及其他性能指标尚未实测。

详细路线见 [实施方案](yakim-resilio_自研治理框架实施方案.md)。方案中的宿主项目与本地文件链接属于设计依据，并非本仓库的运行依赖。

## 许可证

[Apache License 2.0](LICENSE)。
