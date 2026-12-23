-- 第 7 批 B7-4 crm restore-confirm 和确认后按顺序执行（说明书 R-43-04～07、AC-43-05；技术方案 8.7 续"确认前的清单""确认后怎么发"）。
-- 迁移号：派工补充定 V59；合 staging 59a5902 时 V59 已被 B7-6（V59__doc_key_check.sql）占，按 staging 最大号 + 1 改 V60（文件内容不变）。
--
-- 1. restore_confirm_log：每次预览 / 确认一行（拒绝的也记）。清单摘要 JSON = 每组笔数、总金额、单号；digest = 清单的 SHA-256（预览给出，确认时带回来比）。
CREATE TABLE restore_confirm_log (
  id             BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  kind           VARCHAR(16)     NOT NULL COMMENT 'PREVIEW 预览 / CONFIRM 确认',
  result         VARCHAR(32)     NOT NULL COMMENT 'LISTED 已列清单 / BLOCKED 有挡确认的单 / COUNT_MISMATCH 笔数对不上 / LIST_CHANGED 清单变了 / NOT_PENDING 不在待确认 / VERIFY_ONLY 演练模式不许确认 / CONFIRMED 已确认',
  summary_json   JSON            NULL COMMENT '清单摘要（每组笔数、总金额、单号、挂起中不计入合计的单；被挡时是挡住的单号）',
  digest         CHAR(64)        NULL COMMENT '清单摘要的 SHA-256',
  input_count    INT             NULL COMMENT 'Amos 输入的总笔数（预览没有）',
  total_count    INT             NULL COMMENT '清单的总笔数',
  operator       VARCHAR(64)     NOT NULL COMMENT '--operator',
  actor_name     VARCHAR(128)    NOT NULL COMMENT '审计经办人：服务器命令·姓名',
  identity_json  JSON            NULL COMMENT '服务器登录身份、SSH 公钥指纹',
  created_at     DATETIME(3)     NOT NULL,
  PRIMARY KEY (id),
  KEY idx_restore_confirm_log_at (created_at)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = '恢复确认命令的记录（第 7 批 B7-4）';

-- 2. 确认后执行任务的租约（每分钟一轮，同一时刻只跑一个）：挂在 restore_state 这一行上（归 restore 模块；任务书写的 job_lease 归 rebate，
--    跨模块写要加表归属例外，所以不用它）。拿租约的条件更新同时要求"已确认"（pending = 0 且 confirmed_at_utc 有值）。
ALTER TABLE restore_state
  ADD COLUMN resume_owner     VARCHAR(64) NULL COMMENT '确认后执行任务的租约持有者（第 7 批 B7-4）',
  ADD COLUMN resume_until_utc DATETIME(3) NULL COMMENT '租约到期（UTC）';

-- 3. 待发划转（两个方向）确认后先按 CRM#单号 查 MT5：查询失败的连续次数，满 3 次转待人工（status = MANUAL，进财务待办，不再自动发）。
ALTER TABLE fund_tx ADD COLUMN restore_query_fails TINYINT UNSIGNED NOT NULL DEFAULT 0 COMMENT '确认后按 CRM# 查 MT5 连续失败次数（第 7 批 B7-4）' AFTER restore_prev_status;
