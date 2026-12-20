-- 第 5 批 B5-1 方案与链路额度（任务书 -3 B5-1；技术方案 03-数据模型-3.md 3.11、06-返佣引擎-1.md 6.6 / 6.6a、06-返佣引擎-3.md 6.8）。
-- 第 5 批 Amos 2026-12-20 改由我方做；迁移号 V35（原预留给外包 B5-1，同一 PR 删掉预留）。
--
-- 版本的内容（格子上限、链上每人每格额度、人员快照）分两处：
--   草稿 / 待复核时在版本行的 content_json（可以改、退回后接着改）；
--   复核通过那一刻写进 plan_rule、chain_quota_member、chain_quota（只增表：append-only.json + 拦改删触发器，生效后只读）。
-- 版本行本身（状态、生效时刻）和时间段（ib_plan_binding、ib_parent_log）要改状态 / 关段，不能整表只增：
--   check-migrations 只许"无条件 SIGNAL"的触发器，带条件的"生效后只读"触发器写不进来，见 PR 说明"需要定的"。

-- IB 当前方案（冗余给列表用，算佣不读它；3.11 第 19 行）
ALTER TABLE ib_node ADD COLUMN plan_id BIGINT UNSIGNED NULL COMMENT '当前方案（冗余给列表用，算佣读 ib_plan_binding）';
ALTER TABLE ib_node ADD INDEX idx_ib_node_plan (plan_id);

-- MT5 删掉的品种标"已删除"（R-08-09；同步本轮没出现的标上，再出现时清掉）
ALTER TABLE mt_symbol ADD COLUMN deleted_at DATETIME(3) NULL COMMENT 'MT5 里已删除（同步本轮没出现）的时刻；空 = 在用';

CREATE TABLE rebate_plan (
  id         BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  name       VARCHAR(64)     NOT NULL,
  status     VARCHAR(16)     NOT NULL COMMENT 'DRAFT 还没有生效过的版本 / ACTIVE 有生效中的版本',
  created_by BIGINT UNSIGNED NOT NULL,
  created_at DATETIME(3)     NOT NULL,
  updated_at DATETIME(3)     NOT NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_rebate_plan_name (name)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = '返佣方案（说明书 09；版本见 plan_version）';

CREATE TABLE plan_version (
  id                     BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  plan_id                BIGINT UNSIGNED NOT NULL,
  version_no             INT UNSIGNED    NOT NULL,
  status                 VARCHAR(16)     NOT NULL COMMENT 'DRAFT 草稿 / PENDING 待复核 / ACTIVE 生效中 / SUPERSEDED 已取代',
  content_json           JSON            NOT NULL COMMENT '格子上限：[{group, symbolGroup, symbol, cap}]；生效后另写进 plan_rule',
  reason                 VARCHAR(500)    NULL,
  approval_type          VARCHAR(16)     NULL COMMENT '待复核时所在审批单的类型（RB_PLAN / RB_APPLY）',
  approval_no            VARCHAR(24)     NULL COMMENT '待复核 / 生效时所在的审批单号',
  effective_from_mt5_utc DATETIME        NULL COMMENT '生效时刻（MT5 时钟 UTC 到秒，EffectiveTime.forReview）',
  effective_from_server  DATETIME        NULL,
  effective_from_offset  TINYINT         NULL,
  effective_to_mt5_utc   DATETIME        NULL COMMENT '被下一个版本取代的时刻（左闭右开）',
  created_by             BIGINT UNSIGNED NOT NULL,
  created_at             DATETIME(3)     NOT NULL,
  updated_at             DATETIME(3)     NOT NULL,
  pending_plan_id        BIGINT UNSIGNED AS (CASE WHEN status = 'PENDING' THEN plan_id END) STORED COMMENT '同一方案同时只能一个待复核版本（R-09-04，6.8 生成列唯一键兜底）',
  PRIMARY KEY (id),
  UNIQUE KEY uk_plan_version_no (plan_id, version_no),
  UNIQUE KEY uk_plan_version_pending (pending_plan_id),
  KEY idx_plan_version_effective (plan_id, effective_from_mt5_utc),
  KEY idx_plan_version_approval (approval_no),
  CONSTRAINT fk_plan_version_plan FOREIGN KEY (plan_id) REFERENCES rebate_plan (id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = '方案版本（草稿 → 待复核 → 生效中 → 已取代）';

CREATE TABLE plan_rule (
  id              BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  plan_version_id BIGINT UNSIGNED NOT NULL,
  group_name      VARCHAR(64)     NOT NULL COMMENT '用户组',
  symbol_group    VARCHAR(128)    NOT NULL DEFAULT '' COMMENT '产品组（品种路径去掉品种本身）；单个产品覆盖时为空串',
  symbol          VARCHAR(32)     NOT NULL DEFAULT '' COMMENT '单个产品；按产品组时为空串',
  cap_per_lot     DECIMAL(18,2)   NOT NULL COMMENT '上限（USD / 手）',
  PRIMARY KEY (id),
  UNIQUE KEY uk_plan_rule (plan_version_id, group_name, symbol_group, symbol),
  CONSTRAINT fk_plan_rule_version FOREIGN KEY (plan_version_id) REFERENCES plan_version (id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = '生效版本的格子上限（复核通过时写，只增）';

CREATE TRIGGER plan_rule_no_update BEFORE UPDATE ON plan_rule FOR EACH ROW
  SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'plan_rule is append-only';

CREATE TRIGGER plan_rule_no_delete BEFORE DELETE ON plan_rule FOR EACH ROW
  SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'plan_rule is append-only';

CREATE TABLE chain_quota_version (
  id                     BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  bottom_ib_id           BIGINT UNSIGNED NOT NULL COMMENT '链底 IB（链的编号 = 链底 IB 的编号，契约 H 的 chainId）',
  version_no             INT UNSIGNED    NOT NULL,
  status                 VARCHAR(16)     NOT NULL COMMENT 'DRAFT / PENDING / ACTIVE / SUPERSEDED',
  origin                 VARCHAR(16)     NOT NULL COMMENT 'QUOTA 改链路额度 / PLAN 方案调低上限一起改 / APPLY 应用到 IB、更换方案',
  plan_id                BIGINT UNSIGNED NOT NULL COMMENT '按哪个方案的上限填的',
  content_json           JSON            NOT NULL COMMENT '{members:[顶级 → 链底], rates:[{group, symbolGroup, symbol, ib, rate}]}；生效后另写进 chain_quota_member、chain_quota',
  reason                 VARCHAR(500)    NULL,
  approval_type          VARCHAR(16)     NULL,
  approval_no            VARCHAR(24)     NULL,
  effective_from_mt5_utc DATETIME        NULL,
  effective_from_server  DATETIME        NULL,
  effective_from_offset  TINYINT         NULL,
  effective_to_mt5_utc   DATETIME        NULL,
  created_by             BIGINT UNSIGNED NOT NULL,
  created_at             DATETIME(3)     NOT NULL,
  updated_at             DATETIME(3)     NOT NULL,
  pending_bottom_ib_id   BIGINT UNSIGNED AS (CASE WHEN status = 'PENDING' THEN bottom_ib_id END) STORED COMMENT '同一条链同时只能一个待复核版本',
  PRIMARY KEY (id),
  UNIQUE KEY uk_chain_quota_version_no (bottom_ib_id, version_no),
  UNIQUE KEY uk_chain_quota_version_pending (pending_bottom_ib_id),
  KEY idx_chain_quota_version_effective (bottom_ib_id, effective_from_mt5_utc),
  KEY idx_chain_quota_version_approval (approval_no),
  CONSTRAINT fk_chain_quota_version_bottom FOREIGN KEY (bottom_ib_id) REFERENCES ib_node (id),
  CONSTRAINT fk_chain_quota_version_plan FOREIGN KEY (plan_id) REFERENCES rebate_plan (id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = '链路额度版本（以链底 IB 为准）';

CREATE TABLE chain_quota_member (
  id               BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  chain_version_id BIGINT UNSIGNED NOT NULL,
  ib_id            BIGINT UNSIGNED NOT NULL,
  layer            TINYINT UNSIGNED NOT NULL COMMENT '第几层（顶级 = 1）',
  PRIMARY KEY (id),
  UNIQUE KEY uk_chain_quota_member (chain_version_id, layer),
  KEY idx_chain_quota_member_ib (ib_id),
  CONSTRAINT fk_chain_quota_member_version FOREIGN KEY (chain_version_id) REFERENCES chain_quota_version (id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = '链上人员快照（复核通过那一刻，只增）';

CREATE TRIGGER chain_quota_member_no_update BEFORE UPDATE ON chain_quota_member FOR EACH ROW
  SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'chain_quota_member is append-only';

CREATE TRIGGER chain_quota_member_no_delete BEFORE DELETE ON chain_quota_member FOR EACH ROW
  SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'chain_quota_member is append-only';

CREATE TABLE chain_quota (
  id               BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  chain_version_id BIGINT UNSIGNED NOT NULL,
  group_name       VARCHAR(64)     NOT NULL,
  symbol_group     VARCHAR(128)    NOT NULL DEFAULT '',
  symbol           VARCHAR(32)     NOT NULL DEFAULT '',
  ib_id            BIGINT UNSIGNED NOT NULL,
  rate_per_lot     DECIMAL(18,2)   NOT NULL COMMENT '每人每手 USD（可以是 0）',
  PRIMARY KEY (id),
  UNIQUE KEY uk_chain_quota (chain_version_id, group_name, symbol_group, symbol, ib_id),
  CONSTRAINT fk_chain_quota_version FOREIGN KEY (chain_version_id) REFERENCES chain_quota_version (id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = '生效链路额度：每格每人每手（复核通过时写，只增；一格整行留空 = 没填）';

CREATE TRIGGER chain_quota_no_update BEFORE UPDATE ON chain_quota FOR EACH ROW
  SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'chain_quota is append-only';

CREATE TRIGGER chain_quota_no_delete BEFORE DELETE ON chain_quota FOR EACH ROW
  SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'chain_quota is append-only';

CREATE TABLE ib_plan_binding (
  id                     BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  ib_id                  BIGINT UNSIGNED NOT NULL,
  plan_id                BIGINT UNSIGNED NOT NULL,
  effective_from_mt5_utc DATETIME        NOT NULL,
  effective_from_server  DATETIME        NOT NULL,
  effective_from_offset  TINYINT         NOT NULL,
  effective_to_mt5_utc   DATETIME        NULL COMMENT '空 = 生效中（左闭右开）',
  source                 VARCHAR(40)     NOT NULL COMMENT '产生这一段的单号（应用到 IB / 更换方案的审批单号）',
  created_at             DATETIME(3)     NOT NULL,
  PRIMARY KEY (id),
  KEY idx_ib_plan_binding_ib (ib_id, effective_from_mt5_utc),
  KEY idx_ib_plan_binding_plan (plan_id, effective_to_mt5_utc),
  CONSTRAINT fk_ib_plan_binding_ib FOREIGN KEY (ib_id) REFERENCES ib_node (id),
  CONSTRAINT fk_ib_plan_binding_plan FOREIGN KEY (plan_id) REFERENCES rebate_plan (id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = 'IB 方案绑定段（产品审查 🔴2；算佣按成交时刻所在的段）';

CREATE TABLE ib_parent_log (
  id                     BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  ib_id                  BIGINT UNSIGNED NOT NULL,
  parent_ib_id           BIGINT UNSIGNED NULL COMMENT '空 = 顶级',
  effective_from_mt5_utc DATETIME        NULL COMMENT '空 = 第一段（不设起点，T-13）',
  effective_from_server  DATETIME        NULL,
  effective_from_offset  TINYINT         NULL,
  effective_to_mt5_utc   DATETIME        NULL,
  source                 VARCHAR(40)     NOT NULL,
  created_at             DATETIME(3)     NOT NULL,
  PRIMARY KEY (id),
  KEY idx_ib_parent_log_ib (ib_id, effective_from_mt5_utc),
  CONSTRAINT fk_ib_parent_log_ib FOREIGN KEY (ib_id) REFERENCES ib_node (id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = 'IB 上级段（换上级 / 改上级在 B5-7 写；这里只回填第一段）';

-- 用现在的 ib_node.parent_ib_id 回填第一段（不设起点，任务书 -3 B5-1）
INSERT INTO ib_parent_log (ib_id, parent_ib_id, effective_from_mt5_utc, effective_to_mt5_utc, source, created_at)
  SELECT id, parent_ib_id, NULL, NULL, 'BACKFILL_V35', created_at FROM ib_node;

CREATE TABLE review_scope (
  id          BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  order_type  VARCHAR(32)     NOT NULL COMMENT '单类型（审批类型码等）',
  order_no    VARCHAR(64)     NOT NULL COMMENT '单号',
  kind        VARCHAR(24)     NOT NULL COMMENT '契约 H 的 Kind：CHAIN_QUOTA / PLAN_CHANGE / PLAN_LOWER_CAP / IB_MOVE / IB_APPLY_CLAIMED',
  role        VARCHAR(16)     NOT NULL COMMENT 'IB 子树或链的成员 / CHAIN 链 / PLAN 方案（一行只填一种编号）',
  ib_id       BIGINT UNSIGNED NULL,
  chain_id    BIGINT UNSIGNED NULL COMMENT '按链登记时填（链底 IB 编号）',
  plan_id     BIGINT UNSIGNED NULL COMMENT '按方案登记时填（Amos 12-20 定：A）',
  status      VARCHAR(10)     NOT NULL COMMENT 'ACTIVE 在审 / RELEASED 已释放',
  created_at  DATETIME(3)     NOT NULL,
  released_at DATETIME(3)     NULL,
  PRIMARY KEY (id),
  KEY idx_review_scope_ib (ib_id, status),
  KEY idx_review_scope_chain (chain_id, status),
  KEY idx_review_scope_plan (plan_id, status),
  KEY idx_review_scope_order (order_type, order_no, status)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = '在审互斥登记（6.6a；只改状态不删，3.1a）';

-- 三种复核（Amos 12-20 定：A）：审核权限 FY-04，时限 1440 分钟
INSERT INTO approval_type (type, name_zh, name_en, review_perm, deadline_minutes, test_only, enabled) VALUES
  ('RB_PLAN', '方案版本复核', 'Rebate plan review', 'FY-04', 1440, 0, 1),
  ('RB_QUOTA', '链路额度复核', 'Chain quota review', 'FY-04', 1440, 0, 1),
  ('RB_APPLY', '应用方案到 IB / 更换方案', 'Apply / change rebate plan', 'FY-04', 1440, 0, 1);
