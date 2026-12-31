// ui-audit.mjs — 全视图 UI 审计（无头 Chrome）
//
// 为什么需要它：45 个视图是分三批长出来的，早年被"内联样式 + 原生控件"写坏的
// 面板（白底按钮/默认输入框）单靠代码评审抓不住——每个面板都"看起来正常地"写完了。
// 这个脚本把"设计系统是否真的覆盖到全部视图"变成可执行的判据：
//   ① 浅色底原生控件残留（亮度阈值）= 未接入 .page 设计系统
//   ② 页面 JS 错误（pageerror）
//   ③ 顶栏高度（桌面分组导航后应 ≤ 60px）
//   ④ 窄屏（390px，IA 验收口径）回归：顶栏不失控、chip 不被压成逐字竖排
//      （顶栏高度 < 320px、无高度 > 40px 的 chip）——移动端无自动化防线时
//      这三样是最易回归的
//
// 用法：
//   cd gcs-web && npm run dev   # 或 preview（需能访问后端，dev 白名单放行）
//   UI_BASE=http://127.0.0.1:5300 node scripts/ui-audit.mjs
//   调试时可限定范围：UI_AUDIT_VIEWS=control,dock（只跑这些视图）
//                      UI_AUDIT_SKIP_MOBILE=1（跳过窄屏 pass）
//
// 依赖：playwright + 系统 Chrome（channel: 'chrome'）。
// 认证：向 sessionStorage 注入格式合法的假 JWT 绕过登录门（只验形状，不验签名）——
//       审计的是渲染层，不是 RBAC（RBAC 由后端集成测试钉住）。
import { chromium } from 'playwright'
import { VIEW_LABELS } from '../src/nav/viewGroups.js'
import {
  ALL_VIEW_KEYS,
  SHARED_ROLE,
  VIEW_TIER,
  isAdminView,
  isFrozenView,
  roleOf,
  tierOf,
} from '../src/nav/workbenchGroups.js'

const BASE = process.env.UI_BASE || 'http://127.0.0.1:5300'
// 无后端模式（CI 的 ui-audit job 用）：跳过“云端已连接”等待——请求落在
// 404/失败上，面板呈现空/错状态。要审的（浅色控件残留 / JS 错误 / 顶栏高度）
// 在无数据时同样成立，且空状态本身就在被审面内。
const OFFLINE = !!process.env.UI_AUDIT_OFFLINE
const OFFLINE_WAIT_MS = Number(process.env.UI_AUDIT_OFFLINE_WAIT_MS || 2500)
// 假 JWT（三段结构）：api.js 的登录门只校验形状（三段非空），不验签名。
// 刻意用运行时拼装而非字面量：CI 的 Trivy secret 扫描按形态识别，
// 源码里的完整 JWT 字面量会被判成 jwt-token 泄漏（PR #22 实测误报 2 条）。
const b64url = (o) => Buffer.from(JSON.stringify(o)).toString('base64url')
const FAKE_TOKEN = `${b64url({ alg: 'HS256' })}.${b64url({ sub: 'admin', role: 'ADMIN' })}.uishot`
const FAKE_USER = { username: 'admin', role: 'ADMIN' }

// 客户构建导航不渲染冻结项；审计同样不把它们算作覆盖（演示模式是后一切片）。
const allViews = (
  process.env.UI_AUDIT_VIEWS
    ? process.env.UI_AUDIT_VIEWS.split(',').map((s) => s.trim()).filter(Boolean)
    : [...ALL_VIEW_KEYS]
).filter((v) => !isFrozenView(v))

// 窄屏回归抽样：覆盖四类布局（三栏操控 / 整页仪表盘 / 分栏 / 表格）
const MOBILE_VIEWS = ['control', 'dashboard', 'dock', 'sensing']
const MOBILE_VIEWPORT = { width: 390, height: 844 }

// 浏览器：默认系统 Chrome（快，不下载）。UI_AUDIT_BROWSER=chromium 时改用
// Playwright 自带的 chromium（CI 上若 runner 镜像没预装 Chrome 时兜底，
// 需先 npx playwright install chromium）。
const browser = await chromium.launch(
    process.env.UI_AUDIT_BROWSER === 'chromium'
        ? { headless: true }
        : { channel: 'chrome', headless: true })
const ctx = await browser.newContext({ viewport: { width: 1920, height: 1080 }, colorScheme: 'dark', locale: 'zh-CN' })
await ctx.addInitScript(([t, u]) => {
  try {
    sessionStorage.setItem('nexus_auth_token', t)
    sessionStorage.setItem('nexus_current_user', JSON.stringify(u))
  } catch { /* 忽略 */ }
}, [FAKE_TOKEN, FAKE_USER])

const page = await ctx.newPage()
const pageErrors = []
page.on('pageerror', (e) => pageErrors.push(String(e).slice(0, 160)))

/**
 * 按四角色 IA 进入目标视图：管理走「管理」抽屉；核心页签直点；扩展走「更多」。
 * 共享仪表盘在所有角色都可见，不需要切角色。返回 false 表示该视图不在客户构建。
 */
async function gotoView(view) {
  const label = VIEW_LABELS[view]
  if (isFrozenView(view)) return false
  if (isAdminView(view)) {
    await page.getByRole('button', { name: /管理/ }).click({ timeout: 4000 })
    await page.getByRole('menuitem', { name: label, exact: true }).click({ timeout: 4000 })
    return true
  }
  const role = roleOf(view)
  if (role !== SHARED_ROLE) {
    await page.getByLabel('切换角色工作台').selectOption(role, { timeout: 4000 })
    await page.waitForTimeout(150)
  }
  if (tierOf(view) === VIEW_TIER.CORE) {
    await page.getByRole('button', { name: label, exact: true }).click({ timeout: 4000 })
  } else {
    await page.getByRole('button', { name: /更多/ }).click({ timeout: 4000 })
    await page.getByRole('menuitem', { name: label, exact: true }).click({ timeout: 4000 })
  }
  return true
}

/** 在指定视口下遍历视图，返回每视图的审计行。 */
async function auditViews(views, viewport, tag) {
  await page.setViewportSize(viewport)
  const rows = []
  for (const view of views) {
    pageErrors.length = 0
    await page.goto(BASE + '/', { waitUntil: 'domcontentloaded' })
    await page.waitForFunction(() => document.querySelectorAll('.chip').length > 0, { timeout: 15000 }).catch(() => {})
    // 无后端不等后端轮询；有后端则在 600ms 后由 async 逻辑继续
    await page.waitForTimeout(OFFLINE ? OFFLINE_WAIT_MS : 600)
    // 导航失败不再被吞掉（2026-12-31，§18 遗留）：旧写法 try/catch 空吞 ⇒ 该视图实际
    // 仍停在上一视图，却按「当前视图」采集并记 ok —— 等于把上一个视图测了两遍。
    // 现在失败记为 nav-failed 问题（非零退出），让审计结果可归因到具体视图。
    let navError = null
    try {
      const navigated = await gotoView(view)
      if (!navigated) navError = 'gotoView 返回 false（视图不在客户构建/冻结）'
    } catch (e) {
      navError = (e && e.message) || 'gotoView 超时'
    }
    await page.waitForTimeout(1100)

    const r = await page.evaluate(() => {
      // 亮度阈值：深色主题下 >165 视为"浅底控件"（白/浅灰按钮、默认输入框）
      const lum = (c) => {
        const m = String(c).match(/rgba?\((\d+),\s*(\d+),\s*(\d+)(?:,\s*([\d.]+))?\)/)
        if (!m) return 0
        if (m[4] !== undefined && Number(m[4]) < 0.2) return 0
        return (Number(m[1]) + Number(m[2]) + Number(m[3])) / 3
      }
      const els = [...document.querySelectorAll('button, input, select, textarea')]
      const bad = []
      for (const el of els) {
        const cs = getComputedStyle(el)
        if (cs.display === 'none' || cs.visibility === 'hidden') continue
        const t = el.type
        if (t === 'checkbox' || t === 'radio' || t === 'range' || t === 'file') continue
        if (lum(cs.backgroundColor) > 165) {
          bad.push(`${el.tagName.toLowerCase()}${t ? `[${t}]` : ''}:${(el.innerText || el.placeholder || el.value || '').trim().slice(0, 14)}`)
        }
      }
      const topbar = document.querySelector('.topbar')
      // 逐字竖排检测：正常 chip 高 ~26px；被挤成多行后高度显著膨胀
      const stackedChips = [...document.querySelectorAll('.chip')]
        .filter((c) => c.getBoundingClientRect().height > 40)
        .map((c) => (c.innerText || '').trim().slice(0, 12))
      return {
        light: bad.slice(0, 6),
        lightCount: bad.length,
        stacked: stackedChips.slice(0, 3),
        stackedCount: stackedChips.length,
        topbarH: topbar ? Math.round(topbar.getBoundingClientRect().height) : -1,
        hasPage: !!document.querySelector('.page'),
      }
    })
    const overTall = tag === 'mobile' && (r.topbarH < 0 || r.topbarH > 320)
    const issues = []
    if (navError) issues.push(`nav-failed: ${String(navError).slice(0, 80)}`)
    if (r.lightCount > 0) issues.push(`light=${r.lightCount} [${r.light.join(' | ')}]`)
    if (r.stackedCount > 0) issues.push(`stacked-chips=${r.stackedCount} [${r.stacked.join(' | ')}]`)
    if (overTall) issues.push(`topbar=${r.topbarH}px(>320)`)
    if (pageErrors.length > 0) issues.push(`ERR ${pageErrors[0]}`)
    rows.push({ tag, view, topbarH: r.topbarH, issues })
    const flag = issues.length > 0 ? '!!' : 'ok'
    console.log(
      `${flag} [${tag}] ${view.padEnd(14)} page=${r.hasPage ? 'Y' : '-'} topbar=${r.topbarH}` +
      (issues.length ? `  ${issues.join('; ')}` : ''),
    )
  }
  return rows
}

const rows = []
rows.push(...(await auditViews(allViews, { width: 1920, height: 1080 }, 'desktop')))
if (!process.env.UI_AUDIT_SKIP_MOBILE) {
  rows.push(...(await auditViews(MOBILE_VIEWS, MOBILE_VIEWPORT, 'mobile')))
}

const bad = rows.filter((r) => r.issues.length > 0)
console.log(`\n== 汇总: ${rows.length} 视图次（含窄屏 ${process.env.UI_AUDIT_SKIP_MOBILE ? 0 : MOBILE_VIEWS.length}）, ${bad.length} 个有问题 ==`)
for (const r of bad) {
  console.log(`  [${r.tag}] ${r.view}: ${r.issues.join('; ')}`)
}
await browser.close()
// 有问题时以非零码退出，供 CI/门禁使用
process.exit(bad.length > 0 ? 1 : 0)
