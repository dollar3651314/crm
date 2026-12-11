-- 第 1 批 D3b（PR #19 运维安全审查 🟡1）：XT-06"通知模板"标 ★。
-- 改模板能改员工收到的安全邮件，审计本来就记高危；权限点也标 ★ 以后，只有超管能把 XT-06 分给角色（R-31-07，RoleService 403 HIGH_RISK_PERM）。
-- 说明书 31 的权限点表由产品同步改（XT-06 加 ★）。代码里的 Perms 同一个提交改成 true，PermissionCatalogCheck 启动时核对两边一致。
-- 2026-12-11 Amos 同意（回复"都按默认"）：check-migrations 为此开了一个窄口子，只认
--   UPDATE permission SET high_risk = 0|1 WHERE code = '字面量'（单列、单个编号、没有别的条件）。
-- 已经拿到 XT-06 的角色不受影响（现在只有超管有）；以后非超管改角色时动不了它。
UPDATE permission SET high_risk = 1 WHERE code = 'XT-06';
