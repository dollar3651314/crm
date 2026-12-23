-- 第 7 批 B7-7（R-05-02、AC-05-53）：改邮箱后 24 小时内不能出金。
-- 改邮箱功能本身本批不做（第 7 批 Q6 A，进需求池）；这一列先由以后的改邮箱功能写，提交出金时读。空 = 没改过。
ALTER TABLE customer
  ADD COLUMN email_changed_at DATETIME(3) NULL COMMENT '最近一次改邮箱的时刻（UTC）；空 = 没改过。改邮箱后 withdraw.email-change-hold-hours 小时内不能出金';

-- 时长（小时）超管在出金设置里改，默认 24（D-Q12）
INSERT INTO sys_param (param_key, param_value, updated_at, updated_by) VALUES
  ('withdraw.email-change-hold-hours', '24', UTC_TIMESTAMP(3), NULL);
