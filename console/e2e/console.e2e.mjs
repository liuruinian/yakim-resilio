/**
 * 管理台最小 e2e：登录 → 发布列表 → 配额保存/投影 → 退出。
 *
 * 用系统 Edge（playwright-core + channel msedge），不下载浏览器。
 * 令牌通过第一个命令行参数（文件路径）传入，不进仓库、不进日志。
 *
 * 用法：node e2e/console.e2e.mjs <token-file>
 *   token 文件内容形如 "Bearer xxxx"（整行）。
 */
import { chromium } from 'playwright-core'
import { readFileSync } from 'node:fs'

const BASE = process.env.CONSOLE_BASE || 'http://127.0.0.1:18080/console/'
const tokenFile = process.argv[2]
if (!tokenFile) {
  console.error('用法: node e2e/console.e2e.mjs <token-file>')
  process.exit(2)
}
const TOKEN = readFileSync(tokenFile, 'utf8').trim()

const results = []
const pageErrors = []

async function step(name, fn) {
  try {
    await fn()
    results.push({ name, status: 'passed' })
    console.log('通过: ' + name)
  } catch (error) {
    results.push({ name, status: 'failed', detail: String(error) })
    console.error('失败: ' + name + ' — ' + error)
  }
}

const browser = await chromium.launch({ channel: 'msedge', headless: true })
try {
  const page = await browser.newPage()
  page.on('pageerror', (error) => pageErrors.push(String(error)))

  await page.goto(BASE, { waitUntil: 'networkidle' })

  await step('登录页渲染', async () => {
    await page.locator('input[placeholder*="Bearer"]').waitFor({ timeout: 10000 })
  })

  await step('登录成功并显示身份', async () => {
    await page.locator('input[placeholder*="Bearer"]').fill(TOKEN)
    await page.getByRole('button', { name: '登录' }).click()
    await page.locator('text=static-admin-token').waitFor({ timeout: 10000 })
  })

  await step('发布列表有数据', async () => {
    await page.locator('section table tbody tr').first().waitFor({ timeout: 10000 })
    const rows = await page.locator('section table tbody tr').count()
    if (rows < 1) throw new Error('发布列表为空')
  })

  await step('配额：保存后待投影', async () => {
    await page.getByRole('button', { name: '配额' }).click()
    await page.locator('input[placeholder="quotaId"]').waitFor({ timeout: 10000 })
    const permits = page.locator('input[placeholder="permits"]')
    await permits.fill('9')
    await page.getByRole('button', { name: '保存配额' }).click()
    await page.locator('text=已保存到 PG').waitFor({ timeout: 10000 })
    await page.locator('td:has-text("待投影")').first().waitFor({ timeout: 10000 })
  })

  await step('配额：投影后已同步且版本一致', async () => {
    await page.getByRole('button', { name: '立即投影' }).click()
    await page.locator('text=已同步').first().waitFor({ timeout: 10000 })
    const row = page.locator('tr', { hasText: 'demo.quota' }).first()
    const cells = await row.locator('td').allInnerTexts()
    // 列序：环境 域 配额 许可 周期 突发 版本 已投影 投影状态
    if (cells[6] !== cells[7]) throw new Error(`版本 ${cells[6]} != 已投影 ${cells[7]}`)
  })

  await step('退出回到登录页', async () => {
    await page.getByRole('button', { name: '退出' }).click()
    await page.locator('input[placeholder*="Bearer"]').waitFor({ timeout: 10000 })
  })

  await step('浏览器无未捕获异常', async () => {
    if (pageErrors.length) throw new Error(pageErrors.join('; '))
  })
} finally {
  await browser.close()
}

const failed = results.filter((item) => item.status === 'failed')
console.log(JSON.stringify({ total: results.length, failed: failed.length, results }, null, 2))
process.exit(failed.length ? 1 : 0)
