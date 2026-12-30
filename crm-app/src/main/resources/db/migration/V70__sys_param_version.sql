-- crm-sysparam-fix#1（测试经理全面回归 R4，#225 系统参数）：两个人同时改同一个系统参数，后保存的悄悄盖掉前一个，两条审计的"改前"都写成同一个旧值。
-- 加版本号做乐观锁：读的时候带回 version，保存时 UPDATE … WHERE version = 读到的值，改不到回 409"已被别人改过，请刷新"。
-- 已有的行（和以后所有插入）从 1 开始，0 留给"还没有这一行"；SysParams.set 每写一次加 1。
ALTER TABLE sys_param ADD COLUMN version BIGINT UNSIGNED NOT NULL DEFAULT 1 COMMENT '版本号：每写一次加 1，后台系统参数页保存时比对（crm-sysparam-fix#1）';
