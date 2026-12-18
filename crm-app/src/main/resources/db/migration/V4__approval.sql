-- 第 1 批 D2：审批中心（说明书 16；流程 ⑯；技术方案 8.4、8.5，03-数据模型-5）。
-- 审批单只改状态、不删（30 的 D-4）；通过 / 驳回各写一条审批步骤（只增，运行账号只有 SELECT、INSERT）；挂起原因可以有多个。
-- 截止时间 = 生成时刻 + 这种类型的时限（默认 24 小时）；"标橙 / 标红 / 已超时"在查询时按服务器时钟算，不存。
-- 领取锁定 30 分钟在配置项 crm.approval.claim-minutes（第 1 批不做编辑界面，Amos 12-10 定）。
-- 类型配置表：本批只有 TEST（测试类型，test_only = 1：生产不注册处理器、建单直接拒，ProductionGuard 另查一遍）。
-- 以后各批的类型（KYC、出金……）在自己的迁移里往 approval_type 插一行，再写一个类型处理器（ApprovalTypeHandler）。

CREATE TABLE approval_type (
  type             VARCHAR(16)  NOT NULL COMMENT '类型码：TEST 测试；以后 KYC、WDR 出金……',
  name_zh          VARCHAR(64)  NOT NULL,
  name_en          VARCHAR(64)  NOT NULL,
  review_perm      VARCHAR(8)   NOT NULL COMMENT '审这种单要的权限点（说明书 31 的 SP-xx、FY-04、IB-03、ZJ-08）；另外都要 SP-01',
  deadline_minutes INT UNSIGNED NOT NULL COMMENT '时限（分钟，默认 1440 = 24 小时，R-16-04）；截止时间 = 生成时刻 + 时限',
  test_only        TINYINT(1)   NOT NULL DEFAULT 0 COMMENT '1 = 只在测试环境（生产拒绝建单，启动检查也拦）',
  enabled          TINYINT(1)   NOT NULL DEFAULT 1,
  PRIMARY KEY (type),
  CONSTRAINT fk_approval_type_perm FOREIGN KEY (review_perm) REFERENCES permission (code)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = '审批类型（R-16-04 的时限、各类型的审核权限点）';

INSERT INTO approval_type (type, name_zh, name_en, review_perm, deadline_minutes, test_only, enabled) VALUES
  ('TEST', '测试审批', 'Test approval', 'SP-01', 1440, 1, 1);

CREATE TABLE approval (
  id              BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  approval_no     VARCHAR(24)     NOT NULL COMMENT '单号 APR-服务器日-序号（技术方案 3.6）',
  type            VARCHAR(16)     NOT NULL,
  ref_id          VARCHAR(64)     NOT NULL COMMENT '关联对象（出金单号、客户号……；测试类型是单号本身）',
  summary         VARCHAR(255)    NOT NULL COMMENT '列表"审什么"一栏',
  payload_json    JSON            NULL COMMENT '类型自己的数据（测试类型：通过时原流程是否不过）',
  initiator_type  VARCHAR(16)     NOT NULL COMMENT 'STAFF 员工 / CUSTOMER 客户 / SYSTEM 系统',
  initiator_id    BIGINT UNSIGNED NULL COMMENT '员工号或客户号（系统发起为空）',
  initiator_name  VARCHAR(64)     NOT NULL,
  status          VARCHAR(16)     NOT NULL COMMENT 'PENDING 待领取 / CLAIMED 审核中 / SUSPENDED 已挂起 / APPROVED 已通过 / REJECTED 已驳回 / WITHDRAWN 已撤回',
  claimed_by      BIGINT UNSIGNED NULL COMMENT '领取人（审核中才有）',
  claimed_by_name VARCHAR(64)     NULL,
  claimed_at      DATETIME(3)     NULL COMMENT '领取时刻：这一刻 + 30 分钟之前（不含）有效',
  deadline_at_utc DATETIME(3)     NOT NULL,
  created_at      DATETIME(3)     NOT NULL,
  finished_at     DATETIME(3)     NULL,
  finished_by     BIGINT UNSIGNED NULL,
  result_reason   VARCHAR(500)    NULL COMMENT '驳回原因（必填）',
  PRIMARY KEY (id),
  UNIQUE KEY uk_approval_no (approval_no),
  KEY idx_approval_status_deadline (status, deadline_at_utc),
  KEY idx_approval_claimed (claimed_by, status),
  KEY idx_approval_type_status (type, status, deadline_at_utc),
  KEY idx_approval_initiator (initiator_type, initiator_id),
  CONSTRAINT fk_approval_type FOREIGN KEY (type) REFERENCES approval_type (type)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = '审批单（说明书 16.5；只改状态，不删）';

CREATE TABLE approval_step (
  id          BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  approval_id BIGINT UNSIGNED NOT NULL,
  staff_id    BIGINT UNSIGNED NOT NULL,
  staff_name  VARCHAR(64)     NOT NULL,
  result      VARCHAR(16)     NOT NULL COMMENT 'APPROVED 通过 / REJECTED 驳回',
  reason      VARCHAR(500)    NULL,
  at_utc      DATETIME(3)     NOT NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_approval_step (approval_id, staff_id),
  CONSTRAINT fk_approval_step_approval FOREIGN KEY (approval_id) REFERENCES approval (id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = '审批步骤：只在通过 / 驳回时写（1.0 单人审批，一张单一步；多步留到 XQ-5）';

CREATE TABLE approval_suspend (
  id             BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  approval_id    BIGINT UNSIGNED NOT NULL,
  reason         VARCHAR(255)    NOT NULL COMMENT '风控限制出金、入金冲正……',
  added_at_utc   DATETIME(3)     NOT NULL,
  added_by       VARCHAR(64)     NOT NULL,
  removed_at_utc DATETIME(3)     NULL COMMENT '为空 = 还挂着；全部原因都撤了单子回到待领取（R-16-09）',
  removed_by     VARCHAR(64)     NULL,
  PRIMARY KEY (id),
  KEY idx_approval_suspend (approval_id, removed_at_utc),
  CONSTRAINT fk_approval_suspend_approval FOREIGN KEY (approval_id) REFERENCES approval (id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = '审批单的挂起原因（R-16-09、R-17-05）';

-- 审批步骤只增的第二道（PR #17 运维安全审查 🟡5）：和 audit_log 一样的两个触发器。第一道是运行账号对这张表只有 SELECT、INSERT（RuntimeGrants.APPEND_ONLY）；
-- 回滚到旧镜像时旧的 RuntimeGrants 会给它补上 UPDATE、DELETE（见项目地图"环境和分支"的回滚步骤），触发器照样拦。
CREATE TRIGGER approval_step_no_update BEFORE UPDATE ON approval_step FOR EACH ROW
  SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'approval_step is append-only';

CREATE TRIGGER approval_step_no_delete BEFORE DELETE ON approval_step FOR EACH ROW
  SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'approval_step is append-only';
