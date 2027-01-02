import React from 'react'
import { PRIORITY_META } from '../utils/statusMeta'
import {
  PHASES,
  PHASE_STATUS_COLOR,
  DRONE_STATUS_COLOR,
  cardStyle,
  labelStyle,
} from '../utils/unifiedCommandModel.js'

/**
 * UnifiedCommandPanel 的展示子组件（拆分第一批）。
 *
 * 全部是纯展示：只接收已派生的数值/列表与少量回调，不持有状态、不发请求。
 * 行为与拆分前内联 JSX 逐字等价（主面板的接线/轮询/SSE 逻辑不动）。
 */

/** 圆环仪表盘组件。 */
export function Gauge({ value, label, color, size = 72 }) {
  const pct = Math.max(0, Math.min(100, Number(value) || 0))
  const r = size / 2 - 6
  const c = 2 * Math.PI * r
  const offset = c * (1 - pct / 100)
  const cx = size / 2
  return (
    <div style={{ textAlign: 'center', minWidth: size + 8 }}>
      <svg width={size} height={size} viewBox={`0 0 ${size} ${size}`}>
        <circle cx={cx} cy={cx} r={r} fill="none" stroke="var(--line-2)" strokeWidth="4" />
        <circle
          cx={cx} cy={cx} r={r} fill="none" stroke={color} strokeWidth="4"
          strokeDasharray={c} strokeDashoffset={offset}
          transform={`rotate(-90 ${cx} ${cx})`} strokeLinecap="round"
          style={{ transition: 'stroke-dashoffset 0.4s ease' }}
        />
        <text
          x={cx} y={cx + 4} textAnchor="middle" fontSize="12" fontWeight="bold"
          fill="var(--text)" fontFamily="var(--mono)"
        >
          {pct.toFixed(0)}%
        </text>
      </svg>
      <div style={{ fontSize: 9, color: 'var(--dim-2)', marginTop: 1 }}>{label}</div>
    </div>
  )
}

/** 编排进度时间线（六阶段）。activePlan 为空时不渲染。 */
export function OrchestrationTimeline({ activePlan, getPhaseStatus }) {
  if (!activePlan) return null
  return (
    <div style={{ ...cardStyle, padding: 8 }}>
      <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center' }}>
        <span style={labelStyle}>编排进度 · 计划 {activePlan.planId} · 状态 {activePlan.status || '--'}</span>
      </div>
      <div style={{
        display: 'flex', alignItems: 'center', justifyContent: 'space-between',
        marginTop: 6, position: 'relative',
      }}>
        <div style={{
          position: 'absolute', top: 12, left: '4%', right: '4%',
          height: 2, background: 'var(--line-2)', zIndex: 0,
        }} />
        {PHASES.map((phase, i) => {
          const status = getPhaseStatus(phase.key)
          const color = PHASE_STATUS_COLOR[status] || 'var(--dim)'
          return (
            <div key={phase.key} style={{ display: 'flex', flexDirection: 'column', alignItems: 'center', zIndex: 1, flex: 1 }}>
              <div style={{
                width: 24, height: 24, borderRadius: '50%',
                border: `2px solid ${color}`,
                background: status === 'done' ? color : 'var(--bg-1)',
                display: 'flex', alignItems: 'center', justifyContent: 'center',
                fontSize: 10, fontWeight: 'bold', color: status === 'done' ? 'var(--bg-1)' : color,
                fontFamily: 'var(--mono)',
                boxShadow: status === 'running' ? `0 0 6px ${color}` : 'none',
              }}>
                {status === 'done' ? '✓' : i + 1}
              </div>
              <div style={{ fontSize: 9, color, marginTop: 2, whiteSpace: 'nowrap' }}>
                {phase.label}
              </div>
            </div>
          )
        })}
      </div>
    </div>
  )
}

/** 底部三栏：仪表盘 + 优先级任务队列 + 视频融合区。 */
export function BottomDashboard({
  coveragePct,
  connectivityPct,
  connectivityRate,
  recoveryRate,
  groupedTasks,
  survDevices,
  drones,
}) {
  return (
    <div style={{
      display: 'grid',
      gridTemplateColumns: 'auto 1fr 1fr',
      gap: 8,
    }}>
      {/* 仪表盘区 */}
      <div style={{ ...cardStyle, padding: 8, display: 'flex', gap: 12, alignItems: 'center', justifyContent: 'center' }}>
        <Gauge value={coveragePct} label="覆盖率" color="var(--ok)" size={64} />
        <Gauge value={connectivityPct ?? connectivityRate} label="连通率" color="var(--cyan)" size={64} />
        <Gauge value={recoveryRate} label="恢复率" color={recoveryRate >= 80 ? 'var(--ok)' : recoveryRate >= 50 ? 'var(--warn)' : 'var(--crit)'} size={64} />
      </div>

      {/* 优先级任务队列 */}
      <div style={{ ...cardStyle, padding: 6 }}>
        <div style={labelStyle}>优先级任务队列</div>
        {groupedTasks.length === 0 ? (
          <div className="empty-hint">暂无任务</div>
        ) : (
          <div style={{ maxHeight: 100, overflowY: 'auto' }}>
            {groupedTasks.map(([priority, tasks]) => {
              const meta = PRIORITY_META[priority] || PRIORITY_META.P3
              return (
                <div key={priority} style={{ marginBottom: 4 }}>
                  <div style={{
                    fontSize: 9, color: meta.color, fontWeight: 'bold', marginBottom: 2,
                    display: 'flex', justifyContent: 'space-between',
                  }}>
                    <span>{meta.label}</span>
                    <span style={{ color: 'var(--dim-2)' }}>{tasks.length} 个任务</span>
                  </div>
                  {tasks.slice(0, 3).map((t, i) => (
                    <div key={t.id || t.taskId || i} style={{
                      fontSize: 9, color: 'var(--dim)', padding: '2px 4px',
                      borderBottom: '1px solid var(--line-2)',
                      display: 'flex', justifyContent: 'space-between',
                    }}>
                      <span>{t.name || t.description || t.type || '--'}</span>
                      <span style={{ color: 'var(--cyan)' }}>{t.status || t.state || '--'}</span>
                    </div>
                  ))}
                </div>
              )
            })}
          </div>
        )}
      </div>

      {/* 视频融合区 */}
      <div style={{ ...cardStyle, padding: 6 }}>
        <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center' }}>
          <span style={labelStyle}>视频融合区</span>
          <span style={{ fontSize: 9, color: 'var(--dim-2)' }}>
            安防 4 分屏 + 无人机航拍 2 分屏
          </span>
        </div>
        <div style={{
          display: 'grid',
          gridTemplateColumns: '1fr 1fr 1fr 1fr 1fr 1fr',
          gridTemplateRows: '1fr 1fr',
          gap: 2,
          marginTop: 4,
          minHeight: 80,
          background: '#000',
          borderRadius: 3,
          padding: 2,
        }}>
          {/* 安防视频 4 分屏（左侧 2x2） */}
          {survDevices.filter((d) => d.status === 'online').slice(0, 4).map((d, i) => (
            <div key={`v-surv-${d.id}`} style={{
              gridColumn: `${i % 2 + 1}`,
              gridRow: `${Math.floor(i / 2) + 1}`,
              background: '#0a0e1a',
              border: '1px solid var(--line-2)',
              borderRadius: 2,
              display: 'flex', alignItems: 'center', justifyContent: 'center',
              fontSize: 8, color: 'var(--dim-2)',
              overflow: 'hidden',
            }}>
              <span style={{ color: 'var(--ok)', fontSize: 8 }}>●</span>
              <span style={{ marginLeft: 2 }}>{d.name || d.id}</span>
            </div>
          ))}
          {/* 无人机航拍 2 分屏（右侧 1x2） */}
          {drones.filter((d) => d.online).slice(0, 2).map((d, i) => (
            <div key={`v-drone-${d.sysid || i}`} style={{
              gridColumn: `${5 + i}`,
              gridRow: '1 / span 2',
              background: '#0a0e1a',
              border: '1px solid var(--cyan)',
              borderRadius: 2,
              display: 'flex', alignItems: 'center', justifyContent: 'center',
              fontSize: 8, color: 'var(--cyan)',
              overflow: 'hidden',
            }}>
              <span>UAV-{d.sysid || i + 1}</span>
            </div>
          ))}
          {/* 空位填充 */}
          {survDevices.filter((d) => d.status === 'online').length < 4 &&
            Array.from({ length: 4 - survDevices.filter((d) => d.status === 'online').length }).map((_, i) => (
              <div key={`v-empty-surv-${i}`} style={{
                gridColumn: `${(survDevices.filter((d) => d.status === 'online').length % 2) + i % 2 + 1}`,
                gridRow: `${Math.floor((survDevices.filter((d) => d.status === 'online').length + i) / 2) + 1}`,
                background: '#0a0e1a',
                border: '1px solid var(--line-2)',
                borderRadius: 2,
                display: 'flex', alignItems: 'center', justifyContent: 'center',
                fontSize: 8, color: 'var(--dim-2)',
              }}>
                空位
              </div>
            ))
          }
          {drones.filter((d) => d.online).length < 2 &&
            Array.from({ length: 2 - drones.filter((d) => d.online).length }).map((_, i) => (
              <div key={`v-empty-drone-${i}`} style={{
                gridColumn: `${5 + drones.filter((d) => d.online).length + i}`,
                gridRow: '1 / span 2',
                background: '#0a0e1a',
                border: '1px solid var(--line-2)',
                borderRadius: 2,
                display: 'flex', alignItems: 'center', justifyContent: 'center',
                fontSize: 8, color: 'var(--dim-2)',
              }}>
                空位
              </div>
            ))
          }
        </div>
      </div>
    </div>
  )
}

/** 空地态势融合数据展示（地面单位 / 空中单位 / 协同任务）。 */
export function AirGroundSituationPanel({ airGroundSituation }) {
  if (!airGroundSituation) return null
  return (
    <div style={{ ...cardStyle, padding: 8 }}>
      <div style={labelStyle}>空地协同态势</div>
      <div style={{
        display: 'grid',
        gridTemplateColumns: '1fr 1fr 1fr',
        gap: 8,
        marginTop: 4,
      }}>
        {/* 地面人员/设备位置 */}
        <div>
          <div style={{ fontSize: 9, color: 'var(--ok)', fontWeight: 'bold', marginBottom: 2 }}>地面单位</div>
          {(airGroundSituation.surveillanceDevices || airGroundSituation.groundUnits || airGroundSituation.groundPersonnel || []).length === 0 ? (
            <div className="empty-hint">暂无地面单位</div>
          ) : (
            (airGroundSituation.surveillanceDevices || airGroundSituation.groundUnits || airGroundSituation.groundPersonnel || []).slice(0, 5).map((u, i) => (
              <div key={u.id || i} style={{
                fontSize: 9, color: 'var(--dim)', padding: '2px 4px',
                borderBottom: '1px solid var(--line-2)',
                display: 'flex', justifyContent: 'space-between',
              }}>
                <span>{u.name || u.unitName || u.id || '--'}</span>
                <span style={{ color: u.status === 'active' || u.online ? 'var(--ok)' : 'var(--dim-2)' }}>
                  {u.status || (u.online ? '在线' : '离线')}
                </span>
              </div>
            ))
          )}
        </div>

        {/* 空中无人机状态 */}
        <div>
          <div style={{ fontSize: 9, color: 'var(--cyan)', fontWeight: 'bold', marginBottom: 2 }}>空中单位</div>
          {(airGroundSituation.droneStatuses || airGroundSituation.aerialUnits || airGroundSituation.drones || []).length === 0 ? (
            <div className="empty-hint">暂无空中单位</div>
          ) : (
            (airGroundSituation.droneStatuses || airGroundSituation.aerialUnits || airGroundSituation.drones || []).slice(0, 5).map((u, i) => {
              const sysid = u.sysid || u.id || i
              const status = String(u.status || u.state || (u.online ? 'ONLINE' : 'OFFLINE')).toUpperCase()
              const statusColor = DRONE_STATUS_COLOR[status] || (u.online ? 'var(--ok)' : 'var(--dim)')
              return (
                <div key={sysid} style={{
                  fontSize: 9, color: 'var(--dim)', padding: '2px 4px',
                  borderBottom: '1px solid var(--line-2)',
                  display: 'flex', justifyContent: 'space-between',
                }}>
                  <span>UAV-{sysid}</span>
                  <span style={{ color: statusColor }}>{status}</span>
                </div>
              )
            })
          )}
        </div>

        {/* 协同任务列表 */}
        <div>
          <div style={{ fontSize: 9, color: 'var(--warn)', fontWeight: 'bold', marginBottom: 2 }}>协同任务</div>
          {(airGroundSituation.coordinationTasks || airGroundSituation.tasks || []).length === 0 ? (
            <div className="empty-hint">暂无协同任务</div>
          ) : (
            (airGroundSituation.coordinationTasks || airGroundSituation.tasks || []).slice(0, 5).map((t, i) => (
              <div key={t.id || t.taskId || i} style={{
                fontSize: 9, color: 'var(--dim)', padding: '2px 4px',
                borderBottom: '1px solid var(--line-2)',
                display: 'flex', justifyContent: 'space-between',
              }}>
                <span>{t.name || t.description || t.type || '--'}</span>
                <span style={{ color: t.status === 'COMPLETED' || t.status === 'DONE' ? 'var(--ok)' : t.status === 'FAILED' ? 'var(--crit)' : 'var(--cyan)' }}>
                  {t.status || t.state || '--'}
                </span>
              </div>
            ))
          )}
        </div>
      </div>
    </div>
  )
}

/** 联动日志（最新 5 条）；空列表不渲染。 */
export function LinkageLogs({ linkageLogs }) {
  if (!linkageLogs || linkageLogs.length === 0) return null
  return (
    <div style={{ ...cardStyle, padding: 6 }}>
      <div style={labelStyle}>联动日志（最新 5 条）</div>
      <div style={{ maxHeight: 80, overflowY: 'auto' }}>
        {linkageLogs.slice(0, 5).map((log, i) => (
          <div key={log.id || i} style={{
            fontSize: 9, color: 'var(--dim)', padding: '2px 4px',
            borderBottom: '1px solid var(--line-2)',
            display: 'flex', justifyContent: 'space-between', gap: 8,
          }}>
            <span style={{ flex: 1, overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }}>
              {log.eventDescription || log.message || log.alarmType || '--'}
            </span>
            <span style={{ color: 'var(--cyan)', flexShrink: 0 }}>{log.action || log.actionType || '--'}</span>
            <span style={{ color: log.result === 'SUCCESS' || log.status === 'SUCCESS' ? 'var(--ok)' : log.result === 'FAILED' || log.status === 'FAILED' ? 'var(--crit)' : 'var(--warn)', flexShrink: 0 }}>
              {log.result || log.status || '--'}
            </span>
          </div>
        ))}
      </div>
    </div>
  )
}
