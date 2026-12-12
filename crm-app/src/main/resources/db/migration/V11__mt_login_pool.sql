-- B2-1（技术方案 4.3：开户登录号池）。
-- 号段固定 8,000,000–8,999,999（1,000,000 个号）；取号用 SELECT ... FOR UPDATE SKIP LOCKED，行级并发不重复（tradeacct.LoginPoolRepo）。
-- 状态：FREE 空闲 / RESERVED 已预留（事务里先占住）/ SENT 已发给 MT5（预留事务提交后）/ USED 已用 / VOID 作废 / UNKNOWN 不明待人工。
-- 作废号仍留在池里（同步名单里还要核对存在性），不物理删除；剩余量告警阈值在服务层判断。

CREATE TABLE mt_login_pool (
  login           BIGINT UNSIGNED NOT NULL COMMENT 'MT5 登录号，号段 8000000–8999999',
  status          VARCHAR(16)     NOT NULL COMMENT 'FREE / RESERVED / SENT / USED / VOID / UNKNOWN',
  reserved_at     DATETIME(3)     NULL COMMENT 'RESERVED 时刻（同事务取号写入）',
  sent_at         DATETIME(3)     NULL COMMENT 'SENT 时刻：调 MT5 user/add 前的预留事务提交后',
  used_at         DATETIME(3)     NULL COMMENT 'USED 时刻：MT5 确认建号成功',
  void_reason     VARCHAR(64)     NULL COMMENT 'VOID / UNKNOWN 的原因（明确拒绝码或不明来源）',
  opened_order_id BIGINT UNSIGNED NULL COMMENT '对应开户单（V13 建表后补关联；本批先留列）',
  updated_at      DATETIME(3)     NOT NULL,
  PRIMARY KEY (login),
  KEY idx_mt_login_pool_status (status, login)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = 'MT5 开户登录号池（4.3；只改状态不删号）';

-- 种满 1,000,000 个号：两个 1000 行的派生递归集交叉成 100 万行；不用 SET SESSION（迁移脚本只允许建表/索引/INSERT）。
INSERT INTO mt_login_pool (login, status, updated_at)
SELECT 8000000 + a.n * 1000 + b.n, 'FREE', CURRENT_TIMESTAMP(3)
FROM (
  WITH RECURSIVE seq(n) AS (SELECT 0 UNION ALL SELECT n + 1 FROM seq WHERE n < 999)
  SELECT n FROM seq
) a
JOIN (
  WITH RECURSIVE seq(n) AS (SELECT 0 UNION ALL SELECT n + 1 FROM seq WHERE n < 999)
  SELECT n FROM seq
) b;
