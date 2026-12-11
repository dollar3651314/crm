package archfixture.tpl;

import app.crm.notify.internal.TemplateRepo;
import java.time.LocalDateTime;

/** 反例 ④：别的包里同名的 Templates（简单名一样、全名不一样）调 insert，照样要报（豁免只按全名）。只在测试代码里。 */
public final class Templates {
  private Templates() {}

  public static boolean save(TemplateRepo r) {
    return r.insert("STAFF_INVITE", "zh", 2, "s", "b", 1L, LocalDateTime.now());
  }
}
