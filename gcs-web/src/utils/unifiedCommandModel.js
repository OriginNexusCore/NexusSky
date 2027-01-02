/**
 * 空地一体化应急指挥面板（UnifiedCommandPanel）的纯数据常量、样式与纯函数。
 *
 * 从 UnifiedCommandPanel.jsx 抽出（拆分第一批）：这些值与逻辑不依赖 React 状态，
 * 单独成模块便于复用/单测，也让主组件不再被上百行常量淹没。
 */

export const SCENARIO_TYPE_FALLBACK = [
  { type: 0, name: '地震' },
  { type: 1, name: '泥石流' },
  { type: 2, name: '火灾' },
  { type: 3, name: '自定义' },
]
// type 必须是后端的 int（0..3）：POST /scenarios/{type}/start 的 @PathVariable("type")
// 是 int，传字符串会被 Spring 判为类型不匹配直接 400。此清单仅在 GET /scenarios 失败时兜底。

// 编排阶段（六阶段流程）
export const PHASES = [
  { key: 'survey', label: '测绘' },
  { key: 'plan', label: '规划' },
  { key: 'deploy', label: '部署' },
  { key: 'service', label: '服务' },
  { key: 'selfheal', label: '自愈' },
  { key: 'verify', label: '验证' },
]

// 阶段状态 → 颜色
export const PHASE_STATUS_COLOR = {
  done: 'var(--ok)',
  running: 'var(--cyan)',
  pending: 'var(--dim)',
  failed: 'var(--crit)',
  skipped: 'var(--dim)',
}

// 编排终态
export const TERMINAL_STATUS = new Set([
  'COMPLETED', 'DONE', 'ABORTED', 'FAILED', 'ERROR',
])

// 无人机状态 → 颜色
export const DRONE_STATUS_COLOR = {
  ONLINE: 'var(--ok)',
  IDLE: 'var(--cyan)',
  BUSY: 'var(--gold)',
  LOW_BATTERY: 'var(--warn)',
  OFFLINE: 'var(--dim)',
  DAMAGED: 'var(--crit)',
  LOST: 'var(--crit)',
}

// 安防设备在线状态 → 颜色
export const ONLINE_COLOR = {
  online: 'var(--ok)',
  offline: 'var(--dim)',
  error: 'var(--crit)',
}

// PTZ 控制按钮
export const PTZ_BUTTONS = [
  { cmd: 'up', label: '▲', title: '上' },
  { cmd: 'left', label: '◀', title: '左' },
  { cmd: 'stop', label: '■', title: '停止' },
  { cmd: 'right', label: '▶', title: '右' },
  { cmd: 'down', label: '▼', title: '下' },
]

export const PTZ_ZOOM = [
  { cmd: 'zoomIn', label: '＋', title: '放大' },
  { cmd: 'zoomOut', label: '－', title: '缩小' },
]

// 事件去重 key
export function eventDedupKey(e) {
  if (e.id) return e.id
  const eventId = e.eventId || ''
  const ts = e.ts != null ? e.ts : (e.timestamp != null ? e.timestamp : '')
  if (eventId || ts) return eventId + '|' + ts
  const desc = e.description || e.message || e.title || ''
  const type = e.type || e.alarmType || ''
  const source = e.source || e.sourceType || ''
  const sev = e.severity || ''
  const composite = desc + '|' + type + '|' + source + '|' + sev
  if (composite === '|||') return null
  return 'cmp:' + composite
}

// ===== 内联样式（与面板其余部分共用）=====
export const cardStyle = {
  background: 'var(--bg-2)',
  border: '1px solid var(--line-2)',
  borderRadius: 4,
  padding: '6px 10px',
}

export const labelStyle = {
  fontSize: 10,
  color: 'var(--dim-2)',
  marginBottom: 2,
}

export const miniBtnStyle = {
  fontSize: 10,
  padding: '2px 8px',
  cursor: 'pointer',
  border: '1px solid var(--line-2)',
  background: 'transparent',
  color: 'var(--dim)',
  borderRadius: 3,
}
