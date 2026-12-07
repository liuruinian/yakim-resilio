# 管理台接口契约：两个会让审批「看起来生效、实际没生效」的坑

这两条都是真机验证时踩出来的，症状一致：所有东西看起来都对，但发布就是被拒，或者根本不被拦。

## 1. `targetRef` 必须是 application id

发布闸门按 `(action, targetRef, payloadHash)` 三元组匹配审批单。其中 `targetRef`
在发布链路里传的是 **application id**（当前为 `00000000-0000-0000-0000-000000000001`），
不是人类可读的名字。

如果把 `targetRef` 写成 `demo-local/<hash前12位>` 之类的名字：

- 审批能提交成功（202），列表里能看到，也能被第二个主体批准（200）
- 但发布永远返回 `403 APPROVAL_REQUIRED`
- 错误信息**不会**提示是 `targetRef` 不匹配

管理台提交审批时，`targetRef` 必须与发布端使用的 application id 完全一致。

## 2. `Idempotency-Key` 是发布命令的必填头

`POST /api/v1/releases/create` 需要 `Idempotency-Key` 请求头。缺了它，
`PublicationService.validate` 会以 `422 INVALID_COMMAND` 拒绝。

注意这个错误发生在**审批闸门之前**，很容易被误判成「审批机制有问题」。
排查发布失败时，先确认这个头存在，再怀疑审批。

## 3. `enabled` 不等于 `enforce-release`

`resilio.approval.enabled=true` 只让审批接口可用（能提交、能批准）。
发布是否真的被拦，取决于 `resilio.approval.enforce-release`。

两者组合的含义：

| enabled | enforce-release | 行为 |
|---|---|---|
| false | false | 没有审批功能 |
| true | false | **审批可提交可批准，但发布不拦**（已实测：直接发版返回 202） |
| false | true | 启动失败（`ApprovalRolloutCheck` 抛异常） |
| true | true | 审批强制前置 |

「true / false」这一行是最危险的：配置里写着审批已启用，实际谁都能发版。
因此启动时会打出 WARN 日志；灰度阶段请正视这条日志，而不是当成噪音。

## 4. 命令哈希必须由服务端计算

页面提交审批前，调用 `POST /console/api/releases/command-hash` 拿哈希，
不要在前端自行序列化后算 SHA-256：该哈希由 `RuleCodec.write` 的固定序列化域决定，
前端另写一份实现必然漂移，结果就是「批准 A、发布 B」被静默放行。
