import { test, expect } from '@playwright/test'

// Panel render E2E: real browser + real cloud-backend + real drone-sim.
// gcs.spec.js only smoke-tests "no blank screen". This one asserts data actually
// renders. No route/mock: a field-name mismatch would silently render "--"/empty.

const API = '/api/v1'

async function gotoCoreView(page, role, label) {
  await page.goto('/')
  await page.getByLabel('切换角色工作台').selectOption(role)
  await page.getByRole('button', { name: label, exact: true }).click()
}

test.beforeEach(async ({ page }, testInfo) => {
  // dev profile: backend permitAll, but frontend `authed` only checks
  // sessionStorage for a 3-segment token. Seed it before app scripts run.
  // 冻结深链的客户视角用例显式标「非 ADMIN」，其余默认 ADMIN（演示白名单入口）。
  const role = testInfo.title.includes('非 ADMIN') ? 'OPERATOR' : 'ADMIN'
  await page.addInitScript((r) => {
    window.sessionStorage.setItem('nexus_auth_token', 'e2e.a.b')
    window.sessionStorage.setItem('nexus_current_user', JSON.stringify(
      { username: 'e2e', role: r, tenantId: 1 }))
  }, role)
})

test.describe('panel render: real data must actually show', () => {
  test('fleet list: drone-sim online device appears', async ({ page, request }) => {
    // 数据一致性：UI 显示的呼号必须与 GET /api/v1/drones 经后端序列化的真实值一致；
    // 后端 callsign 缺失/改名会立刻变红（以前 DroneList 有回退，破坏 callsign 不可见）。
    const drones = await request.get(`${API}/drones`).then((r) => r.json())
    const callsign = drones.find((d) => d.sysid === 9)?.callsign
    expect(callsign, 'GET /api/v1/drones 应返回 sysid=9 的 callsign').toBe('Drone-9')

    // 机队列表（DroneList）在飞手核心视图「操控」的左栏；首屏默认已改为调度工作台，
    // 这里显式导航到「操控」，不依赖默认视图。
    await gotoCoreView(page, 'pilot', '操控')
    // backend summary callsign is "Drone-<sysid>"; start-backend.mjs uses 9
    await expect(page.getByText('Drone-9', { exact: true })).toBeVisible({ timeout: 20000 })
    await expect(page.getByText('1/1 在线')).toBeVisible()
  })

  test('dock panel: REST-registered SN appears in list', async ({ page, request }) => {
    const sn = `E2E-DOCK-${Date.now()}`
    // 绑定已注册且在线的 drone-sim（PR3b-1 起 dock.register 校验飞机归属：
    // 未知 sysid 会被 400；e2e 后端只拉起 sysid=9）
    const res = await request.post(`${API}/docks`, {
      data: { name: 'E2E-Dock', model: 'E2E-M', sn, lat: 22.5916, lon: 113.9345, droneSysid: 9 },
    })
    expect(res.status(), 'dock register should be 201').toBe(201)

    await gotoCoreView(page, 'dispatch', '机巢')
    await expect(page.getByText(new RegExp('SN ' + sn))).toBeVisible({ timeout: 20000 })
  })

  test('旧 ?view= 深链：合法视图切到所属角色', async ({ page }) => {
    await page.goto('/?view=dock')
    await expect(page.getByLabel('切换角色工作台')).toHaveValue('dispatch')
    await expect(page.getByRole('button', { name: '机巢', exact: true })).toHaveAttribute('aria-current', 'page')
  })

  test('旧 ?view= 深链：非 ADMIN 冻结视图给诚实提示，不静默跳转', async ({ page }) => {
    await page.goto('/?view=formation&demo=1')
    // 不用 role=status：ApiErrorBanner/BudgetBadge 也用这个 role，离线时可能并存。
    const notice = page.locator('.view-notice')
    await expect(notice).toContainText('编队')
    await expect(notice).toContainText('未包含在当前试点版本')
    await expect(page.getByRole('button', { name: '操控', exact: true })).toHaveAttribute('aria-current', 'page')
  })

  test('旧 ?view= 深链：ADMIN 演示模式可打开冻结视图', async ({ page }) => {
    await page.goto('/?view=formation')
    await expect(page.locator('.view-notice.demo')).toContainText('演示能力，不用于生产')
    await expect(page.getByLabel('切换角色工作台')).toHaveValue('pilot')
    await expect(page.getByRole('button', { name: /演示/ })).toHaveClass(/active/)
    await expect(page.getByRole('heading', { name: '编队列表' })).toBeVisible()
  })

  test('非 ADMIN 持久化冻结视图：首帧也不挂载演示面板', async ({ page }) => {
    await page.addInitScript(() => {
      window.localStorage.setItem('nexus_last_view', 'formation')
      // 记录「编队列表」是否曾出现在 DOM，区分「从未挂载」与「先挂载后卸载」。
      window.__formationSeen = false
      const mark = () => {
        if (document.body && document.body.innerText.includes('编队列表')) {
          window.__formationSeen = true
        }
      }
      new MutationObserver(mark).observe(document, { subtree: true, childList: true, characterData: true })
    })
    await page.goto('/')
    await expect(page.locator('.view-notice.frozen')).toContainText('未包含在当前试点版本')
    await expect(page.getByRole('heading', { name: '编队列表' })).toHaveCount(0)
    expect(await page.evaluate(() => window.__formationSeen), '演示面板不应在首帧出现后又被卸载').toBe(false)
    await expect(page.getByRole('button', { name: '操控', exact: true })).toHaveAttribute('aria-current', 'page')
  })
})
