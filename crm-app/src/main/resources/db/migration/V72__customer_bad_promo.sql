-- crm-proto-gap-2 新 13（Amos 2026-12-30："不应该提示给客户，而是在后台标注出来就好"）：
-- 注册时手填的推广码无效（格式不对 / 没有这个码 / IB 停用），客户那边照常注册、不提示（防探测哪些码有效）；
-- 后台记下客户填的原文和原因，客户列表能筛"填了无效推广码"、档案里看得到，要改归属用已有的"换上级"。
ALTER TABLE customer
  ADD COLUMN bad_promo_code VARCHAR(64) NULL COMMENT '注册时手填、但无效的推广码原文（去首尾空白，最多 64 字）；有效或没填为空',
  ADD COLUMN bad_promo_reason VARCHAR(16) NULL COMMENT '无效的原因：BAD_FORMAT 格式不对（全角、中间有空格等）/ NOT_FOUND 没有这个码 / IB_DISABLED IB 停用或被禁用';
