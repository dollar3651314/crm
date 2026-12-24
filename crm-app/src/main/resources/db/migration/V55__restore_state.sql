-- 第 7 批 B7-1 恢复数据期间的暂停状态（说明书 R-43-01、R-43-09；技术方案 8.7 续、13.6；迁移号 V55 按第 7 批任务书预排）。
-- restore_state：单行表（id 固定 1），只由服务器命令 `crm restore`（导入备份后、启动应用前用 SQL 写）和以后的 `crm restore-confirm` 改；
--   pending = 1 时每个动钱出口先停（B7-2 起接，RestoreGate.pending() 读这一行）。没有这一行 = 从没恢复过 = 不暂停。
CREATE TABLE restore_state (
  id                TINYINT UNSIGNED NOT NULL COMMENT '固定 1（单行表）',
  pending           TINYINT(1)       NOT NULL DEFAULT 0 COMMENT '恢复数据待确认（restore.pending）：1 = 暂停，只有服务器命令能改',
  restored_at_utc   DATETIME(3)      NULL COMMENT '恢复命令执行时刻（R-43-03 的 24 小时从这里算）',
  restore_point_utc DATETIME(3)      NULL COMMENT '恢复点：本批 = 备份元数据里的备份时刻（Q7），第 8 批改成 binlog 回放到的最后时刻',
  converted_at_utc  DATETIME(3)      NULL COMMENT 'crm-app 启动后一次性转换做完的时刻（空 = 还没做；B7-2 填转换内容）',
  confirmed_at_utc  DATETIME(3)      NULL COMMENT 'crm restore-confirm 执行完的时刻（B7-4）',
  operator          VARCHAR(64)      NULL COMMENT '执行恢复的人（--operator）',
  identity_json     JSON             NULL COMMENT '服务器登录身份、SSH 公钥指纹（同审计 extra_json）',
  ack_text          VARCHAR(32)      NULL COMMENT '恢复前输入的确认：旧实例已停止 / 已轮换密钥（R-43-09）',
  backup_file       VARCHAR(255)     NULL COMMENT '恢复用的备份文件名（不含目录）',
  PRIMARY KEY (id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = '恢复数据状态（单行，第 7 批 B7-1）';

-- 恢复时还没到终态的单打"待核对"（技术方案 8.7 续第 3、4 条）：出金、调账、划转 / 互转子单都在 fund_tx 里，加在这一张表上。
-- 值：NONE 不用核对（默认）/ PENDING_CHECK 待核对。B7-1 只加列，打标记和看标记在 B7-2。
ALTER TABLE fund_tx ADD COLUMN restore_check VARCHAR(16) NOT NULL DEFAULT 'NONE' COMMENT '恢复数据后待核对：NONE / PENDING_CHECK（第 7 批）';
