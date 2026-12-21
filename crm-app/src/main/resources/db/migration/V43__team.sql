-- 团队（第 5 批"我方先给"第 7 项，Q5 Amos 12-20 定 A；技术方案 3.13 `team`、`staff_team_log`；R-14-05、R-31-02、R-12-12）
-- 团队：销售、销售主管要选团队；数据范围"本团队" = 客户当前的销售在本人当前所在的团队（含本人）
CREATE TABLE team (
  id          BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  name        VARCHAR(64)     NOT NULL COMMENT '团队名（去首尾空格；唯一）',
  status      VARCHAR(16)     NOT NULL DEFAULT 'ACTIVE' COMMENT 'ACTIVE 启用（停用本批不做）',
  created_by  BIGINT UNSIGNED NOT NULL COMMENT '建的员工',
  created_at  DATETIME(3)     NOT NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_team_name (name)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = '销售团队（说明书 30 第 6 节 team）';

-- 员工团队段（技术方案 3.13 staff_team_log）：员工在哪个团队的时间段，左闭右开；第一段不设起点（T-13），换团队按生效时刻函数关旧段开新段。
-- 业绩按事件时刻记"当时所在的团队"（R-12-12，B5-9 用）；数据范围按当前段。
CREATE TABLE staff_team_log (
  id                     BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  staff_id               BIGINT UNSIGNED NOT NULL,
  team_id                BIGINT UNSIGNED NOT NULL,
  effective_from_mt5_utc DATETIME        NULL COMMENT '生效起（MT5 时钟 UTC，到秒）；第一段为空',
  effective_to_mt5_utc   DATETIME        NULL COMMENT '生效止（不含）；空 = 当前段',
  open_staff             BIGINT UNSIGNED AS (CASE WHEN effective_to_mt5_utc IS NULL THEN staff_id END) STORED COMMENT '当前段 = staff_id，否则空（唯一键：一个员工只一段当前段）',
  created_by             BIGINT UNSIGNED NOT NULL COMMENT '操作的员工',
  created_at             DATETIME(3)     NOT NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_staff_team_log_open (open_staff),
  KEY idx_staff_team_log_staff (staff_id, effective_from_mt5_utc),
  KEY idx_staff_team_log_team (team_id, open_staff),
  CONSTRAINT fk_staff_team_log_staff FOREIGN KEY (staff_id) REFERENCES staff (id),
  CONSTRAINT fk_staff_team_log_team FOREIGN KEY (team_id) REFERENCES team (id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = '员工团队段';
