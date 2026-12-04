# yakim-resilio
自研限流熔断项目，目标架构为「纯 Java 轻量治理内核 + Spring 生态适配器 + 独立治理控制面」。

当前版本：`0.1.0-SNAPSHOT`，处于基础框架建设阶段，尚非完整治理平台。

## 工程结构

| 模块 | 当前内容 |
| --- | --- |
| `yakim-resilio-bom` | SDK 制品版本管理，不覆盖宿主 Spring 版本 |
| `yakim-resilio-core` | 纯 JDK 本地 GCRA、并发门控、多规则 AND、准入结果与 Lease |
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

现有 15 项测试覆盖 GCRA 突发与计时器回绕、固定时钟竞争上界、多规则拒绝回退及 Lease 并发完成。CI 配置包含 Java 17/21 SDK 构建和 Java 17 控制面构建。

## 控制面配置边界

控制面启动需配置 `RESILIO_DB_URL`、`RESILIO_DB_USERNAME`、`RESILIO_DB_PASSWORD`，不提供默认数据库凭据。

- 业务端口默认 `8080`；管理端口默认 `127.0.0.1:8081`，仅暴露 health。
- Flyway 默认禁用，后续数据库迁移由独立 Job 执行。
- 当前尚无数据库迁移脚本、治理 API、认证授权、Outbox 或管理台，不作为可用治理服务部署。

## 当前能力边界

本地策略仅支持启动期固定配置。按稳定资源预建并复用 `LocalGuard`，不可逐请求创建，也不可通过重建限流器模拟热更新。

`Lease` 只能在真实任务结束后完成或关闭；逻辑超时、取消或中断不等于底层任务停止。后续速率规则拒绝会释放并发占用，但不退回先前已消耗的速率额度。

熔断、规则热更新、Redis 共享配额、Spring/Reactive/Feign 适配、发布与 ACK 闭环、UI 和 Kubernetes 部署仍待实现。性能指标尚未实测。

详细路线见 [实施方案](yakim-resilio_自研治理框架实施方案.md)。方案中的宿主项目与本地文件链接属于设计依据，并非本仓库的运行依赖。

## 许可证

[Apache License 2.0](LICENSE)。
