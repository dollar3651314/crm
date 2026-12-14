package app.crm.portal;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 编号泄露扫描（{@link ExternalIdLeakContractTest} 用；拆出来是为了把审查的绕过写法逐条写成反例，见 LeakScanTest，PR #31 审查 🟡1～🟡3）。
 * 发现的问题写成一行"类别 位置 细节"放进 found，契约测试拿它和 PENDING 比。
 */
final class LeakScan {
  private LeakScan() {}

  static final JsonMapper JSON = JsonMapper.builder().build();

  /** 类型-日期-序号：旧客户号和所有 DocNo 单号；不分大小写，三段之间可以是连字符、空白或什么都不写（前后不能紧挨字母数字） */
  static final Pattern SEQUENTIAL = Pattern.compile("(?<![A-Za-z0-9])[A-Za-z]{2,3}[-\\s\\u00A0]?\\d{6}[-\\s\\u00A0]?\\d{6,}(?![0-9])");
  static final Pattern UUID32 = Pattern.compile("[0-9a-f]{32}");

  /**
   * 名字像内部 id（🟡2）：不分大小写，以 id 或 ids 结尾（{@code id}、{@code customerId}、{@code ownerSalesID}、{@code customer_id}、{@code X-Customer-Id}、
   * {@code customerIds}）。宁可误报：{@code valid}、{@code paid} 这种英文词也会报，真碰上了换个名字。
   */
  static boolean idName(String name) {
    String n = name.toLowerCase(Locale.ROOT);
    return n.endsWith("id") || n.endsWith("ids");
  }

  /** 追踪号（traceId 键、X-Trace-Id 头）：值是每个请求随机的 32 位十六进制，不是内部 id */
  static boolean traceName(String name) {
    String n = name.toLowerCase(Locale.ROOT).replaceAll("[^a-z]", "");
    return n.equals("traceid") || n.equals("xtraceid");
  }

  /**
   * 比对客户号前把文本规范化（🟡3）：兼容字符折成普通字符（全角）、转大写、去掉一切不是字母数字的字符（空格、连字符、点、斜杠……）。
   * 小写、连字符 / 空格 / 别的符号分段的写法都折成同一个样子。
   */
  static String norm(String s) {
    return Normalizer.normalize(s, Normalizer.Form.NFKC).toUpperCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N}]", "");
  }

  /** 一段文字：日期序号编号、不是本人的客户号 */
  static void scanText(String where, String text, Long self, Map<Long, String> nos, Set<String> found) {
    if (text == null || text.isEmpty()) return;
    if (SEQUENTIAL.matcher(text).find()) found.add("SEQUENTIAL " + where);
    String t = norm(text);
    for (var e : nos.entrySet()) {
      if (e.getKey().equals(self)) continue;
      if (t.contains(norm(e.getValue()))) found.add("OTHER_NO " + where);
    }
  }

  /** JSON：键名像内部 id、字符串值按文本扫；对象、数组、顶层是什么都扫 */
  static void scanJson(String endpoint, JsonNode n, Long self, Map<Long, String> nos, Set<String> found) {
    if (n.isObject()) {
      for (var e : n.properties()) {
        String k = e.getKey();
        if (traceName(k)) {
          if (!e.getValue().isNull() && !(e.getValue().isString() && UUID32.matcher(e.getValue().asString()).matches())) {
            found.add("KEY " + endpoint + " " + k + " 不是随机 UUID");
          }
        } else if (idName(k)) {
          found.add("KEY " + endpoint + " " + k);
        }
        scanText(endpoint, k, self, nos, found);
        scanJson(endpoint, e.getValue(), self, nos, found);
      }
    } else if (n.isArray()) {
      for (JsonNode x : n) scanJson(endpoint, x, self, nos, found);
    } else if (!n.isNull()) {
      scanText(endpoint, n.isString() ? n.asString() : n.toString(), self, nos, found);
    }
  }

  /** 响应正文（🟡2）：先整段按文本扫（不是 JSON 的也扫），能按 JSON 解析的再按 JSON 扫键名（顶层是数组、字符串也扫） */
  static void scanBody(String endpoint, String body, Long self, Map<Long, String> nos, Set<String> found) {
    if (body == null || body.isBlank()) return;
    scanText(endpoint, body, self, nos, found);
    JsonNode n;
    try {
      n = JSON.readTree(body);
    } catch (JacksonException e) {
      return;
    }
    if (n != null && !n.isMissingNode()) scanJson(endpoint, n, self, nos, found);
  }

  /** 响应头（🟡3）：所有头都扫，不用白名单；头名像内部 id 的报（X-Trace-Id 例外，但值必须是随机 UUID），头名和值都按文本扫 */
  static void scanHeaders(String endpoint, MockHttpServletResponse res, Long self, Map<Long, String> nos, Set<String> found) {
    for (String h : res.getHeaderNames()) {
      List<String> values = res.getHeaders(h);
      if (traceName(h)) {
        for (String v : values) if (!UUID32.matcher(v).matches()) found.add("HEADER " + endpoint + " " + h + " 不是随机 UUID");
      } else if (idName(h)) {
        found.add("HEADER_KEY " + endpoint + " " + h);
      }
      scanText("HEADER " + endpoint + " " + h, h, self, nos, found);
      for (String v : values) scanText("HEADER " + endpoint + " " + h, v, self, nos, found);
    }
  }

  /** 路由表里的门户接口：endpoints 是"方法 路径"；noMethod 是没写 HTTP 方法的路径（🟡1：什么方法都接，清单查不全，直接判红） */
  record Portal(Set<String> endpoints, Set<String> noMethod) {}

  static Portal portal(Iterable<RequestMappingInfo> infos) {
    Set<String> out = new TreeSet<>();
    Set<String> noMethod = new TreeSet<>();
    for (RequestMappingInfo info : infos) {
      for (String path : info.getPatternValues()) {
        if (!path.startsWith("/api/portal")) continue;
        var methods = info.getMethodsCondition().getMethods();
        if (methods.isEmpty()) noMethod.add(path);
        for (var m : methods) out.add(m.name() + " " + path);
      }
    }
    return new Portal(out, noMethod);
  }

  /** 模板里的变量名（{名字}） */
  static final Pattern VAR = Pattern.compile("\\{([A-Za-z][A-Za-z0-9_]*)\\}");

  /**
   * 邮件里不是本人的客户号落在模板的哪个变量里（🟡5：PENDING 拆细到模板和变量）。按模板原文造一个正则：字面部分原样、每个变量换成一个分组
   * （不跨行），在邮件正文里找；分组里规范化后含这个号的，就是那个变量。号出现在模板字面里记成 "（模板原文）"，在固定结尾等模板之外记 "（模板外）"；模板对不上邮件（模板改了）记 "?"——
   * 和 PENDING 对不上，契约测试会红，逼着人去看。
   */
  static Set<String> varsHolding(List<String> templateParts, String mailText, String no) {
    Set<String> out = new LinkedHashSet<>();
    String text = mailText.replace("\r\n", "\n");
    String target = norm(no);
    boolean anyMatched = false;
    for (String part : templateParts) {
      if (part == null || part.isBlank()) continue;
      List<String> names = new ArrayList<>();
      StringBuilder re = new StringBuilder();
      Matcher m = VAR.matcher(part);
      int last = 0;
      while (m.find()) {
        re.append(Pattern.quote(part.substring(last, m.start()))).append("([^\\n]*?)");
        names.add(m.group(1));
        last = m.end();
      }
      String tail = part.substring(last);
      if (!names.isEmpty() && tail.isEmpty()) re.replace(re.length() - "([^\\n]*?)".length(), re.length(), "([^\\n]*)");
      re.append(Pattern.quote(tail));
      Matcher mm = Pattern.compile(re.toString()).matcher(text);
      while (mm.find()) {
        anyMatched = true;
        boolean inVar = false;
        for (int g = 1; g <= names.size(); g++) {
          if (norm(mm.group(g)).contains(target)) {
            out.add(names.get(g - 1));
            inVar = true;
          }
        }
        if (!inVar && norm(mm.group()).contains(target)) out.add("（模板原文）");
      }
    }
    if (!anyMatched) out.add("?");
    else if (out.isEmpty()) out.add("（模板外）");
    return out;
  }
}
