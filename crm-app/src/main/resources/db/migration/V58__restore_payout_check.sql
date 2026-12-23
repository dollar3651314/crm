-- 第 7 批 B7-3 恢复后的核对页（说明书 R-43-02、R-43-03；技术方案 8.7 续第 5 条、08-权限与审计-3）。
-- 迁移号：任务书预排 V57；B7-7（#146）合 staging 6202206 后占 V57，这里取 V58（以后合并时若被占，按 staging 当时最大号 + 1 改名，文件内容不变）。
--
-- 1. 核对结论：同一次恢复（restore_at_utc = restore_state.restored_at_utc）里，一张资金单每类只记一次（fund_tx_id + kind + restore_at_utc 唯一）。
--    kind 分两类：PAYOUT 出金结论（PAID / FAILED / RESEND）、CHECKED 已核对。审批中的出金先标已核对、恢复期间再审批通过进待财务确认的，
--    还能再下出金结论（#157 审查 🔴1）；再一次恢复数据是新的一轮，同一张单可以重新核对（🟡1）。
--    出金（待财务确认）三种：PAID 已付 → 已完成；FAILED 终态失败 / 审核拒绝 → 退回钱包；RESEND 查不到 → 标再发（回待付款，B7-4 发）。
--    其他待核对的单（审批中的出金 / 调账 / 划转、已通过·等执行的调账 / 提佣）：CHECKED 已核对（只记录，不改单）。
--    topup_ref 是 TopUP 记录号或截图文件名（必填；原型同款文字框）；attachment_id 留给以后的上传文件（本块不做上传，空）。
--    checked_at_utc 是员工填的"在 TopUP 里看的时刻"；gate_at_utc 是那一刻算出的门槛（最后一次发出 / 恢复命令两者晚的 + 24 小时）。
CREATE TABLE restore_payout_check (
  id             BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  fund_tx_id     BIGINT UNSIGNED NOT NULL,
  kind           VARCHAR(8)      NOT NULL COMMENT 'PAYOUT 出金结论 / CHECKED 已核对',
  verdict        VARCHAR(16)     NOT NULL COMMENT 'PAID / FAILED / RESEND / CHECKED',
  topup_ref      VARCHAR(200)    NULL COMMENT 'TopUP 记录号或截图文件名（出金三种必填）',
  attachment_id  BIGINT UNSIGNED NULL COMMENT '上传的截图（本块不做上传，留空）',
  tx_hash        VARCHAR(128)    NULL COMMENT '已付时的交易哈希',
  note           VARCHAR(500)    NULL,
  prev_status    VARCHAR(24)     NOT NULL COMMENT '核对前资金单状态',
  checked_at_utc DATETIME(3)     NULL COMMENT '员工填的核对时刻（UTC）',
  gate_at_utc    DATETIME(3)     NULL COMMENT '门槛时刻（UTC）：max(最后一次发出, 恢复命令) + 24 小时',
  restore_at_utc DATETIME(3)     NOT NULL COMMENT '哪一次恢复：restore_state.restored_at_utc（核对轮次）',
  staff_id       BIGINT UNSIGNED NOT NULL,
  staff_name     VARCHAR(64)     NOT NULL,
  created_at     DATETIME(3)     NOT NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_restore_payout_check_round (fund_tx_id, kind, restore_at_utc)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = '恢复后核对结论（第 7 批 B7-3）';

-- 2. 恢复前的状态：启动转换把出金改成待财务确认时记下原来的状态（WAIT_PAYMENT / PAYING / PAYOUT_UNKNOWN），
--    恢复期间审批通过的记 PENDING；核对页"恢复前"一列看它。别的单转换不改状态，这一列空。
ALTER TABLE fund_tx ADD COLUMN restore_prev_status VARCHAR(24) NULL COMMENT '恢复后转待财务确认前的状态（第 7 批 B7-3）' AFTER restore_check;
