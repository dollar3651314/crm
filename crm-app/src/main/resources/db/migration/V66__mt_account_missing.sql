-- crm-mt5-sync-guard#1：账号同步发现"crm 有、MT5 没有"的账号时记下从什么时候起在 MT5 找不到（再出现时清空）。
-- 有值 = 门户、后台的余额、信用显示"未同步 / 取不到"，不再把旧快照当真；镜像里的余额、信用本身不动（R-08-02）。只加一列、可为空，不改已有数据。
ALTER TABLE mt_account ADD COLUMN missing_since DATETIME(3) NULL COMMENT '同步时在 MT5 找不到这个账号的起始时刻（UTC）；再出现时清空';
