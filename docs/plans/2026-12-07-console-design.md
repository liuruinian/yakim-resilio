# 管理台设计（首批 3 页）

日期：2026-12-07　状态：设计已确认，待实施

## 1. 范围

首批只做 3 页，全部基于**已存在的后端能力**：

| 页面 | 内容 | 依赖的现有服务 |
|---|---|---|
| 发布 | 列表 + 详情（revision / delivery / targets / ACK / PARTIAL 高亮 / 回滚入口） | `PublicationService.create/rollback/get` |
| 审批 | 待办队列 + 决策（必须带 `payloadHash` 与 `note`）+ 历史 | `ApprovalService.submit/approve/reject/find` |
| 共享配额 | 列表（epoch / projectedEpoch）+ 发布表单 + 投影按钮 | `SharedQuotaService.publish/project/find` |

不在首批：工作台指标、告警、Diff、灰度。它们需要后端目前没有的指标采集与灰度模型，工作量翻倍。

## 2. 交付形态

- 根目录 `console/`：Vue 3 + Vite + TypeScript + Pinia + Reka UI + ECharts（方案 §50–52 已定，不换 React）。
- 构建产物 `console/dist` → `yakim-resilio-control-plane/src/main/resources/static/console/`，**随控制面镜像交付**（方案 §30/§554）。
- 新增 Maven profile `console`：`frontend-maven-plugin` 执行 `npm ci && npm run build`；**默认关闭**，避免每次后端构建都拉 node。
- 路由：页面挂在 `/console/**`，SPA fallback 只对非 `/console/api/**` 的路径回落到 `index.html`。

## 3. 认证与授权（Sa-Token）

### 3.1 为什么用独立前缀

`/api/v1/**` 是**机器凭据**（静态 admin token / OIDC 访问令牌），供 SDK 与自动化脚本使用；
`/console/api/**` 是**人机会话**（Sa-Token），只供管理台页面使用。

两者**不共用路径**：同一条路径上同时接受两种凭据，会让"这次调用到底以谁的身份通过"变得不可审计。

### 3.2 登录流程

```
POST /console/api/session/login   { bearer: "<静态 token 或 OIDC 令牌>" }
  → 复用 AdminAuthorizer 校验（action = session:login）
  → StpUtil.login(subject)
  → 返回 { tokenName, tokenValue, subject, roles, actions }

GET  /console/api/session/me      → 当前主体与可执行操作
POST /console/api/session/logout
```

- 管理台后续请求带 `satoken` 头（**鉴权不走 cookie**，因此不受 CSRF 影响）。
- cookie 仅用 `SameSite=Lax` 记录会话名，用于刷新页面后恢复；不参与鉴权判定。
- 前端按 `actions` 隐显按钮，但**后端每个端点仍用 `@SaCheckPermission` 再校验**——隐显只是体验，不是权限。

### 3.3 权限来源

`StpInterface.getPermissionList(loginId)` 由 `RbacPolicy` 反查：
新增 `RbacPolicy.actionsFor(Set<String> roles)`，保证「页面能点的」和「后端允许的」共用同一份授权表。
未声明的 action 一律拒绝（沿用既有 fail-closed 语义）。

## 4. 后端新增

### 4.1 会话

`ConsoleSessionController` + `SaTokenConfiguration`（只对 `/console/api/**` 注册拦截器）。
`StpInterface` 实现委托给 `RbacPolicy`。

### 4.2 3 个列表 API（现在只有按 id 查）

| 端点 | 权限 |
|---|---|
| `GET /console/api/releases?limit=` | `release:read` |
| `GET /console/api/approvals?state=PENDING&limit=` | `approval:read` |
| `GET /console/api/shared-quotas?limit=` | `quota:read` |

写操作（发布、回滚、审批决策、配额发布/投影）直接复用现有 `/api/v1` 的服务方法，
console 侧只重做「鉴权入口 + 参数映射」，业务逻辑不复制。

## 5. 错误处理

- 401（未登录/会话过期）→ 前端跳登录页。
- 403 → 展示稳定原因码（`ROLE_REQUIRED` / `APPROVAL_REQUIRED` / `SELF_APPROVAL_FORBIDDEN` 等），
  **不展示后端异常正文**，避免泄露内部细节。
- 前端统一拦截 `CommandRejected` 的 `kind + message`，不按 HTTP 状态猜语义。

## 6. 测试策略（有取舍）

- 后端：3 个列表 API 单测 + 查询 SQL 并入 `quota-gate` 真库验收。
- 前端：门禁只有 `vue-tsc --noEmit` + `vite build`。
- **不引入 Playwright e2e**：页面交互没有自动化测试。这条写进未尽事项，不假装覆盖。

## 7. 明确不做（首批）

- session 存内存，**多副本必须换 sa-token-redis**，否则负载均衡下会随机掉登录。
- 真实 IdP 授权码登录（本机无 issuer），当前用静态 token 换会话。
- UI e2e、工作台/告警/Diff/灰度。

## 8. 实施顺序

1. `sa-token-spring-boot3-starter` 依赖 + `SaTokenConfiguration`（只拦 `/console/api/**`）+ `StpInterface`。
2. `ConsoleSessionController`（login/me/logout）+ 单测。
3. 3 个列表 API + 查询 + 单测；真库查询并入 `quota-gate`。
4. `console/` 前端脚手架（Vite + TS + Pinia + 路由 + 登录页）。
5. 3 个页面；`vite build` 产物拷入 control-plane 静态目录；Maven `console` profile。
6. 本机跑通：**登录 → 发布列表 → 提交审批 → 决策 → 发版被闸门验证**。
