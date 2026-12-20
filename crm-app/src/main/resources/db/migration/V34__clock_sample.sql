-- 第 5 批派工前（我方先给，任务书 -2 第一节第 2 项；Amos 2026-12-20 定 Q2 A）：时钟取样（技术方案 10.5"取样"、03-数据模型-3.md 3.12 clock_sample）。
-- 网关每分钟调一次 /api/time/server，记 crm 时钟的发出 t1、收到 t2 和 MT5 返回的墙上时间 w；偏差 = UTC(w) − (t1 + t2) / 2，往返超过 2 秒的样本不记。
-- 只由 common 的 ClockSamples 写（表归 common）；保留 30 天，写新样本时顺手删 30 天前的。生效时刻函数 EffectiveTime 读最近一条。
CREATE TABLE clock_sample (
  id              BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  sampled_at_utc  DATETIME(3)     NOT NULL COMMENT 'crm 时钟 (t1 + t2) / 2（UTC）',
  mt5_server_time DATETIME        NOT NULL COMMENT 'MT5 返回的墙上时间 w（/api/time/server 的 Time，到秒）',
  mt5_tz_minutes  INT             NULL COMMENT 'MT5 返回的 TimeZone（分钟）：含不含夏令时未查到（技术方案 10.1），只记录不比较',
  rtt_ms          INT UNSIGNED    NOT NULL COMMENT '往返 t2 − t1（毫秒），≤ 2000',
  skew_ms         BIGINT          NOT NULL COMMENT '偏差 = UTC(w) − (t1 + t2) / 2（毫秒）；正数 = MT5 时钟比 crm 快',
  PRIMARY KEY (id),
  KEY idx_clock_sample_at (sampled_at_utc)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = '时钟取样（技术方案 10.5；每分钟一条，保留 30 天）';
