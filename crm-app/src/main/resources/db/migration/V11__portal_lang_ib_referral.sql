-- 第 2 批 B1（PR-③ 方案第 4 版 6.2 的 G6、G12）。
-- ① 门户语言（R-01-09：记注册时的门户语言；客户切换语言时改写）。只记 zh / en，NULL = 没记（B1 之前注册的客户）。
ALTER TABLE customer ADD COLUMN portal_lang VARCHAR(8) NULL COMMENT '门户语言 zh / en；注册时记、切换语言时改；NULL = 没记（B1 之前注册的）';

-- ② IB 新客户通知不再带客户号（C162），改成打码名：插一个新模板键（M3 第三个窄口子：只许插新键，不许改旧行；Amos 2026-12-11 裁决）。
-- 旧键 CUST_IB_NEW_CUSTOMER 的种子留在 V9（迁移不许改旧行），B1 起代码不再发送它。
INSERT INTO notify_template (template_key, lang, version, subject, body, created_by_type, created_by_id, created_at) VALUES
  ('CUST_IB_NEW_REFERRAL', 'zh', 1, '【crm】你的推广链接带来一位新客户', '新客户 {maskedName} 通过你的推广链接注册，可以在 IB 门户查看。推广码：{promoCode}。', 'SYSTEM', NULL, UTC_TIMESTAMP(3)),
  ('CUST_IB_NEW_REFERRAL', 'en', 1, 'You have a new referral', 'A new customer {maskedName} signed up through your promotion link. View it in the IB portal. Promo code: {promoCode}.', 'SYSTEM', NULL, UTC_TIMESTAMP(3));
