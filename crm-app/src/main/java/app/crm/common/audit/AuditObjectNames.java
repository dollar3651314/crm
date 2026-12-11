package app.crm.common.audit;

import java.util.Collection;
import java.util.Map;

/**
 * 审计日志页"对象"一栏的显示名（PR #18 产品审查 🔴1）：库里只存对象类型 + 内部编号（staff · 12），页面要显示员工名字、APR- 单号。
 * 每种对象类型由它所属的模块实现一个（common 不能依赖业务模块，所以反过来由模块登记）；{@link AuditQuery} 按类型分组、每种类型一条
 * {@code WHERE id IN (...)} 批量查（不按行逐条查）。
 *
 * <p><b>数据范围</b>：{@code superAdmin} 为 false 时（只能看"资金"类的人），实现只返回看审计这一行本来就能知道的编号类信息，
 * 不返回这个人在别处看不到的名字（例如员工姓名、角色名）；拿不准就不返回，页面显示"类型 #编号"。
 * 他能看到的名字只有资金类记录的经办人名字（Amos 2026-12-11 的一条规则，见 {@link AuditQuery} 类注释）。
 */
public interface AuditObjectNames {
  /** 对应 audit_log.object_type 的值（staff、approval……） */
  String objectType();

  /** 编号 → 显示名；查不到的不放进结果 */
  Map<String, String> names(Collection<String> ids, boolean superAdmin);

  /** 把字符串编号转成数字，不是数字的丢掉（audit_log.object_id 是字符串） */
  static java.util.List<Long> numericIds(Collection<String> ids) {
    java.util.List<Long> out = new java.util.ArrayList<>();
    for (String s : ids) {
      if (s != null && s.matches("\\d{1,18}")) out.add(Long.parseLong(s));
    }
    return out;
  }
}
