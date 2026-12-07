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

const session = useSession()

const authorization = ref('Bearer ')
const tab = ref<'releases' | 'approvals' | 'quotas'>('releases')
const stateFilter = ref<string>('PENDING')

const releases = ref<ReleaseRow[]>([])
const approvals = ref<ApprovalRow[]>([])
const quotas = ref<QuotaRow[]>([])
const loading = ref(false)
const failure = ref<string | null>(null)

const tabs = [
  { key: 'releases', label: '发布', action: 'release:read' },
  { key: 'approvals', label: '审批', action: 'approval:read' },
  { key: 'quotas', label: '配额', action: 'quota:read' }
] as const

/** 没有对应 action 的页签不展示：后端也会拒，但没必要让用户点一次才知道。 */
const visibleTabs = computed(() => tabs.filter((item) => session.can(item.action) || item.key === tab.value))

const currentTab = computed(() => tabs.find((item) => item.key === tab.value)!)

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
    } else {
      const result = await session.call<{ items: QuotaRow[] }>('/console/api/shared-quotas?limit=50')
      quotas.value = result.items
    }
  } catch (problem) {
    failure.value = String(problem instanceof Error ? problem.message : problem)
  } finally {
    loading.value = false
  }
}

async function submitLogin() {
  await session.login(authorization.value.trim())
  if (session.info) await load()
}

function switchTab(next: 'releases' | 'approvals' | 'quotas') {
  tab.value = next
  void load()
}
</script>

<template>
  <div class="shell">
    <header>
      <strong>Resilio 治理控制台</strong>
      <span v-if="session.info" class="who">
        <code>{{ session.info.subject }}</code>
        <code>{{ session.info.roles.join(',') }}</code>
        <button @click="session.logout()">退出</button>
      </span>
    </header>

    <main v-if="!session.info" class="login">
      <h2>登录</h2>
      <p class="hint">
        使用控制面的管理员凭据换取会话。凭据只用于本次登录请求，返回的会话令牌存在 sessionStorage，
        关闭标签页即失效。
      </p>
      <input v-model="authorization" placeholder="Bearer &lt;admin token&gt;" spellcheck="false" />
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

      <section v-if="tab === 'releases'">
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
              <th>操作</th><th>目标</th><th>状态</th><th>申请人</th><th>审批人</th><th>自审</th><th>到期</th>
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
              <td><code>{{ row.expiresAt }}</code></td>
            </tr>
            <tr v-if="!approvals.length"><td colspan="7" class="empty">该状态下没有审批单</td></tr>
          </tbody>
        </table>
      </section>

      <section v-if="tab === 'quotas'">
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

      <p class="hint">
        当前页签：{{ currentTab.label }}。数字为只读投影，写操作仍走 /api/v1 并受审批闸门约束。
      </p>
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

.filters { margin-bottom: 10px; }

select {
  font: inherit;
  color: var(--text);
  background: var(--panel);
  border: 1px solid var(--line);
  border-radius: 6px;
  padding: 6px 10px;
}

.hint { color: var(--muted); font-size: 12px; line-height: 1.6; }

.empty { color: var(--muted); text-align: center; padding: 24px; }

.bad { color: var(--bad); }
.warn { color: var(--warn); }
.ok { color: var(--ok); }
</style>
