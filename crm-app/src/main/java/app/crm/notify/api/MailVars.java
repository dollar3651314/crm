package app.crm.notify.api;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 一封模板邮件的变量值（第 1 批 D3b）。值原样放进来，渲染时一律先过 {@code SafeText.visible} 再按 {@link TemplateKey#VAR_MAX} 截短——
 * 调用的地方不要自己转义（转两次反斜杠会翻倍，MailEscapeTest 核对）。中英文值不一样的（例如权限点用"、"还是", "连）用 {@link #put(String, String, String)}。
 */
public final class MailVars {
  private final Map<String, List<String>> values = new LinkedHashMap<>();

  public static MailVars of() {
    return new MailVars();
  }

  public MailVars put(String name, Object value) {
    String v = String.valueOf(value);
    values.put(name, List.of(v, v));
    return this;
  }

  public MailVars put(String name, String zh, String en) {
    values.put(name, List.of(String.valueOf(zh), String.valueOf(en)));
    return this;
  }

  /** lang 是 zh / en；没给的变量返回 null */
  public String get(String name, String lang) {
    List<String> v = values.get(name);
    return v == null ? null : v.get("en".equals(lang) ? 1 : 0);
  }

  public java.util.Set<String> names() {
    return values.keySet();
  }

  /** 预览用：每个变量填样例值 */
  static MailVars sample(TemplateKey key) {
    MailVars m = new MailVars();
    for (String n : key.vars()) {
      List<String> s = TemplateKey.SAMPLE.get(n);
      m.put(n, s.get(0), s.get(1));
    }
    return m;
  }
}
