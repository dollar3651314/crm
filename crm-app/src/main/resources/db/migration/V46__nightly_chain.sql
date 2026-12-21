-- 第 6 批 B6-1 夜间任务链（任务书 -2 B6-1；技术方案 7.2、13.9；B195 日结租约和 01:00 提醒；B241 业绩日快照改按事件编号水位）。
-- 迁移号：staging 最大 V45，本块取 V46。

-- 一个服务器日一行：这一天的链的锁（13.9"同一个服务器日的链有一把锁"）。拿锁 = 一条自动提交的条件更新（照 rebate 的 JobLease：按数据库时钟判过期、放锁设成 1970 年）
CREATE TABLE nightly_day (
  server_day      DATE         NOT NULL,
  lease_owner     VARCHAR(64)  NULL COMMENT '拿着这一天的链的那一轮（随机串）；空 = 没人拿',
  lease_until_utc DATETIME(3)  NOT NULL DEFAULT '1970-01-01 00:00:01' COMMENT '锁到期（数据库时钟 UTC），过期别人可以拿',
  started_utc     DATETIME(3)  NOT NULL COMMENT '这一天的链第一次开始的时刻',
  PRIMARY KEY (server_day)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = '夜间任务链：每个服务器日一行（链的锁）';

-- 每一步一行（7.2 的 1～5 步）：完成标记。后一步只在前面每一步都"完成 / 跳过"之后才开始；失败就停，修好后 crm nightly rerun 从那一步重跑
CREATE TABLE nightly_run (
  server_day  DATE         NOT NULL,
  step        TINYINT      NOT NULL COMMENT '1 整天补拉算完 / 2 日结 / 3 对账 / 4 业绩日快照 / 5 核对',
  status      VARCHAR(16)  NOT NULL COMMENT 'RUNNING 运行中（含等前提：时钟暂停、还有待算）/ DONE 完成 / FAILED 失败 / SKIPPED 跳过 / PENDING 重跑后等着跑',
  attempt     INT          NOT NULL DEFAULT 0 COMMENT '这一步做了几次（每一轮真去做一次加 1）',
  started_utc DATETIME(3)  NULL,
  ended_utc   DATETIME(3)  NULL,
  detail      VARCHAR(200) NULL COMMENT '最近一次的结果（等什么、做了多少）',
  error       VARCHAR(500) NULL COMMENT '失败原因（截 500 字）',
  operator    VARCHAR(128) NULL COMMENT '最近一次 rerun 的经办人（服务器命令·姓名）',
  PRIMARY KEY (server_day, step)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = '夜间任务链每一步的状态';

-- 提醒去重（13.9"提醒按（服务器日、类型、对象）去重不重复发"）：先插这一行，插进去了才发
CREATE TABLE nightly_alert (
  server_day DATE        NOT NULL,
  kind       VARCHAR(16) NOT NULL COMMENT 'FAILED 某一步失败 / OVERDUE 01:00 还没做完',
  step       TINYINT     NOT NULL,
  created_at DATETIME(3) NOT NULL,
  PRIMARY KEY (server_day, kind, step)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = '夜间任务链提醒（同一天同一类同一步只发一次）';

-- B241：业绩日快照的增量水位（原来按 perf_daily 最大汇总时刻 − 10 分钟：一轮中途失败、时钟回拨都会漏迟到事件）。
-- 两样一起认：事件编号大于 last_event_id；或 created_at 不早于"上一整轮的开头 − 余量"（round_start_utc，管早分到编号、晚提交的事务——
-- 编号写入时就分了、提交后才看得见，不能只按编号；#112 审查 🔴1）。一整轮做完才往前挪；只进不退（GREATEST）
CREATE TABLE perf_daily_mark (
  id              TINYINT         NOT NULL,
  last_event_id   BIGINT UNSIGNED NOT NULL COMMENT '上一整轮开头读到的最大事件编号（编号以内、那时已提交的都已汇总进 perf_daily）',
  round_start_utc DATETIME(3)     NOT NULL COMMENT '上一整轮的开头时刻：下一轮把 created_at 不早于它 − 余量的事件也再算一遍',
  updated_at      DATETIME(3)     NOT NULL,
  PRIMARY KEY (id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = '业绩日快照的事件编号水位（只一行）';

INSERT INTO perf_daily_mark (id, last_event_id, round_start_utc, updated_at) VALUES (1, 0, UTC_TIMESTAMP(3), UTC_TIMESTAMP(3));

-- E-40"日结、对账任务失败 → 提醒邮箱：高级，立即发"：发给提醒邮箱"MT5 异常"那一类（同 V36 的 CLOCK_ALERT；只读）
INSERT INTO notify_template (template_key, lang, version, subject, body, created_by_type, created_by_id, created_at) VALUES
  ('NIGHTLY_ALERT', 'zh', 1, '【高级提醒】{what}', '{detail}\n在服务器上执行 crm nightly status {day} 看每一步的状态，修好后执行 crm nightly rerun {day} --from {step} --operator <姓名>。', 'SYSTEM', NULL, UTC_TIMESTAMP(3)),
  ('NIGHTLY_ALERT', 'en', 1, '[High alert] {what}', '{detail}\nOn the server run crm nightly status {day} to see each step; after fixing it run crm nightly rerun {day} --from {step} --operator <name>.', 'SYSTEM', NULL, UTC_TIMESTAMP(3));
