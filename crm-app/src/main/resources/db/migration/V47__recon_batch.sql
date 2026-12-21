-- 第 6 批 B6-2 对账批次与 crm ↔ MT5 逐笔对账（任务书 -2 B6-2；技术方案 7.3；说明书 R-13-01、02、04，R-08-07，38 的 F17、F19）。
-- 迁移号：B6-1 用 V46，本块取 V47。

-- 一个服务器日、一个对账方一行（R-13-04"批次记一致 N 条、差异 M 条"）；重跑只更新这一行（attempt + 1）
CREATE TABLE recon_batch (
  server_day     DATE         NOT NULL,
  party          VARCHAR(16)  NOT NULL COMMENT 'MT5 / TOPUP',
  status         VARCHAR(16)  NOT NULL COMMENT 'RUNNING 对账中 / DONE 完成 / FAILED 失败',
  match_count    INT          NOT NULL DEFAULT 0 COMMENT '一致几条（最近一次）',
  diff_count     INT          NOT NULL DEFAULT 0 COMMENT '差异几条（最近一次发现的，含以前已记过的）',
  coverage_done  INT          NULL COMMENT '覆盖了几个（B6-4"覆盖 N / M"用；MT5 = 比过的成交笔数）',
  coverage_total INT          NULL COMMENT '应覆盖几个',
  attempt        INT          NOT NULL DEFAULT 1,
  started_utc    DATETIME(3)  NOT NULL,
  ended_utc      DATETIME(3)  NULL,
  error          VARCHAR(500) NULL,
  mailed_utc     DATETIME(3)  NULL COMMENT '有差异时发过"对账差异"邮件的时刻；发过就不再发（重跑不重复发）',
  PRIMARY KEY (server_day, party)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = '对账批次（7.3，一天一个对账方一行）';

-- 差异多记成交量（VOLUME_MISMATCH 两边都记）和登录号；"crm 没有这个账号"在处理完之前同一个账号只一条（R-08-07）：
-- open_login 只在 UNKNOWN_LOGIN 且没处理完（不是 DONE）时等于登录号，唯一键挡住第二条；记差异的 upsert 撞上它就只更新次数
ALTER TABLE recon_diff
  ADD COLUMN login            BIGINT UNSIGNED NULL COMMENT 'MT5 登录号（MT5 对账的差异）',
  ADD COLUMN crm_volume_raw   BIGINT          NULL COMMENT 'crm 成交副本里的成交量原值（VOLUME_MISMATCH）',
  ADD COLUMN party_volume_raw BIGINT          NULL COMMENT '整天补拉拿到的成交量原值（VOLUME_MISMATCH）',
  ADD COLUMN ib_id            BIGINT UNSIGNED NULL COMMENT '按 IB 拆的成交差异（DEAL_MISSING / VOLUME_MISMATCH）= 这个 IB（扣回对象，crm_amount = 它在这笔的佣金）；整笔一条和别的类型为空 = 不能扣回',
  ADD COLUMN open_login       BIGINT UNSIGNED AS (CASE WHEN diff_type = 'UNKNOWN_LOGIN' AND status <> 'DONE' THEN login END) STORED
    COMMENT '"crm 没有这个账号"没处理完 = 登录号，否则空（唯一键：同一账号只一条）';
CREATE UNIQUE INDEX uk_recon_diff_open_login ON recon_diff (open_login);

-- 整天补拉见到的每笔成交多记几样，对账只用这张表当"MT5 这一天有什么"（不另调 MT5，7.3"数据来源"）
ALTER TABLE refill_seen
  ADD COLUMN login      BIGINT UNSIGNED NULL,
  ADD COLUMN action     INT             NULL COMMENT '0 买 / 1 卖 / 2 起是余额类',
  ADD COLUMN volume_raw BIGINT          NULL COMMENT 'MT5 Volume 原值',
  ADD COLUMN profit_raw VARCHAR(64)     NULL COMMENT 'MT5 Profit 原文（余额类成交的金额）',
  ADD COLUMN comment    VARCHAR(64)     NULL COMMENT 'MT5 Comment（余额类成交认 CRM#单号）';

-- R-13-04 对账差异邮件：发提醒邮箱"对账差异"那一类（只读，归 SECURITY 只为不能改；收件人见 TemplateKey.recipients）
INSERT INTO notify_template (template_key, lang, version, subject, body, created_by_type, created_by_id, created_at) VALUES
  ('RECON_DIFF', 'zh', 1, '【对账差异】{day} {party}：一致 {match} 条、差异 {diff} 条', '{detail}\n请到后台 资金管理 › 对账差异 领取处理。', 'SYSTEM', NULL, UTC_TIMESTAMP(3)),
  ('RECON_DIFF', 'en', 1, '[Reconciliation] {day} {party}: {match} matched, {diff} differences', '{detail}\nClaim and handle them in the admin console under Funds › Reconciliation differences.', 'SYSTEM', NULL, UTC_TIMESTAMP(3));
