-- crm-batch-b#1（遗留客户与门户 3，主会话 01-01 定：这次只记设备）：客户登录记录加"设备"列——门户登录时按 User-Agent 认出的"浏览器 / 系统"（例如 Chrome / Windows），
-- 不存 User-Agent 原文。之前的记录是空（后台显示"—"）。"国家 / 地区"这次不加（Amos 01-01 定：接了 CDN 再用 CDN 给的地区，不花钱）。
-- 迁移号接在 V78（#333 的 RESTORE_PENDING 模板种子）、V79（#338）后面：这两个要先合。
ALTER TABLE customer_login_log ADD COLUMN device VARCHAR(64) NULL COMMENT '登录时的浏览器 / 系统（按 User-Agent 认，不存原文）' AFTER ip;
