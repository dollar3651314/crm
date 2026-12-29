-- crm-sync-baseline#1（#226 审查 🟡1）：MT5 那边真的删了一半以上的账号后，账号同步按"少了一半"一直作废、没有出口。
-- 加"确认账号变少、以本轮为新基线"：超管在后台 MT5 › 同步记录发起（写原因）→ 审批中心 MT_BASELINE 单，有 ZJ-08（调账审核，财务的审批权限）的同事确认；
-- 按项目地图第 92 条（Amos 12-23"管理员一个人就可以做所有事情"），超管也可以自己确认（审批中心标"管理员单人完成"、发高级提醒）。
-- 确认后下一轮同步遇到"少了一半"照 MT5 实际数通过（"MT5 一个账号都没给"那条不放过），缺的账号保留 missing_since / "取不到"。
-- #234 审查 🔴2：发起时抄下那一轮的账号数（pulled），放行只放账号数相等的那一轮；确认前核对发起后没成功同步过、最近一轮仍是"少了一半"；
-- 发起后出现一轮成功的同步，没结束的（等确认、已确认）都作废。mt_sync_run.half_pulled：这一轮因为"少了一半"作废时 crm 管的账号数（别的结果为空）。
-- 状态：PENDING 等确认 → CONFIRMED 已确认、等下一轮同步 → USED 已用（那一轮按新基线通过）/ EXPIRED 下一轮没少一半、用不上作废；
--       REJECTED 被驳回 / WITHDRAWN 撤回 / CANCELLED 超管取消（#234 复审 🔴1 b）。
-- #234 复审 🔴1 a：又是"少了一半"但账号数和没结束的基线不同 → 那条作废（EXPIRED）；作废、取消后审批中心还开着的单由系统撤回，approval_closed_at 记下（🟡1）。open_flag：还没结束（PENDING、CONFIRMED）的是 1，同一时刻只许一条（唯一键）。
CREATE TABLE mt_sync_baseline (
  id            BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  status        VARCHAR(16)     NOT NULL COMMENT 'PENDING / CONFIRMED / USED / EXPIRED / REJECTED / WITHDRAWN / CANCELLED',
  open_flag     TINYINT UNSIGNED NULL COMMENT '还没结束的是 1，结束了 NULL（唯一键挡第二条）',
  reason        VARCHAR(500)    NOT NULL COMMENT '发起原因',
  failed_run_id BIGINT UNSIGNED NOT NULL COMMENT '发起时最近那一轮作废的同步（mt_sync_run.id）',
  failed_error  VARCHAR(500)    NULL COMMENT '那一轮的失败原因（发起时抄下）',
  pulled        INT UNSIGNED    NOT NULL COMMENT '那一轮 crm 管的账号数（放行只放账号数等于它的一轮）',
  initiated_by  BIGINT UNSIGNED NOT NULL COMMENT '发起的员工',
  initiated_at  DATETIME(3)     NOT NULL,
  approval_no   VARCHAR(32)     NULL COMMENT '审批中心单号',
  confirmed_by  BIGINT UNSIGNED NULL,
  confirmed_at  DATETIME(3)     NULL,
  finished_at   DATETIME(3)     NULL COMMENT '用掉 / 作废 / 驳回 / 撤回 / 取消的时刻',
  approval_closed_at DATETIME(3) NULL COMMENT '作废 / 取消后，审批中心那张单已由系统撤回（或本来就结束了）的时刻；空的下次同步再找（#234 复审 🟡1）',
  used_run_id   BIGINT UNSIGNED NULL COMMENT '按新基线通过的那一轮同步（mt_sync_run.id）',
  PRIMARY KEY (id),
  UNIQUE KEY uk_mt_sync_baseline_open (open_flag)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = '确认账号变少、以本轮为新基线（crm-sync-baseline#1）';

ALTER TABLE mt_sync_run ADD COLUMN half_pulled INT UNSIGNED NULL COMMENT '因为"少了一半"作废时这一轮 crm 管的账号数（crm-sync-baseline#1）；别的结果为空';

INSERT INTO approval_type (type, name_zh, name_en, review_perm, deadline_minutes, test_only, enabled) VALUES
  ('MT_BASELINE', 'MT5 同步以本轮为新基线', 'MT5 sync new baseline', 'ZJ-08', 1440, 0, 1);
