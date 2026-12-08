<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useSession } from './session'

interface ReleaseRow {
  id: string
  revision: number
  delivery: string
  checksum: string
  targetCount: number
  appliedCount: number
  partial: boolean
}

interface ApprovalRow {
  id: string
  action: string
  targetRef: string
  payloadHash: string
  state: string
  requester: string
  approver: string | null
  selfApproved: boolean
  expiresAt: string
}

interface QuotaRow {
  environment: string
  domain: string
  quotaId: string
  permits: number
  periodMicros: number
  burst: number
  tag: string
  epoch: number
  projectedEpoch: number
  pendingProjection: boolean
}

interface Draft {
  applicationId: string
  scope: Record<string, string>
  expectedRevision: number
  policy: Record<string, unknown>
}

const session = useSession()

const username = ref('')
const password = ref('')
const tab = ref<'releases' | 'approvals' | 'quotas' | 'users'>('releases')
const stateFilter = ref<string>('PENDING')

const releases = ref<ReleaseRow[]>([])
const approvals = ref<ApprovalRow[]>([])
const quotas = ref<QuotaRow[]>([])
const users = ref<{ username: string; roles: string[]; enabled: boolean }[]>([])
const newUser = ref({ username: '', password: '', roles: 'development-admin' })
// 内联表单状态：不弹 window.prompt。重置密码按行就地展开，改密在顶部面板。
const resetTarget = ref('')
const resetValue = ref('')
const ownPassword = ref({ open: false, current: '', next: '' })

// 配额编辑：发布只改 PG 并递增 epoch，投影才到 Redis，所以是两个按钮。
const quotaForm = ref({ environment: 'local', domain: 'integration', quotaId: 'demo.quota',
  permits: 10, periodMicros: 1000000, burst: 10, tag: 'gcra-v1' })
const quotaBusy = ref(false)
const loading = ref(false)
const failure = ref<string | null>(null)
const notice = ref<string | null>(null)

const draft = ref<Draft | null>(null)
const draftText = ref('')
const releaseReason = ref('')
const commandHash = ref<string | null>(null)
const idempotencyKey = ref<string | null>(null)
const composerOpen = ref(false)

const tabs = [
  { key: 'releases', label: '发布', action: 'release:read' },
  { key: 'approvals', label: '审批', action: 'approval:read' },
  { key: 'quotas', label: '配额', action: 'quota:read' },
  { key: 'users', label: '用户', action: 'user:read' }
] as const

/** 没有对应 action 的页签不展示：后端也会拒，但没必要让用户点一次才知道。 */
const visibleTabs = computed(() => tabs.filter((item) => session.can(item.action) || item.key === tab.value))

onMounted(() => {
  void session.restore().then(() => {
    if (session.info) void load()
  })
})

async function load() {
  loading.value = true
  failure.value = null
  try {
    if (tab.value === 'releases') {
      const result = await session.call<{ items: ReleaseRow[] }>('/console/api/releases?limit=50')
      releases.value = result.items
    } else if (tab.value === 'approvals') {
      const query = stateFilter.value ? `&state=${stateFilter.value}` : ''
      const result = await session.call<{ items: ApprovalRow[] }>(`/console/api/approvals?limit=50${query}`)
      approvals.value = result.items
    } else if (tab.value === 'quotas') {
      const result = await session.call<{ items: QuotaRow[] }>('/console/api/shared-quotas?limit=50')
      quotas.value = result.items
    } else {
      const result = await session.call<{ items: { username: string; roles: string[]; enabled: boolean }[] }>(
        '/console/api/users')
      users.value = result.items
    }
  } catch (problem) {
    failure.value = String(problem instanceof Error ? problem.message : problem)
  } finally {
    loading.value = false
  }
}

async function submitLogin() {
  await session.login(username.value.trim(), password.value)
  if (session.info) await load()
}

function switchTab(next: 'releases' | 'approvals' | 'quotas' | 'users') {
  tab.value = next
  notice.value = null
  void load()
}

async function openComposer() {
  failure.value = null
  notice.value = null
  try {
    const loaded = await session.call<Draft>('/console/api/releases/draft')
    draft.value = loaded
    draftText.value = JSON.stringify(loaded.policy, null, 2)
    commandHash.value = null
    idempotencyKey.value = null
    composerOpen.value = true
  } catch (problem) {
    failure.value = String(problem instanceof Error ? problem.message : problem)
  }
}

function buildCommand() {
  if (!draft.value) throw new Error('草稿未加载')
  // 解析失败要当场说清楚，否则会把「JSON 写错」误报成发布失败。
  return {
    scope: draft.value.scope,
    expectedRevision: draft.value.expectedRevision,
    policy: JSON.parse(draftText.value),
    reason: releaseReason.value
  }
}

async function computeHash() {
  failure.value = null
  notice.value = null
  try {
    const body = buildCommand()
    const result = await session.call<{ commandHash: string }>('/console/api/releases/command-hash', {
      method: 'POST',
      body: JSON.stringify(body)
    })
    commandHash.value = result.commandHash
    idempotencyKey.value = crypto.randomUUID()
    notice.value = '哈希已计算。提交审批时用它，批准后才能发版。'
  } catch (problem) {
    failure.value = String(problem instanceof Error ? problem.message : problem)
  }
}

async function submitApproval() {
  failure.value = null
  notice.value = null
  if (!commandHash.value || !draft.value) {
    failure.value = '先计算哈希'
    return
  }
  try {
    await session.call('/console/api/approvals', {
      method: 'POST',
      body: JSON.stringify({
        action: 'release:create',
        // targetRef 必须是 application id：闸门按它匹配，写别的名字会让审批永远匹配不上。
        targetRef: draft.value.applicationId,
        reason: releaseReason.value || '控制台提交',
        payloadHash: commandHash.value
      })
    })
    notice.value = '审批已提交，等待第二人批准。'
  } catch (problem) {
    failure.value = String(problem instanceof Error ? problem.message : problem)
  }
}

async function publish() {
  failure.value = null
  notice.value = null
  try {
    const body = buildCommand()
    await session.call('/console/api/releases', {
      method: 'POST',
      headers: { 'Idempotency-Key': idempotencyKey.value ?? crypto.randomUUID() },
      body: JSON.stringify(body)
    })
    notice.value = '发布已接受，稍后刷新查看投递与确认状态。'
    composerOpen.value = false
    await load()
  } catch (problem) {
    failure.value = String(problem instanceof Error ? problem.message : problem)
  }
}

async function saveQuota() {
  failure.value = null
  notice.value = null
  quotaBusy.value = true
  try {
    await session.call('/console/api/shared-quotas', {
      method: 'POST',
      body: JSON.stringify(quotaForm.value)
    })
    notice.value = '已保存到 PG（epoch 已递增）。要真正影响判定，还需点「立即投影」。'
    await load()
  } catch (problem) {
    failure.value = String(problem instanceof Error ? problem.message : problem)
  } finally {
    quotaBusy.value = false
  }
}

async function projectQuotas() {
  failure.value = null
  notice.value = null
  quotaBusy.value = true
  try {
    const result = await session.call<{ projected?: number; stale?: number }>(
      '/console/api/shared-quotas/project?limit=50', { method: 'POST' })
    notice.value = `投影完成：projected=${result.projected ?? 0} stale=${result.stale ?? 0}`
    await load()
  } catch (problem) {
    failure.value = String(problem instanceof Error ? problem.message : problem)
  } finally {
    quotaBusy.value = false
  }
}

async function decide(row: ApprovalRow, approve: boolean) {
  failure.value = null
  notice.value = null
  try {
    await session.call(`/console/api/approvals/${row.id}/decide`, {
      method: 'POST',
      body: JSON.stringify({
        approve,
        note: approve ? '控制台批准' : '控制台驳回',
        // 批准必须带内容哈希：审的是内容，不是意图。
        payloadHash: row.payloadHash
      })
    })
    notice.value = approve ? '已批准' : '已驳回'
    await load()
  } catch (problem) {
    failure.value = String(problem instanceof Error ? problem.message : problem)
  }
}

async function createUser() {
  failure.value = null
  notice.value = null
  try {
    await session.call('/console/api/users', {
      method: 'POST', body: JSON.stringify(newUser.value)
    })
    notice.value = `已创建用户 ${newUser.value.username}`
    newUser.value = { username: '', password: '', roles: 'development-admin' }
    await load()
  } catch (problem) {
    failure.value = String(problem instanceof Error ? problem.message : problem)
  }
}

async function toggleUser(user: { username: string; roles: string[]; enabled: boolean }) {
  failure.value = null
  notice.value = null
  try {
    await session.call(`/console/api/users/${user.username}`, {
      method: 'PUT',
      body: JSON.stringify({ roles: user.roles.join(','), enabled: !user.enabled })
    })
    await load()
  } catch (problem) {
    failure.value = String(problem instanceof Error ? problem.message : problem)
  }
}

async function resetPassword(user: { username: string }) {
  resetTarget.value = user.username
  resetValue.value = ''
}

async function submitReset(username: string) {
  failure.value = null
  try {
    await session.call(`/console/api/users/${username}/password`, {
      method: 'POST', body: JSON.stringify({ password: resetValue.value })
    })
    notice.value = `已重置 ${username} 的密码`
    resetTarget.value = ''
    resetValue.value = ''
  } catch (problem) {
    failure.value = String(problem instanceof Error ? problem.message : problem)
  }
}

async function submitOwnPassword() {
  failure.value = null
  notice.value = null
  try {
    await session.call('/console/api/session/password', {
      method: 'POST',
      body: JSON.stringify({ oldPassword: ownPassword.value.current, newPassword: ownPassword.value.next })
    })
    notice.value = '密码已修改'
    ownPassword.value = { open: false, current: '', next: '' }
  } catch (problem) {
    failure.value = String(problem instanceof Error ? problem.message : problem)
  }
}
</script>

<template>
  <div class="shell">
    <header>
      <strong>Resilio 治理控制台</strong>
      <span v-if="session.info" class="who">
        <code>{{ session.info.subject }}</code>
        <code>{{ session.info.roles.join(',') }}</code>
        <button @click="ownPassword.open = !ownPassword.open">改密</button>
        <button @click="session.logout()">退出</button>
      </span>
    </header>

    <div v-if="session.info && ownPassword.open" class="composer">
      <p class="hint">至少 10 位，且不能与旧密码相同。</p>
      <div class="grid">
        <input v-model="ownPassword.current" type="password" placeholder="当前密码" autocomplete="current-password" />
        <input v-model="ownPassword.next" type="password" placeholder="新密码" autocomplete="new-password" />
      </div>
      <div class="bar">
        <button @click="submitOwnPassword">保存新密码</button>
        <button class="ghost" @click="ownPassword.open = false">取消</button>
      </div>
    </div>

    <main v-if="!session.info" class="login">
      <h2>登录</h2>
      <p class="hint">
        使用管理台账号登录。密码只在本次请求中提交，后端以 PBKDF2 校验，返回的会话令牌存在
        sessionStorage，关闭标签页即失效。
      </p>
      <input v-model="username" placeholder="用户名" autocomplete="username" spellcheck="false" />
      <input v-model="password" type="password" placeholder="密码" autocomplete="current-password"
             @keyup.enter="submitLogin" />
      <button :disabled="session.busy" @click="submitLogin">登录</button>
      <p v-if="session.error" class="bad">{{ session.error }}</p>
    </main>

    <main v-else>
      <nav class="tabs">
        <button
          v-for="item in visibleTabs"
          :key="item.key"
          :class="{ active: item.key === tab }"
          @click="switchTab(item.key)"
        >
          {{ item.label }}
        </button>
        <button class="ghost" :disabled="loading" @click="load">刷新</button>
      </nav>

      <p v-if="failure" class="bad">{{ failure }}</p>
      <p v-if="notice" class="ok">{{ notice }}</p>

      <section v-if="tab === 'releases'">
        <div class="bar">
          <button v-if="session.can('release:write')" @click="openComposer">新建发布</button>
        </div>

        <div v-if="composerOpen && draft" class="composer">
          <p class="hint">
            基于第 {{ draft.expectedRevision }} 版预填。改完后先算哈希，再提交审批；批准后同内容才能发版。
          </p>
          <textarea v-model="draftText" spellcheck="false" rows="14"></textarea>
          <input v-model="releaseReason" placeholder="变更原因" />
          <div class="bar">
            <button @click="computeHash">计算哈希</button>
            <button :disabled="!commandHash" @click="submitApproval">提交审批</button>
            <button :disabled="!commandHash" @click="publish">发布</button>
            <button class="ghost" @click="composerOpen = false">收起</button>
          </div>
          <p v-if="commandHash" class="hint">命令哈希 <code>{{ commandHash }}</code></p>
        </div>

        <table>
          <thead>
            <tr>
              <th>版本</th><th>投递</th><th>目标</th><th>已确认</th><th>状态</th><th>校验和</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="row in releases" :key="row.id">
              <td>{{ row.revision }}</td>
              <td>{{ row.delivery }}</td>
              <td>{{ row.targetCount }}</td>
              <td>{{ row.appliedCount }}</td>
              <td :class="row.partial ? 'warn' : 'ok'">{{ row.partial ? 'PARTIAL' : 'COMPLETE' }}</td>
              <td><code>{{ row.checksum.slice(0, 12) }}</code></td>
            </tr>
            <tr v-if="!releases.length"><td colspan="6" class="empty">暂无发布</td></tr>
          </tbody>
        </table>
      </section>

      <section v-if="tab === 'approvals'">
        <div class="filters">
          <select v-model="stateFilter" @change="load()">
            <option value="">全部</option>
            <option value="PENDING">待审批</option>
            <option value="APPROVED">已批准</option>
            <option value="REJECTED">已驳回</option>
            <option value="EXPIRED">已过期</option>
          </select>
        </div>
        <table>
          <thead>
            <tr>
              <th>操作</th><th>目标</th><th>状态</th><th>申请人</th><th>审批人</th><th>自审</th><th>内容哈希</th><th>操作</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="row in approvals" :key="row.id">
              <td>{{ row.action }}</td>
              <td><code>{{ row.targetRef }}</code></td>
              <td>{{ row.state }}</td>
              <td>{{ row.requester }}</td>
              <td>{{ row.approver ?? '—' }}</td>
              <td :class="row.selfApproved ? 'warn' : ''">{{ row.selfApproved ? '是' : '否' }}</td>
              <td><code>{{ row.payloadHash.slice(0, 12) }}</code></td>
              <td>
                <template v-if="row.state === 'PENDING' && session.can('approval:decide')">
                  <button @click="decide(row, true)">批准</button>
                  <button class="danger" @click="decide(row, false)">驳回</button>
                </template>
                <span v-else class="hint">—</span>
              </td>
            </tr>
            <tr v-if="!approvals.length"><td colspan="8" class="empty">该状态下没有审批单</td></tr>
          </tbody>
        </table>
      </section>

      <section v-if="tab === 'quotas'">
        <div v-if="session.can('quota:write')" class="composer">
          <p class="hint">保存只写 PG 并递增 epoch；点「立即投影」才写入 Redis 并影响判定。</p>
          <div class="grid">
            <input v-model="quotaForm.environment" placeholder="environment" />
            <input v-model="quotaForm.domain" placeholder="domain" />
            <input v-model="quotaForm.quotaId" placeholder="quotaId" />
            <input v-model.number="quotaForm.permits" type="number" placeholder="permits" />
            <input v-model.number="quotaForm.periodMicros" type="number" placeholder="periodMicros" />
            <input v-model.number="quotaForm.burst" type="number" placeholder="burst" />
            <input v-model="quotaForm.tag" placeholder="tag" />
          </div>
          <div class="bar">
            <button :disabled="quotaBusy" @click="saveQuota">保存配额</button>
            <button :disabled="quotaBusy" @click="projectQuotas">立即投影</button>
          </div>
        </div>
        <table>
          <thead>
            <tr>
              <th>环境</th><th>域</th><th>配额</th><th>许可</th><th>周期(µs)</th><th>突发</th>
              <th>版本</th><th>已投影</th><th>投影状态</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="row in quotas" :key="`${row.environment}/${row.domain}/${row.quotaId}`">
              <td>{{ row.environment }}</td>
              <td>{{ row.domain }}</td>
              <td><code>{{ row.quotaId }}</code></td>
              <td>{{ row.permits }}</td>
              <td>{{ row.periodMicros }}</td>
              <td>{{ row.burst }}</td>
              <td>{{ row.epoch }}</td>
              <td>{{ row.projectedEpoch }}</td>
              <td :class="row.pendingProjection ? 'warn' : 'ok'">
                {{ row.pendingProjection ? '待投影' : '已同步' }}
              </td>
            </tr>
            <tr v-if="!quotas.length"><td colspan="9" class="empty">暂无共享配额配置</td></tr>
          </tbody>
        </table>
      </section>

      <section v-if="tab === 'users'">
        <div v-if="session.can('user:write')" class="composer">
          <p class="hint">密码至少 10 位；不提供删除——账号关联审计记录，停用即可。</p>
          <div class="grid">
            <input v-model="newUser.username" placeholder="username" />
            <input v-model="newUser.password" type="password" placeholder="初始密码" />
            <input v-model="newUser.roles" placeholder="roles（逗号分隔）" />
          </div>
          <div class="bar">
            <button @click="createUser">新增用户</button>
          </div>
        </div>
        <table>
          <thead>
            <tr><th>用户名</th><th>角色</th><th>状态</th><th>操作</th></tr>
          </thead>
          <tbody>
            <tr v-for="u in users" :key="u.username">
              <td><code>{{ u.username }}</code></td>
              <td>{{ u.roles.join(',') }}</td>
              <td :class="u.enabled ? 'ok' : 'warn'">{{ u.enabled ? '启用' : '停用' }}</td>
              <td>
                <template v-if="session.can('user:write')">
                  <template v-if="resetTarget === u.username">
                    <input v-model="resetValue" type="password" placeholder="新密码（≥10 位）"
                           autocomplete="new-password" />
                    <button @click="submitReset(u.username)">保存</button>
                    <button class="ghost" @click="resetTarget = ''">取消</button>
                  </template>
                  <template v-else>
                    <button @click="toggleUser(u)">{{ u.enabled ? '停用' : '启用' }}</button>
                    <button class="danger" @click="resetPassword(u)">重置密码</button>
                  </template>
                </template>
                <span v-else class="hint">—</span>
              </td>
            </tr>
            <tr v-if="!users.length"><td colspan="4" class="empty">暂无用户</td></tr>
          </tbody>
        </table>
      </section>
    </main>
  </div>
</template>

<style scoped>
.shell { max-width: 1180px; margin: 0 auto; padding: 20px; }

header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding-bottom: 14px;
  border-bottom: 1px solid var(--line);
}

.who { display: flex; align-items: center; gap: 10px; }

.login { max-width: 440px; margin: 60px auto; display: grid; gap: 12px; }

.tabs { display: flex; gap: 8px; margin: 16px 0; }

.tabs button.active { border-color: var(--accent); color: var(--accent); }

.ghost { margin-left: auto; }

.bar { display: flex; gap: 8px; margin: 10px 0; }

.filters { margin-bottom: 10px; }

.composer { display: grid; gap: 8px; margin-bottom: 18px; }

.grid { display: grid; grid-template-columns: repeat(4, 1fr); gap: 8px; }

textarea {
  font-family: "Cascadia Mono", Consolas, monospace;
  font-size: 12px;
  color: var(--text);
  background: var(--bg);
  border: 1px solid var(--line);
  border-radius: 6px;
  padding: 10px;
  width: 100%;
  resize: vertical;
}

textarea:focus { outline: none; border-color: var(--accent); }

select {
  font: inherit;
  color: var(--text);
  background: var(--panel);
  border: 1px solid var(--line);
  border-radius: 6px;
  padding: 6px 10px;
}

.danger { color: var(--bad); }

.hint { color: var(--muted); font-size: 12px; line-height: 1.6; }

.empty { color: var(--muted); text-align: center; padding: 24px; }

.bad { color: var(--bad); }
.warn { color: var(--warn); }
.ok { color: var(--ok); }
</style>
