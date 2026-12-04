# 审批强制前置（enforce-release）分阶段启用清单

适用版本：`0.1.0-SNAPSHOT`，对应迁移 `V4__approval.sql`。

## 0. 为什么需要一个分阶段清单

打开 `resilio.approval.enforce-release=true` 之后，`POST /api/v1/releases/create` 与
`.../rollback` 必须携带**已批准且内容摘要完全一致**的审批单，否则一律 `403 APPROVAL_REQUIRED`。
任何仍在直接调发布接口的自动化脚本会**立刻全部失败**。这不是一个可以随手打开的开关。

## 1. 先决条件（缺一项都不要开始）

| 项 | 检查方式 | 不满足的后果 |
|---|---|---|
| `resilio.approval.enabled=true` | 配置项存在且为 true | 闸门 bean 根本不注册，`enforce-release` 静默无效（已加启动期守卫，见 §6） |
| V4 迁移已执行 | `SELECT to_regclass('resilio.approval')` 非空 | 闸门查询报错，发布全挂 |
| RBAC 已授予 `approval:submit` / `approval:decide` / `approval:read` / `audit:read` | `resilio.security.actions` 列表 | 审批接口 403，无人能提交或决策 |
| `resilio.security_audit` 可写 | 审计导出接口能返回至少 0 行（不报错） | 审批决策无痕迹，出事无法追责 |
| 已有两名以上可用主体 | IdP 中至少两个非同一 `sub` 的账号 | 自审默认禁止，单人环境无法完成发布（除非开应急通道） |

## 2. 语义与不可逆点（先讲清楚再动手）

- **审批绑定的是命令哈希**：`sha256(RuleCodec.write(Create))`，已覆盖 `scope`、`expectedRevision`、
  `policy` 与 `reason`。**改其中任何一字段都必须重新审批**。
- **幂等重试仍要审批**：同一 `Idempotency-Key` + 同一 commandHash 的重复 `create` 会返回既有发布，
  但入口处的审批检查在幂等分支之前，所以重试同样要带审批单——好消息是同一个审批单就能覆盖它。
- **批准不执行**：`APPROVED` 只置状态，真正发版仍需一次 `release:write` 调用。
- **过期不可批**：默认 TTL 24h，过期在决策/查询时惰性判定为 `EXPIRED`，不依赖定时任务。
- **应急通道**：`resilio.approval.allow-self-approval=true` 时允许自审，但**必须写原因**，
  且落 `self_approved=true`，审计里可筛。建议只在事故窗口临时开启，事后立即关回。

## 3. 灰度顺序（四步，不要跳）

| 步骤 | 环境 | enabled | enforce-release | 出口条件 |
|---|---|---|---|---|
| 1 | dev / 本地联调 | true | **false** | 提交→决策→查询全通；审计表有 `approval:submit` / `approval:decide` 记录 |
| 2 | staging | true | **true** | 连续 3–5 天：`APPROVAL_REQUIRED` 拒绝数逐日下降到 0；`PAYLOAD_CHANGED` 为 0 |
| 3 | 生产（单应用/单 workspace 灰度） | true | **true** | 该应用发布成功率与灰度前持平；PENDING 超 24h 的数量为 0 |
| 4 | 生产全量 | true | **true** | — |

**判断信号（每步都要看，不只看"没报错"）：**

- `APPROVAL_REQUIRED` 拒绝数：应等于"还没改造的发布调用数"，并随改造收敛到 0。若长期不为 0，说明有脚本被漏掉。
- `PAYLOAD_CHANGED`：**一旦出现就是脚本 bug**，见 §4 的哈希稳定性。
- PENDING 过期数：不为 0 说明审批人响应不过来，此时继续扩面只会积压。

## 4. 存量自动化脚本改造（最容易出问题的地方）

脚本必须从「一次调用」改成「三步」：

```
1) 构造命令对象 cmd = Create(scope, expectedRevision, policy, reason)
2) hash = sha256(RuleCodec.write(cmd))
   approvalId = POST /api/v1/approvals {action:"release:create", targetRef:<appId>, reason, payloadHash:hash}
3) 轮询 GET /api/v1/approvals/{approvalId} 直到 APPROVED
4) POST /api/v1/releases/create 携带【同一个】cmd
```

**关键约束：**

- **哈希必须来自同一个命令对象**。不要"提交审批时构造一次、发版时再造一次"——只要字段顺序、取值
  或序列化路径有一处不同，算出的 hash 就不同，结果就是 `PAYLOAD_CHANGED`。
- **`expectedRevision` 必须一次算定**。若在等待审批期间有人发布了新版本，`expectedRevision` 会过期，
  此时应重新计算 revision 并**重新提交审批**，不要复用旧审批单。
- **超时处理**：建议 30s 轮询间隔、最长 30 分钟；超时按失败处理并告警，**不要盲目重试 `create`**。
- **重复提交是安全的**：相同 `action + targetRef + payloadHash` 可以重复 submit（会产生多条 PENDING），
  批准其中任意一条即可放行。
- 把 `approvalId` 打进发布日志，事后对账时能直接串起「谁批的、批了什么、发的是不是同一份内容」。

## 5. 回滚方式

**首选：只把 `enforce-release` 改回 `false`**（配置变更 + 滚动重启）。

- **不需要回滚数据**：已存在的审批单会保留；重新开启后仍然有效（除非已过期）。
- **不要**删除 `resilio.approval` 里的记录——会破坏审计连续性，也无法解释"当时为什么放行"。
- **不要**关 `resilio.approval.enabled`：那会连带移除审批 Controller，让在途审批连查询都做不到。

**回滚窗口的残留**：该期间发布的版本没有审批记录。请在变更单里手工补记「时间、负责人、回滚原因」，
否则日后审计会发现一段"无审批却发版"的空窗。

## 6. 启动期守卫（已实现，防误配）

配置 `enforce-release=true` 但 `enabled=false` 时，闸门 bean 不会注册——发布照常放行，
而运维会以为审批已经生效。这是典型的静默失效，因此已加启动期校验：

- `enforce-release=true` 且 `enabled=false` → **启动失败**，错误信息指明该打开 `enabled`。
- 单元测试见 `ApprovalRolloutCheckTest`。

## 7. 上线后持续观察

| 指标 | 来源 | 期望 |
|---|---|---|
| 审批通过/拒绝比 | `security_audit` where `action='approval:decide'` | 拒绝率稳定，不陡增 |
| `self_approved=true` 占比 | `resilio.approval` | 接近 0；一旦持续非 0 说明应急开关忘记关 |
| `APPROVAL_REQUIRED` 次数 | `security_audit` where `reason='APPROVAL_REQUIRED'` | 趋近 0 |
| PENDING 超 TTL 数 | `resilio.approval` where `state='PENDING' and expires_at < now()` | 0 |

## 8. 开启前勾选

- [ ] V4 迁移已在目标环境执行
- [ ] `resilio.security.actions` 含 `approval:submit,approval:decide,approval:read,audit:read`
- [ ] 至少两名非同一 `sub` 的账号可用，且已演练一次完整「提交→决策」
- [ ] 所有发布脚本已按 §4 改造并在 staging 跑通
- [ ] 回滚命令已演练（`enforce-release=false` + 滚动重启）
- [ ] §7 的四个观察指标有采集入口（至少能跑一次审计导出）
