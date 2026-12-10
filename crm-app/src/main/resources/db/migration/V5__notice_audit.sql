-- 第 1 批 D3a：通知中心（员工站内信，说明书 32 的 TZ-1、TZ-7、TZ-8、TZ-9，流程 20 的 L23）+ 审计日志页（说明书 33 的 SJ-8，L12）。
-- 站内信、已读记录都只增（TZ-8"只增不删"）：运行账号只有 SELECT、INSERT（RuntimeGrants.APPEND_ONLY），另加拦改删触发器（第二道）。
-- 已读不改站内信那一行，另记一行"谁在什么时候读了哪条"（notice_read，主键防重复）。
-- staff_notice 故意不加到 staff 的外键：站内信在审批事务的最后写（锁顺序 … → 审批单 → 步骤 → 站内信），外键检查会给收件员工的行加共享锁，
-- 等于在审批单之后又锁员工行，和全局锁顺序（员工行在审批单之前）反向。收件人由写入方从员工表读出来（在职才写），不会是不存在的员工。
-- 邮件模板表（notify_template）在 D3b 的 V6 里加，不在这里。

CREATE TABLE staff_notice (
  id                 BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  recipient_staff_id BIGINT UNSIGNED NOT NULL COMMENT '收件员工（一人一行；TZ-7 禁用的员工写入时就跳过）',
  type               VARCHAR(16)     NOT NULL COMMENT '类型（原型 7 类）：APPROVAL 审批 / CUSTOMER 客户 / FUNDS 资金 / REBATE 返佣 / MT5 / SYSTEM 系统 / SECURITY 安全',
  event_code         VARCHAR(8)      NOT NULL COMMENT '说明书 32 的事件号，例如 E-39',
  params_json        JSON            NOT NULL COMMENT '文案参数（单号、类型名、结果、原因……）；前端按语言拼文案，不存 HTML',
  object_type        VARCHAR(32)     NULL COMMENT '点开跳到哪：approval……',
  object_id          VARCHAR(64)     NULL,
  source_key         VARCHAR(96)     NOT NULL COMMENT '同一事件同一人只一条，例如 E-39:approval:123:to:5',
  created_at         DATETIME(3)     NOT NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_staff_notice_source (source_key),
  KEY idx_staff_notice_to (recipient_staff_id, id),
  KEY idx_staff_notice_to_type (recipient_staff_id, type, id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = '员工站内信（通知中心 L23；只增不删）';

CREATE TABLE notice_read (
  staff_id  BIGINT UNSIGNED NOT NULL,
  notice_id BIGINT UNSIGNED NOT NULL,
  read_at   DATETIME(3)     NOT NULL,
  PRIMARY KEY (staff_id, notice_id),
  KEY idx_notice_read_notice (notice_id),
  CONSTRAINT fk_notice_read_staff FOREIGN KEY (staff_id) REFERENCES staff (id),
  CONSTRAINT fk_notice_read_notice FOREIGN KEY (notice_id) REFERENCES staff_notice (id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = '站内信已读记录（标已读、全部标已读只插入；只增不删）';

CREATE TRIGGER staff_notice_no_update BEFORE UPDATE ON staff_notice FOR EACH ROW
  SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'staff_notice is append-only';

CREATE TRIGGER staff_notice_no_delete BEFORE DELETE ON staff_notice FOR EACH ROW
  SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'staff_notice is append-only';

CREATE TRIGGER notice_read_no_update BEFORE UPDATE ON notice_read FOR EACH ROW
  SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'notice_read is append-only';

CREATE TRIGGER notice_read_no_delete BEFORE DELETE ON notice_read FOR EACH ROW
  SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'notice_read is append-only';

-- 审计日志页（L12）：默认按时间倒序翻页、按经办人筛。类别筛选用已有的 idx_audit_cat_at，对象筛选用 idx_audit_obj_at。
-- 只加索引，不动审计数据（审计表只许 CREATE TABLE / INSERT 的规则管的是改数据；建索引是 check-migrations 白名单里的 CREATE INDEX）。
CREATE INDEX idx_audit_at ON audit_log (at_utc);

CREATE INDEX idx_audit_actor_at ON audit_log (actor_type, actor_id, at_utc);
