-- 第 4 批 B4-1：出金主路径（说明书 05、流程 ⑤/⑯、技术方案 5.5）。
-- 审批类型：出金审批（单人，SP-05，24 小时）。
INSERT INTO approval_type (type, name_zh, name_en, review_perm, deadline_minutes, test_only, enabled) VALUES
  ('WITHDRAW', '出金审批', 'Withdrawal approval', 'SP-05', 1440, 0, 1);

-- 付款地址写一次不改：服务层已经核对，这里再加一道数据库兜底（运行账号只能改状态 / 付款编号，不能改收款地址）。
-- 用 SET 而不是 SIGNAL：Flyway 的 SQL 迁移不认 DELIMITER，单条 CREATE TRIGGER 里不能写 IF ... THEN。
CREATE TRIGGER fund_tx_withdraw_address_no_update BEFORE UPDATE ON fund_tx FOR EACH ROW
  SET NEW.to_address = IF(OLD.type = 'WITHDRAW' AND OLD.to_address IS NOT NULL, OLD.to_address, NEW.to_address);

-- 出金回调 / 每 5 分钟查询按付款编号找单。
ALTER TABLE fund_tx ADD KEY idx_fund_tx_payout (payout_no);
