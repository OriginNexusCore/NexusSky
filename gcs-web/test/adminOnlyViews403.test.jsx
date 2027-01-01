import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { render, screen, waitFor } from '@testing-library/react'

/**
 * D4 裁决（PR #459）后的前端口径：全局基础设施视图仅 ADMIN。
 *
 * 后端对 OPERATOR/OBSERVER 返回 403；这里钉住三件事：
 * 1. 三个面板收到 403 时显示"需要管理员权限"占位，而不是静默空列表；
 * 2. 403 不被当成普通取数失败（不显示 "HTTP 403" 之类的原始错误）；
 * 3. 非 403 失败仍走原有错误通路（占位不得吞掉真实故障）。
 */

const mocks = vi.hoisted(() => ({
  api: {
    getMeshTopology: vi.fn(),
    getMeshLinks: vi.fn(),
    getCellTowers: vi.fn(),
    getCellTowerHandovers: vi.fn(),
    getRidStatus: vi.fn(),
  },
  getAuthToken: vi.fn(() => 'test-token'),
}))

vi.mock('../src/api.js', () => ({ api: mocks.api, getAuthToken: mocks.getAuthToken }))

import AdminOnlyNotice from '../src/components/AdminOnlyNotice.jsx'
import MeshTopologyPanel from '../src/components/MeshTopologyPanel.jsx'
import CellTowerPanel from '../src/components/CellTowerPanel.jsx'
import RidPanel from '../src/components/RidPanel.jsx'

function httpErr(status, message) {
  const e = new Error(message || `HTTP ${status}`)
  e.status = status
  return e
}

function expectNotice(title) {
  return waitFor(() => {
    const notice = screen.getByTestId('admin-only-notice')
    expect(notice).toBeTruthy()
    expect(notice.textContent).toContain('需要管理员权限')
    expect(notice.textContent).toContain(title)
    expect(notice.textContent).not.toContain('HTTP 403')
  })
}

beforeEach(() => {
  mocks.api.getMeshTopology.mockReset()
  mocks.api.getMeshLinks.mockReset()
  mocks.api.getCellTowers.mockReset()
  mocks.api.getCellTowerHandovers.mockReset()
  mocks.api.getRidStatus.mockReset()
})

afterEach(() => {
  vi.unstubAllGlobals()
})

describe('AdminOnlyNotice 组件本体', () => {
  it('渲染标题、权限说明与可选提示', () => {
    render(<AdminOnlyNotice title="示例视图" hint="单点查询仍开放" />)
    const notice = screen.getByTestId('admin-only-notice')
    expect(notice.textContent).toContain('示例视图')
    expect(notice.textContent).toContain('需要管理员权限')
    expect(notice.textContent).toContain('仅 ADMIN 角色可读')
    expect(notice.textContent).toContain('单点查询仍开放')
  })
})

describe('Mesh 拓扑：403 → 权限占位', () => {
  it('拓扑与链路同时 403 时显示占位，且不渲染空拓扑', async () => {
    mocks.api.getMeshTopology.mockRejectedValue(httpErr(403, 'forbidden: requires role ADMIN'))
    mocks.api.getMeshLinks.mockRejectedValue(httpErr(403, 'forbidden: requires role ADMIN'))
    render(<MeshTopologyPanel />)
    await expectNotice('应急 Mesh 自愈组网')
  })

  it('只有链路 403 也算无权限（两个都是全局聚合）', async () => {
    mocks.api.getMeshTopology.mockResolvedValue({ nodes: [{ sysid: 1 }] })
    mocks.api.getMeshLinks.mockRejectedValue(httpErr(403))
    render(<MeshTopologyPanel />)
    await expectNotice('应急 Mesh 自愈组网')
  })

  it('非 403 失败仍走错误通路，不显示权限占位', async () => {
    mocks.api.getMeshTopology.mockRejectedValue(httpErr(500, 'boom'))
    mocks.api.getMeshLinks.mockResolvedValue({ links: [] })
    render(<MeshTopologyPanel />)
    await waitFor(() => {
      expect(screen.queryByTestId('admin-only-notice')).toBeNull()
      expect(screen.getByText(/拓扑获取失败/).textContent).toContain('boom')
    })
  })
})

describe('基站：403 → 权限占位', () => {
  it('基站列表与切换历史 403 时显示占位', async () => {
    mocks.api.getCellTowers.mockRejectedValue(httpErr(403))
    mocks.api.getCellTowerHandovers.mockRejectedValue(httpErr(403))
    render(<CellTowerPanel />)
    await expectNotice('移动基站载荷')
  })

  it('非 403 失败不显示占位', async () => {
    mocks.api.getCellTowers.mockRejectedValue(httpErr(502, 'upstream down'))
    mocks.api.getCellTowerHandovers.mockResolvedValue({ handovers: [] })
    render(<CellTowerPanel />)
    await waitFor(() => {
      expect(screen.queryByTestId('admin-only-notice')).toBeNull()
      expect(screen.getByText(/拓扑获取失败/).textContent).toContain('upstream down')
    })
  })
})

describe('RID 状态：403 → 权限占位', () => {
  it('api 返回 403 时显示占位而不是 "HTTP 403"', async () => {
    mocks.api.getRidStatus.mockRejectedValue(httpErr(403))
    render(<RidPanel />)
    await expectNotice('RID 运行识别状态')
    expect(screen.queryByText(/HTTP 403/)).toBeNull()
  })

  it('api 返回 500 时仍显示原始错误', async () => {
    mocks.api.getRidStatus.mockRejectedValue(httpErr(500))
    render(<RidPanel />)
    await waitFor(() => {
      expect(screen.queryByTestId('admin-only-notice')).toBeNull()
      expect(screen.getByText(/HTTP 500/)).toBeTruthy()
    })
  })

  it('200 时不显示占位', async () => {
    mocks.api.getRidStatus.mockResolvedValue({ snapshots: [] })
    render(<RidPanel />)
    await waitFor(() => {
      expect(screen.queryByTestId('admin-only-notice')).toBeNull()
      expect(screen.getByText('暂无 RID 状态数据')).toBeTruthy()
    })
  })
})
