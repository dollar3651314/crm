package app.crm.admin.auth;

import app.crm.admin.api.AdminContext;
import app.crm.admin.api.RequiresPermission;
import app.crm.common.error.BizException;
import app.crm.notify.api.TemplateText;
import app.crm.notify.api.Templates;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * 设置 › 通知模板（说明书 32 的 TZ-3：超管 XT-06 可改，改动进审计，变量不能删；第 1 批 D3b）。要 XT-06（Q4：按权限点，现在只有超管有）。
 * 保存要原因（必填、最多 500 个字、不能有换行和看不见的字）和二次确认；改模板是高危操作（★ 审计 + 固定正文的安全提醒，Q5）。
 */
@RestController
@RequiresPermission("XT-06")
class TemplateController {
  private final Templates templates;

  TemplateController(Templates templates) {
    this.templates = templates;
  }

  record PreviewReq(TemplateText.Draft zh, TemplateText.Draft en) {}

  record SaveReq(TemplateText.Draft zh, TemplateText.Draft en, Integer baseVersion, String reason, Boolean confirm) {}

  /** 固定目录（10 个模板，不分页；PagingEndpointsTest 的 NOT_LIST 里登记） */
  @GetMapping("/api/admin/mail-templates")
  Map<String, Object> list() {
    return Map.of("items", templates.list());
  }

  @GetMapping("/api/admin/mail-templates/{key}")
  Map<String, Object> detail(@PathVariable String key) {
    return templates.detail(key);
  }

  @PostMapping("/api/admin/mail-templates/{key}/preview")
  Map<String, Object> preview(@PathVariable String key, @RequestBody PreviewReq r) {
    return templates.preview(key, r.zh(), r.en());
  }

  @PostMapping("/api/admin/mail-templates/{key}")
  Map<String, Object> save(@PathVariable String key, @RequestBody SaveReq r, HttpServletRequest req) {
    templates.checkEditable(key);
    Reasons.check(r.reason(), "原因必填");
    Reset2faService.checkChars("REASON_INVALID", "原因", r.reason().strip());
    if (!Boolean.TRUE.equals(r.confirm())) throw new BizException(400, "CONFIRM_REQUIRED", "请先勾选二次确认");
    AdminContext ctx = AdminContext.of(req);
    int v = templates.save(new Templates.Editor(ctx.staffId(), ctx.name(), ctx.ip()), key, r.zh(), r.en(), r.baseVersion(), r.reason());
    return Map.of("version", v);
  }
}
