-- 第 1 批 C：权限点（说明书 31，技术方案 8.2）、员工邀请（R-14-05、R-14-06，AC-14-54、55）。
-- 权限点编号在代码里一处定义（app.crm.admin.api.Perms），启动时和这张表逐条比对，对不上不启动。
-- "超管"拥有全部权限点（R-31-05）：代码里按角色代码 sa 判断，不在 role_permission 里逐条写，以后加权限点不用补行。
-- 预置角色的默认权限点照说明书 31 第 2 节"预置角色"一列（agents main 8645d96）；几处写法的取法【推断】：
--   SP-01"有任一审核权限的" = 客服、财务、运营；KH-10"能看档案的都有" = 有 KH-01 的 6 个角色；SP-06"—" = 预置角色都没有；
--   IB-01"财务只读"、XT-08"财务只看资金类"先按"有这个权限点"给，只读、只看资金类在做这两个功能的批次里按角色再收窄。

CREATE TABLE permission (
  code      VARCHAR(8)   NOT NULL COMMENT '权限点编号（说明书 31）',
  name      VARCHAR(128) NOT NULL,
  high_risk TINYINT(1)   NOT NULL COMMENT '1 = ★ 高危：只有超管能分给角色（R-31-07），操作时二次确认 + 原因，审计标高危',
  PRIMARY KEY (code)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = '权限点（说明书 31）';

CREATE TABLE role_permission (
  role_id   BIGINT UNSIGNED NOT NULL,
  perm_code VARCHAR(8)      NOT NULL,
  PRIMARY KEY (role_id, perm_code),
  KEY idx_role_permission_perm (perm_code),
  CONSTRAINT fk_role_permission_role FOREIGN KEY (role_id) REFERENCES role (id),
  CONSTRAINT fk_role_permission_perm FOREIGN KEY (perm_code) REFERENCES permission (code)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = '角色 × 权限点（超管不在这里，代码里按全部算）';

CREATE TABLE staff_invite (
  token_hash  CHAR(64)        NOT NULL COMMENT '邀请令牌的 SHA-256（原值只在邀请邮件或服务器命令的输出里出现一次）',
  staff_id    BIGINT UNSIGNED NOT NULL,
  created_at  DATETIME(3)     NOT NULL,
  expires_at  DATETIME(3)     NOT NULL COMMENT '72 小时（R-14-05）',
  used_at     DATETIME(3)     NULL COMMENT '激活（设好密码、绑好 2FA）的时刻',
  revoked_at  DATETIME(3)     NULL COMMENT '重发时旧链接作废（AC-14-54）',
  PRIMARY KEY (token_hash),
  KEY idx_staff_invite_staff (staff_id),
  CONSTRAINT fk_staff_invite_staff FOREIGN KEY (staff_id) REFERENCES staff (id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = '员工邀请链接';

INSERT INTO permission (code, name, high_risk) VALUES
  ('KH-01', '看客户列表和档案概况', 0),
  ('KH-02', '看个人资料（证件号打码，36）', 0),
  ('KH-03', '查看证件：完整证件号、证件大图，每次留痕', 1),
  ('KH-04', '改客户资料（改姓名、证件号要重新认证）、重置 KYC 驳回次数', 0),
  ('KH-05', '看 KYC 资料（审核结果、缩略图）', 0),
  ('KH-06', '看银行和钱包地址', 0),
  ('KH-07', '停用出金地址', 1),
  ('KH-08', '看登录记录', 0),
  ('KH-09', '看操作记录', 0),
  ('KH-10', '写备注（只追加）', 0),
  ('KH-11', '打标签、批量打标签', 0),
  ('KH-12', '禁用 / 解禁客户', 1),
  ('KH-13', '撤销认证', 1),
  ('KH-14', '升级为 IB（发起）', 0),
  ('KH-15', '看客户的交易账号', 0),
  ('KH-16', '看客户的入金记录', 0),
  ('KH-17', '看客户的划转、互转记录', 0),
  ('KH-18', '清理证件资料（S-Q48）', 1),
  ('SP-01', '审批中心查看（只看自己能审的类型）', 0),
  ('SP-02', 'KYC 审核', 0),
  ('SP-03', '改杠杆审核（超档位）', 0),
  ('SP-04', '开户单人工核对（标已开户 / 作废）', 1),
  ('SP-05', '出金审批（单人）', 0),
  ('SP-06', '~~出金二审~~ **作废**（PR-5 单人审批，进需求池 XQ-5；编号不复用）', 0),
  ('SP-07', '提佣审核（每笔都审）', 1),
  ('SP-08', 'IB 申请审核', 1),
  ('SP-09', '改杠杆状态不明人工核对（标完成 / 失败）', 1),
  ('ZJ-01', '看资金流水（后台·资金管理 L2）', 0),
  ('ZJ-02', '日报查看', 0),
  ('ZJ-03', '入金异常处理（待财务、补单）', 1),
  ('ZJ-04', '资金单人工标完成 / 标失败', 1),
  ('ZJ-05', '付款状态不明退回钱包', 1),
  ('ZJ-06', '对账差异处理（认领、补单）', 1),
  ('ZJ-07', '调账发起', 1),
  ('ZJ-08', '调账审核', 1),
  ('ZJ-09', '对账查看', 0),
  ('FY-01', '返佣方案编辑（要复核）', 0),
  ('FY-02', '链路额度编辑（要复核）', 0),
  ('FY-03', '应用方案到 IB / 更换方案（要复核）', 0),
  ('FY-04', '返佣复核', 1),
  ('FY-05', '佣金明细、日结单查看', 0),
  ('FY-06', '冻结 / 解冻佣金', 1),
  ('FY-07', '重新计算"跳过·数据不完整"的成交（P20）', 1),
  ('IB-01', 'IB 列表和详情查看', 0),
  ('IB-02', '换上级 / 改上级发起（含单个交易账号）', 1),
  ('IB-03', '换上级 / 改上级审批', 1),
  ('MT-01', 'MT5 基础信息查看', 0),
  ('MT-02', '立即同步', 0),
  ('MT-03', '处理 MT5 提醒', 0),
  ('XS-01', '业绩看板查看', 0),
  ('XS-02', '写跟进', 0),
  ('XS-03', '团队内转移', 0),
  ('XS-04', '分配销售、批量改销售', 0),
  ('XS-05', '分配规则', 0),
  ('XS-06', '跨团队转移', 0),
  ('XS-07', '离职交接', 1),
  ('FK-01', '加 / 解除限制（限制出金、禁开新账号；冻结佣金见 FY-06）', 1),
  ('FK-02', '看限制原因', 0),
  ('XT-01', '员工与角色', 1),
  ('XT-02', '账户类型（含杠杆档位）', 1),
  ('XT-03', '系统参数（含不接受国家名单）', 0),
  ('XT-04', '提醒邮箱', 1),
  ('XT-05', '应急开关（注册、入金、出金、开户等）', 1),
  ('XT-06', '通知模板', 0),
  ('XT-07', '标签字典', 0),
  ('XT-08', '审计日志查看', 0),
  ('XT-09', '重置员工 2FA（P26；不能重置自己的）', 1);

INSERT INTO role_permission (role_id, perm_code)
SELECT r.id, p.code FROM role r JOIN (
SELECT 'cs' AS rc, 'KH-01' AS code
  UNION ALL SELECT 'op', 'KH-01'
  UNION ALL SELECT 'rk', 'KH-01'
  UNION ALL SELECT 'fn', 'KH-01'
  UNION ALL SELECT 'sl', 'KH-01'
  UNION ALL SELECT 'slm', 'KH-01'
  UNION ALL SELECT 'cs', 'KH-02'
  UNION ALL SELECT 'op', 'KH-02'
  UNION ALL SELECT 'rk', 'KH-02'
  UNION ALL SELECT 'fn', 'KH-02'
  UNION ALL SELECT 'sl', 'KH-02'
  UNION ALL SELECT 'slm', 'KH-02'
  UNION ALL SELECT 'cs', 'KH-03'
  UNION ALL SELECT 'cs', 'KH-04'
  UNION ALL SELECT 'cs', 'KH-05'
  UNION ALL SELECT 'rk', 'KH-05'
  UNION ALL SELECT 'fn', 'KH-06'
  UNION ALL SELECT 'cs', 'KH-06'
  UNION ALL SELECT 'rk', 'KH-06'
  UNION ALL SELECT 'fn', 'KH-07'
  UNION ALL SELECT 'cs', 'KH-08'
  UNION ALL SELECT 'rk', 'KH-08'
  UNION ALL SELECT 'cs', 'KH-09'
  UNION ALL SELECT 'op', 'KH-09'
  UNION ALL SELECT 'rk', 'KH-09'
  UNION ALL SELECT 'fn', 'KH-09'
  UNION ALL SELECT 'cs', 'KH-10'
  UNION ALL SELECT 'op', 'KH-10'
  UNION ALL SELECT 'rk', 'KH-10'
  UNION ALL SELECT 'fn', 'KH-10'
  UNION ALL SELECT 'sl', 'KH-10'
  UNION ALL SELECT 'slm', 'KH-10'
  UNION ALL SELECT 'cs', 'KH-11'
  UNION ALL SELECT 'cs', 'KH-12'
  UNION ALL SELECT 'cs', 'KH-13'
  UNION ALL SELECT 'op', 'KH-14'
  UNION ALL SELECT 'sl', 'KH-14'
  UNION ALL SELECT 'slm', 'KH-14'
  UNION ALL SELECT 'cs', 'KH-15'
  UNION ALL SELECT 'op', 'KH-15'
  UNION ALL SELECT 'fn', 'KH-15'
  UNION ALL SELECT 'rk', 'KH-15'
  UNION ALL SELECT 'sl', 'KH-15'
  UNION ALL SELECT 'cs', 'KH-16'
  UNION ALL SELECT 'op', 'KH-16'
  UNION ALL SELECT 'fn', 'KH-16'
  UNION ALL SELECT 'rk', 'KH-16'
  UNION ALL SELECT 'sl', 'KH-16'
  UNION ALL SELECT 'cs', 'KH-17'
  UNION ALL SELECT 'fn', 'KH-17'
  UNION ALL SELECT 'rk', 'KH-17'
  UNION ALL SELECT 'sl', 'KH-17'
  UNION ALL SELECT 'cs', 'SP-01'
  UNION ALL SELECT 'fn', 'SP-01'
  UNION ALL SELECT 'op', 'SP-01'
  UNION ALL SELECT 'cs', 'SP-02'
  UNION ALL SELECT 'cs', 'SP-03'
  UNION ALL SELECT 'cs', 'SP-04'
  UNION ALL SELECT 'fn', 'SP-05'
  UNION ALL SELECT 'fn', 'SP-07'
  UNION ALL SELECT 'op', 'SP-08'
  UNION ALL SELECT 'cs', 'SP-09'
  UNION ALL SELECT 'fn', 'ZJ-01'
  UNION ALL SELECT 'rk', 'ZJ-01'
  UNION ALL SELECT 'fn', 'ZJ-02'
  UNION ALL SELECT 'fn', 'ZJ-03'
  UNION ALL SELECT 'fn', 'ZJ-04'
  UNION ALL SELECT 'fn', 'ZJ-05'
  UNION ALL SELECT 'fn', 'ZJ-06'
  UNION ALL SELECT 'fn', 'ZJ-07'
  UNION ALL SELECT 'fn', 'ZJ-08'
  UNION ALL SELECT 'fn', 'ZJ-09'
  UNION ALL SELECT 'op', 'FY-01'
  UNION ALL SELECT 'op', 'FY-02'
  UNION ALL SELECT 'op', 'FY-03'
  UNION ALL SELECT 'op', 'FY-04'
  UNION ALL SELECT 'op', 'FY-05'
  UNION ALL SELECT 'fn', 'FY-05'
  UNION ALL SELECT 'rk', 'FY-06'
  UNION ALL SELECT 'fn', 'FY-06'
  UNION ALL SELECT 'op', 'FY-07'
  UNION ALL SELECT 'op', 'IB-01'
  UNION ALL SELECT 'fn', 'IB-01'
  UNION ALL SELECT 'op', 'IB-02'
  UNION ALL SELECT 'op', 'IB-03'
  UNION ALL SELECT 'op', 'MT-01'
  UNION ALL SELECT 'op', 'MT-02'
  UNION ALL SELECT 'op', 'MT-03'
  UNION ALL SELECT 'sl', 'XS-01'
  UNION ALL SELECT 'slm', 'XS-01'
  UNION ALL SELECT 'op', 'XS-01'
  UNION ALL SELECT 'sl', 'XS-02'
  UNION ALL SELECT 'slm', 'XS-03'
  UNION ALL SELECT 'op', 'XS-04'
  UNION ALL SELECT 'op', 'XS-05'
  UNION ALL SELECT 'op', 'XS-06'
  UNION ALL SELECT 'op', 'XS-07'
  UNION ALL SELECT 'rk', 'FK-01'
  UNION ALL SELECT 'rk', 'FK-02'
  UNION ALL SELECT 'fn', 'FK-02'
  UNION ALL SELECT 'fn', 'XT-08'
) p ON p.rc = r.code;
