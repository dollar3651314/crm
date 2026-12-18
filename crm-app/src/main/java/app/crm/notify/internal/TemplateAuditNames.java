package app.crm.notify.internal;

import app.crm.common.audit.AuditObjectNames;
import app.crm.notify.api.TemplateKey;
import app.crm.notify.api.Templates;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * 审计日志页里"通知模板"对象的显示名（PR #19 产品审查 🟡3）：原来只显示"通知模板 #STAFF_INVITE"，页面上别处看不到模板键，认不出是哪封信。
 * 返回"中文名 / English name"（前端 auditText 按界面语言取一半）。模板名不是个人信息，谁看都给（只看"资金"类的人本来也看不到模板的审计行）。
 * 不认识的键（以后删掉的模板）不返回，页面照旧显示"#键"。
 */
@Component
class TemplateAuditNames implements AuditObjectNames {
  /** 中文名和英文名之间的分隔，前端按它拆（模板名里没有这串字） */
  static final String SEP = " / ";

  @Override
  public String objectType() {
    return Templates.OBJECT_TYPE;
  }

  @Override
  public Map<String, String> names(Collection<String> ids, boolean superAdmin) {
    Map<String, String> out = new LinkedHashMap<>();
    for (String id : ids) {
      TemplateKey k = TemplateKey.of(id);
      if (k != null) out.put(id, k.nameZh + SEP + k.nameEn);
    }
    return out;
  }
}
