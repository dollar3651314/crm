package app.crm.admin.auth;

import app.crm.admin.api.AdminContext;
import app.crm.admin.api.RequiresPermission;
import app.crm.common.param.SystemParams;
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
 */
@RestController
@RequiresPermission("XT-03")
class SystemParamsController {
  record SaveReq(String value, String reason) {}

  private final SystemParams params;

  SystemParamsController(SystemParams params) {
    this.params = params;
  }

  @GetMapping("/api/admin/settings/params")
  Map<String, Object> list() {
    return Map.of("items", params.list().stream().map(SystemParamsController::item).toList(),
        "limits", Map.of("accountMin", SystemParams.ACCOUNT_LIMIT_MIN, "accountMax", SystemParams.ACCOUNT_LIMIT_MAX,
            "claimMin", SystemParams.CLAIM_MINUTES_MIN, "claimMax", SystemParams.CLAIM_MINUTES_MAX));
  }

  @PutMapping("/api/admin/settings/params/{key}")
  Map<String, Object> save(@PathVariable String key, @RequestBody(required = false) SaveReq r, HttpServletRequest req) {
    AdminContext ctx = AdminContext.of(req);
    String reason = Reasons.check(r == null ? null : r.reason(), "请填写修改原因");
    Reasons.checkChars(reason);
    return item(params.update(key, r == null ? null : r.value(), reason, ctx.staffId(), ctx.name(), ctx.ip()));
  }

  private static Map<String, Object> item(SystemParams.Item i) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("key", i.key());
    m.put("value", i.value());
    m.put("source", i.source().name());
    m.put("updatedAt", i.updatedAt() == null ? null : i.updatedAt().withNano(0).toString().replace('T', ' '));
    if (i.key().equals(SystemParams.EXCLUDED_COUNTRIES)) m.put("codes", List.of(i.value().isEmpty() ? new String[0] : i.value().split(",")));
    return m;
  }
}
