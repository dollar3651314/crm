package app.crm.admin.api;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 权限点（说明书 31 第 2 节，agents main 8645d96）：代码里只在这一处定义，启动时和 {@code permission} 表逐条比对（技术方案 8.2）。
 * 后台接口用 {@link RequiresPermission} 声明要哪个权限点；前端菜单、按钮按 {@code /api/admin/me} 返回的同一份编号显示。
 */
public final class Perms {
  /** 一个权限点：编号、名称、是否 ★ 高危 */
  public record Perm(String code, String name, boolean highRisk) {}

  public static final String XT_01 = "XT-01";
  public static final String XT_04 = "XT-04";
  public static final String XT_09 = "XT-09";
  public static final String ZJ_02 = "ZJ-02";

  public static final List<Perm> ALL = List.of(
      new Perm("KH-01", "看客户列表和档案概况", false),
      new Perm("KH-02", "看个人资料（证件号打码，36）", false),
      new Perm("KH-03", "查看证件：完整证件号、证件大图，每次留痕", true),
      new Perm("KH-04", "改客户资料（改姓名、证件号要重新认证）、重置 KYC 驳回次数", false),
      new Perm("KH-05", "看 KYC 资料（审核结果、缩略图）", false),
      new Perm("KH-06", "看银行和钱包地址", false),
      new Perm("KH-07", "停用出金地址", true),
      new Perm("KH-08", "看登录记录", false),
      new Perm("KH-09", "看操作记录", false),
      new Perm("KH-10", "写备注（只追加）", false),
      new Perm("KH-11", "打标签、批量打标签", false),
      new Perm("KH-12", "禁用 / 解禁客户", true),
      new Perm("KH-13", "撤销认证", true),
      new Perm("KH-14", "升级为 IB（发起）", false),
      new Perm("KH-15", "看客户的交易账号", false),
      new Perm("KH-16", "看客户的入金记录", false),
      new Perm("KH-17", "看客户的划转、互转记录", false),
      new Perm("KH-18", "清理证件资料（S-Q48）", true),
      new Perm("SP-01", "审批中心查看（只看自己能审的类型）", false),
      new Perm("SP-02", "KYC 审核", false),
      new Perm("SP-03", "改杠杆审核（超档位）", false),
      new Perm("SP-04", "开户单人工核对（标已开户 / 作废）", true),
      new Perm("SP-05", "出金审批（单人）", false),
      new Perm("SP-06", "~~出金二审~~ **作废**（PR-5 单人审批，进需求池 XQ-5；编号不复用）", false),
      new Perm("SP-07", "提佣审核（每笔都审）", true),
      new Perm("SP-08", "IB 申请审核", true),
      new Perm("SP-09", "改杠杆状态不明人工核对（标完成 / 失败）", true),
      new Perm("ZJ-01", "看资金流水（后台·资金管理 L2）", false),
      new Perm("ZJ-02", "日报查看", false),
      new Perm("ZJ-03", "入金异常处理（待财务、补单）", true),
      new Perm("ZJ-04", "资金单人工标完成 / 标失败", true),
      new Perm("ZJ-05", "付款状态不明退回钱包", true),
      new Perm("ZJ-06", "对账差异处理（认领、补单）", true),
      new Perm("ZJ-07", "调账发起", true),
      new Perm("ZJ-08", "调账审核", true),
      new Perm("ZJ-09", "对账查看", false),
      new Perm("FY-01", "返佣方案编辑（要复核）", false),
      new Perm("FY-02", "链路额度编辑（要复核）", false),
      new Perm("FY-03", "应用方案到 IB / 更换方案（要复核）", false),
      new Perm("FY-04", "返佣复核", true),
      new Perm("FY-05", "佣金明细、日结单查看", false),
      new Perm("FY-06", "冻结 / 解冻佣金", true),
      new Perm("FY-07", "重新计算\"跳过·数据不完整\"的成交（P20）", true),
      new Perm("IB-01", "IB 列表和详情查看", false),
      new Perm("IB-02", "换上级 / 改上级发起（含单个交易账号）", true),
      new Perm("IB-03", "换上级 / 改上级审批", true),
      new Perm("MT-01", "MT5 基础信息查看", false),
      new Perm("MT-02", "立即同步", false),
      new Perm("MT-03", "处理 MT5 提醒", false),
      new Perm("XS-01", "业绩看板查看", false),
      new Perm("XS-02", "写跟进", false),
      new Perm("XS-03", "团队内转移", false),
      new Perm("XS-04", "分配销售、批量改销售", false),
      new Perm("XS-05", "分配规则", false),
      new Perm("XS-06", "跨团队转移", false),
      new Perm("XS-07", "离职交接", true),
      new Perm("FK-01", "加 / 解除限制（限制出金、禁开新账号；冻结佣金见 FY-06）", true),
      new Perm("FK-02", "看限制原因", false),
      new Perm("XT-01", "员工与角色", true),
      new Perm("XT-02", "账户类型（含杠杆档位）", true),
      new Perm("XT-03", "系统参数（含不接受国家名单）", false),
      new Perm("XT-04", "提醒邮箱", true),
      new Perm("XT-05", "应急开关（注册、入金、出金、开户等）", true),
      new Perm("XT-06", "通知模板", true), // ★：第 1 批 D3b V8（PR #19 运维安全审查 🟡1，Amos 2026-12-11 同意）
      new Perm("XT-07", "标签字典", false),
      new Perm("XT-08", "审计日志查看", false),
      new Perm("XT-09", "重置员工 2FA（P26；不能重置自己的）", true));

  public static final Map<String, Perm> BY_CODE;
  static {
    Map<String, Perm> m = new LinkedHashMap<>();
    for (Perm p : ALL) if (m.put(p.code(), p) != null) throw new IllegalStateException("权限点重复：" + p.code());
    BY_CODE = java.util.Collections.unmodifiableMap(m);
  }

  public static final Set<String> CODES = BY_CODE.keySet();

  private Perms() {}
}
