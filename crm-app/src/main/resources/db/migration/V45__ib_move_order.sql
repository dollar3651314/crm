-- 第 5 批 B5-7 IB 换上级（任务书 -6 B5-7；说明书 10 的 R-10-06～R-10-15；技术方案 3.x 的 ib_move_order、6.6、6.6a）。
-- V43 给"团队"、V44 给 B5-9（调度 12-21 定），本块取 V45。

CREATE TABLE ib_move_order (
  id                 BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  order_no           VARCHAR(24)     NOT NULL COMMENT '单号 = 审批单号（审批类型 IB_MOVE）',
  request_id         VARCHAR(64)     NULL COMMENT '发起请求的幂等号（页面生成；同一个号重复提交只建一张）',
  kind               VARCHAR(16)     NOT NULL COMMENT 'IB_MOVE IB 换上级（客户整体 / 单个账号改上级以后加）',
  status             VARCHAR(16)     NOT NULL COMMENT 'PENDING 在审 / APPROVED 已生效 / REJECTED 已驳回 / WITHDRAWN 已撤回',
  ib_id              BIGINT UNSIGNED NOT NULL COMMENT '被搬的 IB（ib_node.id）',
  old_parent_ib_id   BIGINT UNSIGNED NULL COMMENT '原上级（ib_node.id；空 = 原来是顶级）',
  new_parent_ib_id   BIGINT UNSIGNED NOT NULL COMMENT '新上级（ib_node.id）',
  with_subtree       TINYINT(1)      NOT NULL COMMENT '1 = 连同下线一起搬',
  plan_id            BIGINT UNSIGNED NOT NULL COMMENT '新顶级 IB 的方案（上限按它）',
  draft_json         JSON            NOT NULL COMMENT '影响清单和重填的额度：{affected:[{ib, from, to}], chains:[{bottom, members:[顶级 → 链底], rows:[{group, symbolGroup, symbol, values}]}]}',
  reason             VARCHAR(500)    NOT NULL COMMENT '发起原因',
  reject_reason      VARCHAR(500)    NULL,
  initiator_staff_id BIGINT UNSIGNED NOT NULL,
  effective_mt5_utc  DATETIME        NULL COMMENT '生效时刻（EffectiveTime.forReview）',
  effective_server   DATETIME        NULL,
  effective_offset   TINYINT         NULL,
  created_at         DATETIME(3)     NOT NULL,
  updated_at         DATETIME(3)     NOT NULL,
  finished_at        DATETIME(3)     NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_ib_move_order_no (order_no),
  UNIQUE KEY uk_ib_move_order_request (request_id),
  KEY idx_ib_move_order_ib (ib_id, created_at),
  KEY idx_ib_move_order_status (status, created_at)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = '换上级 / 改上级单（审批单的一种，生效后不改、不能删，3.1a）';

-- 审核权限 IB-03（说明书 10.4），时限 1440 分钟（同 IB 申请）
INSERT INTO approval_type (type, name_zh, name_en, review_perm, deadline_minutes, test_only, enabled) VALUES
  ('IB_MOVE', 'IB 换上级', 'IB parent change', 'IB-03', 1440, 0, 1);
