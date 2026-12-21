-- 第 5 批 B5-5 算佣边界：组变更段、未配返佣提醒、夏令时分遍、跳过·数据不完整（任务书 -5 B5-5；技术方案 4.5、4.9、6.4、6.7、10.4）。
-- V36～V39 已占用，B5-4 用 V40，本块取 V41。

-- 组变更段"只能一段"（组同步和账号同步同时发现同一次改组 → 只一段）：一个登录号同时只许有一段没结束的段（生成列唯一键兜底，同 plan_version.pending_plan_id）
ALTER TABLE account_group_log
  ADD COLUMN open_login BIGINT UNSIGNED AS (CASE WHEN effective_to_mt5_utc IS NULL THEN login END) STORED COMMENT '没结束的段 = login，否则空（唯一键：同一账号只一段当前段）';
CREATE UNIQUE INDEX uk_account_group_log_open ON account_group_log (open_login);

-- B183：V38 只给那时已有的账号回填了第一段；之后开的账号没有组段，算佣按"当前组"算，和老账号口径不一样。
-- 给还没有任何组段的账号补第一段（不设起点，T-13；组 = 现在快照里的组，因为在这之前没发现过改组）
INSERT INTO account_group_log (login, old_group, new_group, effective_from_mt5_utc, effective_to_mt5_utc, discovered_at_utc, mt5_changed_at)
  SELECT a.login, NULL, a.group_name, NULL, NULL, NULL, NULL FROM mt_account a
  WHERE a.group_name IS NOT NULL AND a.group_name <> '' AND NOT EXISTS (SELECT 1 FROM account_group_log g WHERE g.login = a.login);

-- 提醒"同一件事只一条"（未配返佣：同一"链 × 格子"只一条，6.4 第 7 步；新组、移进没配返佣的组、数据不完整同理）：
-- open_key 是这件事的键，还开着（OPEN）时唯一；处理 / 确认无需处理之后同一件事再出现可以再提醒
ALTER TABLE mt_alert
  ADD COLUMN open_key VARCHAR(160) NULL COMMENT '同一件事的键（例如 CELL:链底:链路额度版本:组:产品组:产品）；空 = 不去重（老的余额、杠杆、组变更提醒）',
  ADD COLUMN open_key_u VARCHAR(160) AS (CASE WHEN status = 'OPEN' THEN open_key END) STORED COMMENT '还开着的才参与唯一键';
CREATE UNIQUE INDEX uk_mt_alert_open_key ON mt_alert (open_key_u);

-- 夏令时分遍（10.4 第 5 条）：入库时一起写，不事后回填。空 = 不在夏令时结束那一小时
ALTER TABLE deal_copy
  ADD COLUMN pass_basis VARCHAR(16) NULL COMMENT '重复那一小时的成交怎么判第几遍：BEFORE_SWITCH 切换前读数（第一遍）/ U2_FUTURE 第二遍的解释在读数之后（第一遍）/ AFTER_READING 晚于读数（确定第二遍）/ PRESUMED 推定第二遍';

-- 同一个 stream 每次成功返回"整个重复小时"的查询读数 R′（判"确定第二遍"用：之前有 R′ ≥ u1 + L 的整小时查询没返回这笔 → 确定）
CREATE TABLE dst_hour_query (
  id              BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  stream          VARCHAR(16)     NOT NULL,
  server_day      DATE            NOT NULL COMMENT '夏令时结束那天（服务器日）',
  reading_mt5_utc DATETIME        NOT NULL COMMENT '这次查询后 /api/time/server 的读数（UTC）',
  created_at      DATETIME(3)     NOT NULL,
  PRIMARY KEY (id),
  KEY idx_dst_hour_query (stream, server_day, reading_mt5_utc)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = '夏令时结束那一小时的整小时查询读数（10.4 第 5 条）';

-- 返佣相关提醒的邮件（未配返佣、新组没配返佣、移进没配返佣的组、数据不完整、分遍推定）：发给提醒邮箱"未配返佣的成交"那一类，
-- 同一类 1 小时内只发一封（4.9、6.4 第 7 步）。只读（归 SECURITY 只为不能改），变量同 CLOCK_ALERT
INSERT INTO notify_template (template_key, lang, version, subject, body, created_by_type, created_by_id, created_at) VALUES
  ('REBATE_ALERT', 'zh', 1, '【{level}提醒】{what}', '{detail}\n请到后台 MT5 › 提醒处理；一小时内同一类只发这一封。', 'SYSTEM', NULL, UTC_TIMESTAMP(3)),
  ('REBATE_ALERT', 'en', 1, '[{level} alert] {what}', '{detail}\nHandle it in the admin console under MT5 › Alerts. Only one email per hour is sent for this kind of alert.', 'SYSTEM', NULL, UTC_TIMESTAMP(3));
