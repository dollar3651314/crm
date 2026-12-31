package app.crm.admin.auth;

import app.crm.admin.api.AdminContext;
import app.crm.admin.api.RequiresPermission;
import app.crm.common.audit.Audit;
import app.crm.common.audit.Audit.Actor;
import app.crm.common.audit.Audit.Entry;
import app.crm.common.error.BizException;
import app.crm.common.param.SystemParams;
import app.crm.notify.api.MailVars;
import app.crm.notify.api.TemplateKey;
import app.crm.notify.api.TemplateMailer;
import jakarta.servlet.http.HttpServletRequest;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * 设置 › 系统参数（crm-proto-gap#1 第 4 项，原型 settings 的 params 页；XT-03"系统参数（含不接受国家名单）"）：
 * 列出后台能改的参数（现在的值、来源：后台 / .env / 默认、最后改的时刻），一次改一个，要原因（{@link Reasons}），校验和高危审计在 {@link SystemParams#update}。
 * 出金的几项（单笔下限 / 上限、每日上限等）已经在"应急开关 › 出金设置"（XT-05），页面只展示并链过去，不在这里改。
 * <p><b>只有超管</b>（#225 审查 🔴1，原型 settings 系统参数页只对超管显示）：XT-03 不是 ★，能编辑角色的人能把它分给自定义角色，
 * 所以读和改都另外判 {@code ctx.superAdmin()}：非超管哪怕有 XT-03 也 403，并单独记一条"越权访问"（同模拟邮箱页、后台拦截器的写法）。
 * <p>防覆盖（crm-sysparam-fix#1）：列表每行回 {@code version}，保存必须带回，对不上 409 {@code PARAM_STALE}；{@code limits.allowEmptyCountries}
 * 告诉页面能不能把不接受的国家设成空（非生产才行）。
 * <p>N13 单笔大额门槛、当天累计每档、不接受的国家这三项值真的变了，同一事务发安全提醒"系统参数被改"给 SECURITY_ALERT_EMAILS + 全部在职超管（#225 审查 🟡1）。
 */
@RestController
@RequiresPermission("XT-03")
class SystemParamsController {
  /** version：页面读到的版本号（必填，0 = 当时还没有这一行；crm-sysparam-fix#1）；confirmEmpty：把不接受的国家设成空时的二次确认 */
  record SaveReq(String value, String reason, Long version, Boolean confirmEmpty) {}

  /** 改了要发安全提醒的几项（钱和风控相关） */
  static final Map<String, String[]> ALERT_KEYS = Map.of(
      SystemParams.LARGE_AMOUNT, new String[] {"单笔大额门槛", "Single large-amount threshold"},
      SystemParams.LARGE_TIER, new String[] {"审批人当天累计每档", "Approver daily cumulative tier"},
      SystemParams.EXCLUDED_COUNTRIES, new String[] {"不接受的国家 / 地区", "Excluded countries / regions"});

  private final SystemParams params;
  private final Audit audit;
  private final StaffAuthRepo staff;
  private final TemplateMailer mailer;

  SystemParamsController(SystemParams params, Audit audit, StaffAuthRepo staff, TemplateMailer mailer) {
    this.params = params;
    this.audit = audit;
    this.staff = staff;
    this.mailer = mailer;
  }

  /** 非超管 → 单独事务记"越权访问"（不随业务回滚），403 */
  private void superOnly(AdminContext ctx, String api) {
    if (ctx.superAdmin()) return;
    audit.writeAlone(new Entry(Actor.staff(ctx.staffId(), ctx.name()), AdminAuthService.CATEGORY, null, null, "越权访问", null, null,
        Map.of("api", api, "perm", "超管"), ctx.ip(), null, false));
    throw new BizException(403, "FORBIDDEN", "没有权限：系统参数只给超管");
  }

  @GetMapping("/api/admin/settings/params")
  Map<String, Object> list(HttpServletRequest req) {
    superOnly(AdminContext.of(req), "GET /api/admin/settings/params");
    return Map.of("items", params.list().stream().map(SystemParamsController::item).toList(),
        "limits", Map.of("accountMin", SystemParams.ACCOUNT_LIMIT_MIN, "accountMax", SystemParams.ACCOUNT_LIMIT_MAX,
            "claimMin", SystemParams.CLAIM_MINUTES_MIN, "claimMax", SystemParams.CLAIM_MINUTES_MAX, "allowEmptyCountries", params.allowEmptyCountries(),
            // crm-a-batch#1#9：注册按地址上限的范围（每小时的不能大于每天的，后端另核）
            "regMin", SystemParams.REGISTER_IP_MIN, "regHourMax", SystemParams.REGISTER_IP_HOUR_MAX, "regDayMax", SystemParams.REGISTER_IP_DAY_MAX));
  }

  @PutMapping("/api/admin/settings/params/{key}")
  Map<String, Object> save(@PathVariable String key, @RequestBody(required = false) SaveReq r, HttpServletRequest req) {
    AdminContext ctx = AdminContext.of(req);
    superOnly(ctx, "PUT /api/admin/settings/params/{key}");
    String reason = Reasons.check(r == null ? null : r.reason(), "请填写修改原因");
    Reasons.checkChars(reason);
    if (r.version() == null || r.version() < 0) throw new BizException(400, "VERSION_REQUIRED", "缺版本号：请刷新页面后再改");
    return item(params.update(key, r.value(), reason, r.version(), Boolean.TRUE.equals(r.confirmEmpty()), ctx.staffId(), ctx.name(), ctx.ip(), (k, before, after, why) -> {
      String[] name = ALERT_KEYS.get(k);
      if (name == null) return;
      mailer.alertAlso(TemplateKey.PARAM_CHANGED, staff.activeSuperAdminEmails(), MailVars.of().put("operator", ctx.name()).put("param", name[0], name[1])
          .put("before", shown(before)[0], shown(before)[1]).put("after", shown(after)[0], shown(after)[1]).put("reason", why));
    }));
  }

  /** 提醒信里的值：空的不接受国家写成"不排除任何国家"，不留一个空白 */
  static String[] shown(String v) {
    return v == null || v.isEmpty() ? new String[] {"空（不排除任何国家 / 地区）", "empty (no country / region excluded)"} : new String[] {v, v};
  }

  private static Map<String, Object> item(SystemParams.Item i) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("key", i.key());
    m.put("value", i.value());
    m.put("source", i.source().name());
    m.put("updatedAt", i.updatedAt() == null ? null : i.updatedAt().withNano(0).toString().replace('T', ' '));
    m.put("version", i.version());
    if (i.key().equals(SystemParams.EXCLUDED_COUNTRIES)) m.put("codes", List.of(i.value().isEmpty() ? new String[0] : i.value().split(",")));
    return m;
  }
}
