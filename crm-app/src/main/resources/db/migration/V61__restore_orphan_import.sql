-- 第 7 批 B7-5 恢复点之后的孤儿差异（说明书 R-43-08；技术方案 08-权限与审计-3 第 33～42 行；任务书 第7批-任务书-4 B7-5）。
-- 迁移号：主会话定占位 V61（B7-4 V59、B7-6 V60 在途；合并时按 staging 当时最大号 + 1 改名，文件内容不变）。
--
-- 财务在"恢复核对"页导入 TopUP 后台导出的付款清单（任务书 Q3 A：TopUP 没有"按时间段列全部付款"的接口，T12 后第 8 批再接）。
-- 每导入一次记一行：文件原文存这里（content，就是"附件"；本块不做通用上传，清单是纯文本 CSV、最多 2 MB），比对结果的计数、经办人。
-- 差异本身记在 recon_diff（新类型 RESTORE_ORPHAN_PAYOUT / RESTORE_ORPHAN_DEPOSIT / RESTORE_ORPHAN_DEAL，diff_type 没有 CHECK 约束，只加注释和页面文字）；
-- 同一个文件导入两次，差异不重复（recon_diff 唯一键只把 seen_count 加 1），这张表多一行。
CREATE TABLE restore_orphan_import (
  id              BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  restore_at_utc  DATETIME(3)     NOT NULL COMMENT '哪一次恢复：restore_state.restored_at_utc',
  window_from_utc DATETIME(3)     NOT NULL COMMENT '比对起点：恢复点 − 1 小时（R-43-08）',
  file_name       VARCHAR(255)    NOT NULL COMMENT '财务选的文件名（不含目录）',
  file_sha256     CHAR(64)        NOT NULL COMMENT '文件内容的 SHA-256（十六进制小写）',
  content         MEDIUMTEXT      NOT NULL COMMENT '导入的 CSV 原文（附件）',
  rows_total      INT UNSIGNED    NOT NULL COMMENT '数据行数（不含表头）',
  rows_in_window  INT UNSIGNED    NOT NULL COMMENT '在比对时间段里、状态不是失败 / 关闭的行数',
  orphans_new     INT UNSIGNED    NOT NULL COMMENT '新记的孤儿差异条数',
  orphans_seen    INT UNSIGNED    NOT NULL COMMENT '以前已记过、这次又见到的条数',
  staff_id        BIGINT UNSIGNED NOT NULL,
  staff_name      VARCHAR(64)     NOT NULL,
  created_at      DATETIME(3)     NOT NULL,
  PRIMARY KEY (id),
  KEY idx_restore_orphan_import_round (restore_at_utc, id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = '恢复后孤儿差异：TopUP 付款清单导入记录（第 7 批 B7-5）';

-- #161 审查 🔴3：孤儿付款记下 TopUP 付款状态（导入的最新一次，小写原文），已付的只能扣回调账了结，只有后来变失败 / 拒绝 / 关闭的才能附记录标已处理。
-- 别的差异类型不填（NULL）。
ALTER TABLE recon_diff ADD COLUMN party_status VARCHAR(16) NULL COMMENT '对账方的单子状态（B7-5 孤儿付款：TopUP 付款状态，最新导入为准）';

-- #161 复审（B7-5#3，主会话默认、报 Amos）：导入清单的人不能处理同一条孤儿付款（标已处理 / 发起扣回），记下"首次导入记下这条的人"和"最后改 TopUP 状态的人"。
ALTER TABLE recon_diff
  ADD COLUMN recorded_by     BIGINT UNSIGNED NULL COMMENT '首次记下这条的员工（B7-5 孤儿付款：导入人；系统记的为空）',
  ADD COLUMN party_status_by BIGINT UNSIGNED NULL COMMENT '最后一次改 party_status 的员工（B7-5 孤儿付款：导入人）';

-- #161 复审：认不出客户的孤儿付款，附记录标已处理要两个人（一人提交、另一位有 ZJ-06 的复核通过才算了结）。
INSERT INTO approval_type (type, name_zh, name_en, review_perm, deadline_minutes, test_only, enabled) VALUES
  ('ORPHAN_CLOSE', '孤儿付款核实关闭', 'Orphan payout close review', 'ZJ-06', 1440, 0, 1);
