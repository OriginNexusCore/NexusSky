import { beforeEach, describe, expect, it } from 'vitest'
import { act, renderHook } from '@testing-library/react'
import useUI from '../src/hooks/useUI.js'

describe('useUI：角色工作台状态', () => {
  beforeEach(() => {
    localStorage.clear()
    window.history.replaceState({}, '', '/')
  })

  it('初始角色跟随持久化视图', () => {
    localStorage.setItem('nexus_last_view', 'geofence')
    const first = renderHook(() => useUI())
    expect(first.result.current.view).toBe('geofence')
    expect(first.result.current.role).toBe('pilot')
    first.unmount()
  })

  it('首次（无持久化）默认落到调度工作台（fleetops），与 workbench IA 一致', () => {
    const { result } = renderHook(() => useUI())
    expect(result.current.role).toBe('dispatch')
    expect(result.current.view).toBe('fleetops')
  })

  it('切角色后当前页不属于新角色则落到默认页，并持久化角色', () => {
    localStorage.setItem('nexus_last_view', 'control')
    const { result } = renderHook(() => useUI())
    expect(result.current.role).toBe('pilot')

    act(() => result.current.setRole('dispatch'))
    expect(result.current.role).toBe('dispatch')
    expect(result.current.view).toBe('fleetops')
    expect(localStorage.getItem('nexus_last_role')).toBe('dispatch')
  })

  it('丐版下切角色落到首个可用核心页，不停在被预算隐藏的默认页', () => {
    const { result } = renderHook(() => useUI())
    act(() => result.current.setRole('dispatch'))
    act(() => result.current.setBudgetMode('toy'))
    act(() => result.current.setRole('command'))

    // 指挥默认页 emergency 属千元级，丐版不可用；共享仪表盘仍可用。
    expect(result.current.view).toBe('dashboard')
  })

  it('管理视图不被角色兜底踢走', () => {
    localStorage.setItem('nexus_last_view', 'tenants')
    const { result } = renderHook(() => useUI())
    expect(result.current.view).toBe('tenants')
  })

  it('旧 ?view= 深链优先于本地持久化，并切到视图所属角色', () => {
    localStorage.setItem('nexus_last_view', 'control')
    window.history.replaceState({}, '', '/?view=dock')
    const { result } = renderHook(() => useUI())
    expect(result.current.view).toBe('dock')
    expect(result.current.role).toBe('dispatch')
    expect(result.current.viewNotice).toBeNull()
  })

  it('冻结视图深链不静默跳转；公共 demo=1 也不放行', () => {
    window.history.replaceState({}, '', '/?view=formation&demo=1')
    const { result } = renderHook(() => useUI())
    expect(result.current.view).toBe('control')
    expect(result.current.role).toBe('pilot')
    expect(result.current.viewNotice.kind).toBe('frozen')
    expect(result.current.viewNotice.message).toContain('编队')
    expect(result.current.viewNotice.message).toContain('未包含在当前试点版本')
  })

  it('未知视图深链给出链接失效提示；关闭后不再显示', () => {
    window.history.replaceState({}, '', '/?view=no-such-view')
    const { result } = renderHook(() => useUI())
    expect(result.current.viewNotice.kind).toBe('unknown')
    expect(result.current.viewNotice.message).toContain('no-such-view')
    act(() => result.current.dismissViewNotice())
    expect(result.current.viewNotice).toBeNull()
  })

  it('ADMIN 演示模式允许冻结深链并停留；切角色仍回默认页', () => {
    window.history.replaceState({}, '', '/?view=formation')
    const { result } = renderHook(() => useUI(true))
    expect(result.current.view).toBe('formation')
    expect(result.current.role).toBe('pilot')
    expect(result.current.viewNotice.kind).toBe('demo')
    expect(result.current.viewNotice.message).toContain('不用于生产')

    act(() => result.current.setRole('dispatch'))
    expect(result.current.view).toBe('fleetops')
    expect(result.current.viewNotice).toBeNull()
  })

  it('未登录冻结深链在 ADMIN 身份建立后补消费一次，不重放用户后续导航', () => {
    window.history.replaceState({}, '', '/?view=formation')
    const { result, rerender } = renderHook(
      ({ demo }) => useUI(demo),
      { initialProps: { demo: false } },
    )
    expect(result.current.view).toBe('control')
    expect(result.current.viewNotice.kind).toBe('frozen')

    act(() => rerender({ demo: true }))
    expect(result.current.view).toBe('formation')
    expect(result.current.viewNotice.kind).toBe('demo')

    act(() => result.current.setView('geofence'))
    act(() => rerender({ demo: false }))
    act(() => rerender({ demo: true }))
    expect(result.current.view).toBe('geofence')
  })

  it('非 ADMIN 的持久化冻结视图同步回退，不进入首帧', () => {
    localStorage.setItem('nexus_last_view', 'formation')
    const { result } = renderHook(() => useUI(false))
    expect(result.current.view).toBe('control')
    expect(result.current.role).toBe('pilot')
    expect(result.current.viewNotice.kind).toBe('frozen')
  })

  it('ADMIN 演示视图仍受预算过滤，不因豁免绕过档位', () => {
    window.history.replaceState({}, '', '/?view=formation')
    const { result } = renderHook(() => useUI(true))
    expect(result.current.view).toBe('formation')
    act(() => result.current.setBudgetMode('toy'))
    expect(result.current.view).toBe('control')
    expect(result.current.viewNotice).toBeNull()
  })

  it('切视图会清掉深链提示', () => {
    window.history.replaceState({}, '', '/?view=formation')
    const { result } = renderHook(() => useUI())
    act(() => result.current.setView('geofence'))
    expect(result.current.view).toBe('geofence')
    expect(result.current.viewNotice).toBeNull()
  })
})
