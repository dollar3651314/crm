-- 第 6 批 B6-11b：客户档案的备注（KH-10）和停用出金地址（KH-07★）。说明书 31、36 的 MG-2；流程 20 客户档案；原型 内部后台.html 备注、银行和钱包地址两块。
-- 禁用 / 解禁客户（KH-12★）不加列：customer.status 已有 DISABLED；解禁按 kyc_verified_at 回"正常"或"已注册"（V9 建表时的约定）。

CREATE TABLE customer_note (
  id          BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  customer_id BIGINT UNSIGNED NOT NULL,
  staff_id    BIGINT UNSIGNED NOT NULL COMMENT '写备注的员工',
  staff_name  VARCHAR(64)     NOT NULL COMMENT '写的时候的名字（员工改名不影响已写的备注）',
  content     VARCHAR(500)    NOT NULL,
  created_at  DATETIME(3)     NOT NULL,
  PRIMARY KEY (id),
  KEY idx_customer_note (customer_id, created_at, id),
  CONSTRAINT fk_customer_note_customer FOREIGN KEY (customer_id) REFERENCES customer (id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = '客户内部备注（客户看不到；只追加，程序里没有改和删，照 customer_follow_up）';

-- 只增（#144 审查 🟡2，进 db/append-only.json）：运行账号只有 SELECT、INSERT；就算有权限的账号改删，触发器也拒
CREATE TRIGGER customer_note_no_update BEFORE UPDATE ON customer_note FOR EACH ROW
  SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'customer_note is append-only';

CREATE TRIGGER customer_note_no_delete BEFORE DELETE ON customer_note FOR EACH ROW
  SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'customer_note is append-only';

CREATE TABLE withdraw_address_block (
  id          BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  customer_id BIGINT UNSIGNED NOT NULL,
  chain       VARCHAR(16)     NOT NULL COMMENT '链：和 fund_tx.to_chain 一样',
  address     VARCHAR(128)    NOT NULL COMMENT '和 fund_tx.to_address 原样比较',
  reason      VARCHAR(500)    NOT NULL,
  staff_id    BIGINT UNSIGNED NOT NULL,
  created_at  DATETIME(3)     NOT NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_withdraw_address_block (customer_id, chain, address),
  CONSTRAINT fk_withdraw_address_block_customer FOREIGN KEY (customer_id) REFERENCES customer (id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = '停用的出金地址（KH-07★）：客户不能再往这个地址出金，在途的不受影响；1.0 只停用、不恢复（原型没有恢复）';

-- E-51 出金地址被停用（说明书 32，agents main 0a9adf0（#379））：站内信 + 邮件；地址前 6 后 4；不带停用原因；客户已禁用不发（TZ-7）。
-- 正文照说明书原文，去掉最后一句"如果不是你要求的，请联系客服"——客户邮件统一加固定结尾"这不是你本人的操作？请马上联系客服。"（TemplateKey），意思相同；主题说明书没写，照同类出金邮件的写法（【crm】前缀）。
INSERT INTO notify_template (template_key, lang, version, subject, body, created_by_type, created_by_id, created_at) VALUES
  ('CUST_WITHDRAW_ADDRESS_DISABLED', 'zh', 1, '【crm】出金地址已停用', '你的 {chain} 出金地址 {addressMasked} 已被停用，之后不能再出金到这个地址；在途的出金不受影响。', 'SYSTEM', NULL, UTC_TIMESTAMP(3)),
  ('CUST_WITHDRAW_ADDRESS_DISABLED', 'en', 1, 'Withdrawal address disabled', 'Your {chain} withdrawal address {addressMasked} has been disabled. You can no longer withdraw to it; withdrawals already in progress are not affected.', 'SYSTEM', NULL, UTC_TIMESTAMP(3));
