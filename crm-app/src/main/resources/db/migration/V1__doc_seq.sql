-- 第一版迁移（第 0 批）：只有公共的单号计数表（技术方案 3.6）。业务表从第 1 批起按批次加。
-- 迁移规则（技术方案 13.2）：只加不删，不出现 DROP / RENAME 列，CI 的 scripts/check-migrations.mjs 检查。
CREATE TABLE doc_seq (
  type       VARCHAR(8)      NOT NULL COMMENT '类型码：DEP、WDR、W2M…（技术方案 3.6）',
  server_day DATE            NOT NULL COMMENT 'MT5 服务器日',
  last_seq   BIGINT UNSIGNED NOT NULL COMMENT '这一天这一类已经发到第几号',
  PRIMARY KEY (type, server_day)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = '单号计数';
