-- 第 5 批 B5-9 业绩（任务书 -7 B5-9；说明书 R-12-09～R-12-12；技术方案 7.7）。V42 是 B5-6、V43 是团队，取 V44。

-- 业绩日快照：一个销售、一个团队、一个服务器日一行（R-12-10、技术方案 P22）。由 perf_event 按 (销售, 团队, 服务器日) 汇总后 upsert，
-- 晚到的事件只重算受影响的那几行；"今天截至此刻"不读这张表，直接查 perf_event。
-- 待分配池的事件（客户当时没有销售）记 sales_id = 0；销售当时没有团队记 team_id = 0（唯一键里不能有 NULL）。
CREATE TABLE perf_daily (
  id             BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  sales_id       BIGINT UNSIGNED NOT NULL COMMENT '事件时刻的销售（0 = 待分配池）',
  team_id        BIGINT UNSIGNED NOT NULL COMMENT '事件时刻销售所在的团队（0 = 没有团队）',
  server_day     DATE            NOT NULL,
  deposit        DECIMAL(18,2)   NOT NULL COMMENT '入金合计（含冲正的负数）',
  withdraw       DECIMAL(18,2)   NOT NULL COMMENT '出金合计（已完成那一刻，正数）',
  net_deposit    DECIMAL(18,2)   NOT NULL COMMENT '净入金 = 入金 − 出金',
  lots           DECIMAL(18,2)   NOT NULL COMMENT '平仓手数（计佣量原值 ÷ 10,000）',
  new_accounts   INT             NOT NULL COMMENT '新开户数（这辈子第一个真实账号）',
  first_deposits INT             NOT NULL COMMENT '首次入金人数（参考；冲正记负）',
  event_count    INT             NOT NULL COMMENT '汇总了几条事件',
  computed_at    DATETIME(3)     NOT NULL COMMENT '最近一次汇总的时刻',
  created_at     DATETIME(3)     NOT NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_perf_daily (sales_id, team_id, server_day),
  KEY idx_perf_daily_day (server_day, team_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = '业绩日快照（7.7）';

-- 事件按团队查（主管看本团队"今天截至此刻"）
ALTER TABLE perf_event ADD KEY idx_perf_event_team_day (team_id, server_day);

-- IB 的对接销售（R-12-06、R-12-11）：成为 IB 时记下客户档案上的销售；之后换客户的销售不改它，只在离职交接时一起换。
-- 空 = 这一列加上之前就有的 IB，按 IB 本人客户档案上的销售算（要产品定的点，见 PR）。
ALTER TABLE ib_node ADD COLUMN liaison_sales_id BIGINT UNSIGNED NULL COMMENT '对接销售（空 = 按 IB 本人客户档案上的销售）',
  ADD KEY idx_ib_node_liaison (liaison_sales_id);
