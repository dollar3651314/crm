-- 第 5 批 B5-4 提佣（任务书 -4 B5-4；说明书 R-11-08～R-11-17；技术方案 6.10、6.11；通知 E-29、E-30）。
-- 迁移号：staging 最大 V36，V37 契约 E 证明分支（#93，不合并）、V38 B5-2（#94）、V39 B5-3（#95）已占，本块取 V40。
-- 提佣单放 fund_tx（类型 COMMISSION_WITHDRAW，单号前缀 CWD），请求编号防重用 fund_tx 已有的唯一键 (submitter_kind, submitter_id, request_id)，不建新表。

-- 提佣审批：审核权限 SP-07（提佣审核，每笔都审），时限 1440 分钟。类型码 approval_type.type 只有 16 个字符，用单号前缀 CWD
INSERT INTO approval_type (type, name_zh, name_en, review_perm, deadline_minutes, test_only, enabled) VALUES
  ('CWD', '提佣审批', 'Commission withdrawal approval', 'SP-07', 1440, 0, 1);

-- E-29 提佣驳回（IB：站内信 + 邮件写原因）。提交、到账只发站内信（32-通知-2 第 22 行），不进邮件模板
INSERT INTO notify_template (template_key, lang, version, subject, body, created_by_type, created_by_id, created_at) VALUES
  ('CUST_CWD_REJECTED', 'zh', 1, '【crm】提佣未通过：{amount} USD 已退回佣金钱包', '你的提佣申请（{amount} USD）未通过，原因：{reason}。金额已退回佣金钱包，可重新申请。', 'SYSTEM', NULL, UTC_TIMESTAMP(3)),
  ('CUST_CWD_REJECTED', 'en', 1, 'Commission withdrawal rejected — {amount} USD returned', 'Your commission withdrawal request for {amount} USD was not approved. Reason: {reason}. The amount has been returned to your commission wallet and you may apply again.', 'SYSTEM', NULL, UTC_TIMESTAMP(3));

-- 提佣核对快照（#96 审查 🔴：重算不放进"通过"的事务）：审批页打开"提佣核对"（GET，事务外）时算好存下来；"通过"在锁下只比指纹（核对之后有没有新入账的明细）。
-- 每张提佣单一行，每次打开核对覆盖。fingerprint：范围里已入账日结单的张数 / 最大 id / 明细条数合计 / 金额合计，加明细条数 / 最大 id / 金额合计。
-- red_codes：红项代码（RECOMPUTE、SHORT_HOLD、SAME_IP、UNVERIFIABLE，逗号分隔；冻结不存，通过时在锁下现查）
CREATE TABLE cwd_review (
  fund_tx_id BIGINT NOT NULL,
  computed_at_utc DATETIME(3) NOT NULL,
  item_count INT NOT NULL,
  fingerprint VARCHAR(255) NOT NULL,
  red_codes VARCHAR(255) NOT NULL,
  PRIMARY KEY (fund_tx_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = '提佣核对快照';
