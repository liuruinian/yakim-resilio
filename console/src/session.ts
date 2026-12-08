import { defineStore } from 'pinia'
import { ref } from 'vue'

/**
 * 会话状态。
 * 令牌存在内存 + sessionStorage：关闭标签页即失效，避免在共享机器上留下长期凭据。
 * 401 一律清空会话，让界面回到登录态，而不是留着一个"看起来已登录"的空壳。
 */
export interface SessionInfo {
  subject: string
  roles: string[]
  actions: string[]
}

const TOKEN_KEY = 'resilio.console.token'

export const useSession = defineStore('session', () => {
  const token = ref<string | null>(sessionStorage.getItem(TOKEN_KEY))
  const info = ref<SessionInfo | null>(null)
  const error = ref<string | null>(null)
  const busy = ref(false)

  function remember(value: string | null) {
    token.value = value
    if (value) {
      sessionStorage.setItem(TOKEN_KEY, value)
    } else {
      sessionStorage.removeItem(TOKEN_KEY)
    }
  }

  async function call<T>(path: string, init: RequestInit = {}): Promise<T> {
    const headers = new Headers(init.headers)
    headers.set('Content-Type', 'application/json')
    if (token.value) headers.set('satoken', token.value)
    const response = await fetch(path, { ...init, headers })
    if (response.status === 401) {
      remember(null)
      info.value = null
      throw new Error('NOT_LOGGED_IN')
    }
    const text = await response.text()
    if (!response.ok) {
      // 后端返回的是稳定原因码，直接展示比吞掉更有用。
      throw new Error(text || String(response.status))
    }
    return text ? (JSON.parse(text) as T) : ({} as T)
  }

  async function login(username: string, password: string) {
    busy.value = true
    error.value = null
    try {
      const result = await call<{ tokenValue: string; subject: string; roles: string[]; actions: string[] }>(
        '/console/api/session/login',
        { method: 'POST', body: JSON.stringify({ username, password }) }
      )
      remember(result.tokenValue)
      info.value = { subject: result.subject, roles: result.roles, actions: result.actions }
    } catch (failure) {
      error.value = String(failure instanceof Error ? failure.message : failure)
    } finally {
      busy.value = false
    }
  }

  /** 刷新页面后用已有令牌恢复身份；令牌失效时回到登录态。 */
  async function restore() {
    if (!token.value) return
    try {
      info.value = await call<SessionInfo>('/console/api/session/me')
    } catch {
      info.value = null
    }
  }

  async function logout() {
    try {
      await call('/console/api/session/logout', { method: 'POST' })
    } catch {
      // 退出失败也必须清本地状态，否则界面会停在"已登录"。
    }
    remember(null)
    info.value = null
  }

  function can(action: string) {
    return info.value?.actions.includes(action) ?? false
  }

  return { token, info, error, busy, login, restore, logout, can, call }
})
