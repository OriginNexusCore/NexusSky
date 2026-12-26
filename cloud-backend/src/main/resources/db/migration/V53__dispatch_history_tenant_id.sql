-- V53__dispatch_history_tenant_id.sql: dispatch_history 增加 tenant_id，支撑按租户过滤出警历史（2026-12-27 立项 H3）。
--
-- 背景：V31 建了 dispatch_history 但只有 8 列，没有租户归属；AutoDispatch 的 /history、/active
-- 此前对全租户可见（任何租户的 OBSERVER 都能看到全部出警记录与 dispatchId），
-- POST /{dispatchId}/abort 也没有归属校验。加列后租户域只读本租户记录。
--
-- 历史行 tenant_id 只能为 NULL（当初没有采集租户）——按「未归属资源仅全局管理员可见」口径处理，
-- 不做猜测性回填；重启恢复（restoreHistoryFromRepository）经 toRecord 带出该列。

ALTER TABLE dispatch_history ADD COLUMN IF NOT EXISTS tenant_id INTEGER;
