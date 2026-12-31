import { test, expect } from '@playwright/test'
import AxeBuilder from '@axe-core/playwright'

// 运行时无障碍回归：静态 jsx-a11y 只能看见源码形态，看不见“渲染后”的
// aria 关系、对比度、可聚焦性与角色树。这里用真浏览器 + axe 扫两个入口页面。
//
// 扫描口径：WCAG 2.1 A/AA。发现违规时把规则 id/impact/target 打进日志后判红；
// 修复必须改组件，不允许把规则降级成 warn（静态门禁同理）。

const SEVERITY = new Set(['critical', 'serious'])

async function scan(page) {
  return new AxeBuilder({ page })
    .withTags(['wcag2a', 'wcag2aa', 'wcag21a', 'wcag21aa'])
    .analyze()
}

function report(violations) {
  return violations.map((v) => ({
    id: v.id,
    impact: v.impact,
    help: v.help,
    nodes: v.nodes.slice(0, 3).map((n) => n.target.join(' ')),
  }))
}

test.describe('运行时无障碍（axe / WCAG 2.1 A+AA）', () => {
  test('登录页无 critical/serious 违规', async ({ page }) => {
    await page.goto('/')
    await expect(page.getByText('天枢 · 无人机地面站')).toBeVisible()

    const results = await scan(page)
    console.log('[a11y/login] ' + JSON.stringify(report(results.violations), null, 2))

    const blocking = results.violations.filter((v) => SEVERITY.has(v.impact))
    expect(blocking, '登录页存在 critical/serious 无障碍违规').toEqual([])
  })

  test('仪表盘无 critical/serious 违规', async ({ page }) => {
    await page.addInitScript(() => {
      window.sessionStorage.setItem('nexus_auth_token', 'e2e.a.b')
      window.sessionStorage.setItem('nexus_current_user', JSON.stringify(
        { username: 'e2e', role: 'ADMIN', tenantId: 1 }))
    })
    // 显式深链到仪表盘：不再依赖「首屏默认视图」是哪一页（默认落点已改为调度工作台）。
    await page.goto('/?view=dashboard')
    await expect(page.getByText('Drone-9', { exact: true })).toBeVisible({ timeout: 20000 })

    const results = await scan(page)
    console.log('[a11y/dashboard] ' + JSON.stringify(report(results.violations), null, 2))

    const blocking = results.violations.filter((v) => SEVERITY.has(v.impact))
    expect(blocking, '仪表盘存在 critical/serious 无障碍违规').toEqual([])
  })
})
