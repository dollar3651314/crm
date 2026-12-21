-- 第 6 批 B6-3 对账差异处理页（任务书 -3 B6-3；说明书 R-13-05、06、10，13.3 状态机；技术方案 7.6）。迁移号：B6-2 用 V47，本块取 V48。
-- 差异：待处理 OPEN →（领取）处理中 PROCESSING →（认领 / 标已处理）已处理 DONE；处理中发起扣回调账 → 等调账审批 WAITING_ADJUSTMENT →
-- 调账通过 → DONE，驳回 / 撤回 → 回 OPEN（领取人清空，可再领取）。领取 30 分钟不动自动放回 OPEN（等调账的不放）。
ALTER TABLE recon_diff
  ADD COLUMN claimed_by        BIGINT UNSIGNED NULL COMMENT '领取人（员工 id）；放回待处理时清空',
  ADD COLUMN claimed_at_utc    DATETIME(3)     NULL COMMENT '领取时刻（30 分钟释放从这里算）',
  ADD COLUMN handled_by        BIGINT UNSIGNED NULL COMMENT '处理人（认领 / 标已处理的员工；调账通过时 = 发起调账的领取人）',
  ADD COLUMN handled_at_utc    DATETIME(3)     NULL,
  ADD COLUMN handle_method     VARCHAR(16)     NULL COMMENT 'ACKNOWLEDGE 认领（MT5 后台改余额）/ CLOSE 核实后标已处理 / CLAWBACK 扣回调账通过',
  ADD COLUMN handle_reason     VARCHAR(500)    NULL COMMENT '认领 / 标已处理的原因（只在后台看）',
  ADD COLUMN handle_fund_tx_id BIGINT UNSIGNED NULL COMMENT '认领建的"MT5 后台改余额"资金单 / 通过的扣回调账单',
  ADD COLUMN wait_since_utc    DATETIME(3)     NULL COMMENT '进入等调账审批的时刻（"等调账超 3 天"从这里算）',
  ADD COLUMN reminded_day      DATE            NULL COMMENT '"等调账超 3 天"最近一次提醒的服务器日（同一天不重复）',
  ADD KEY idx_recon_diff_claimed (status, claimed_at_utc),
  ADD CONSTRAINT fk_recon_diff_handle_fund_tx FOREIGN KEY (handle_fund_tx_id) REFERENCES fund_tx (id);
