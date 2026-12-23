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

  /** 单号三段之间认的分隔符：连字符、下划线、点、斜杠、空白、不换行空格（B1 核对 🟡2 加了 {@code _./}） */
  static final String SEP = "[-_./\\s\\u00A0]";

  /**
   * 类型-日期-序号：旧客户号和所有 DocNo 单号（前后不能紧挨字母数字）。两种写法（B1 核对 🟡5）：
   * <ul>
   *   <li>前缀大写：分隔符可以不写（{@code KH261209000001}、{@code KH-261209-000001}）；</li>
   *   <li>前缀小写或大小写混写：三段之间必须有分隔符（{@code kh-261209-000001}、{@code Kh_261209_000001}）。</li>
   * </ul>
   * 为什么不再"不分大小写、分隔符可以不写"：会话、推广 Cookie 的令牌是小写十六进制，开头碰上 2～3 个 a～f 再跟 12 位数字就误报
   * （约两千分之一，契约测试偶发红）。小写又不带分隔符的旧号（{@code kh261209000001}）因此认不出，写在 LeakScanTest 文件头"查不到"里。
   */
  static final Pattern SEQUENTIAL = Pattern.compile("(?<![A-Za-z0-9])(?:[A-Z]{2,3}" + SEP + "?\\d{6}" + SEP + "?\\d{6,}|[A-Za-z]{2,3}" + SEP
      + "\\d{6}" + SEP + "\\d{6,})(?![0-9])");
  static final Pattern UUID32 = Pattern.compile("[0-9a-f]{32}");

  /**
   * 名字像内部 id（🟡2）：不分大小写，以 id 或 ids 结尾（{@code id}、{@code customerId}、{@code ownerSalesID}、{@code customer_id}、{@code X-Customer-Id}、
   * {@code customerIds}）。宁可误报：{@code valid}、{@code paid} 这种英文词也会报，真碰上了换个名字。
   */
  static boolean idName(String name) {
    String n = name.toLowerCase(Locale.ROOT);
    return n.endsWith("id") || n.endsWith("ids");
  }

  /**
   * 客户提交时自带的请求编号（#165 复审：方案 A）：键名正好是 requestId，而且值<b>等于这条契约测试自己发过的某个请求编号</b>才放过。
   * 服务端生成的值（哪怕长得像请求编号，例如 r-1234）、数字、对象数组、别的键名写法，照样按"键名像内部 id"报
   */
  static boolean clientRequestId(String name, JsonNode v, Set<String> sentRequestIds) {
    return name.equals("requestId") && v.isString() && sentRequestIds.contains(v.asString());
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

  /**
   * URL 解码（B1 核对 🟡2）：{@code %43%38…}、{@code C8M3%2DQZ7K} 这种写法先解开再比对；最多解 3 层（{@code %2543} 解两次才是 C），
   * 解不开（半截的 {@code %}）就停在上一层。返回原文和每一层解出来的文字。
   */
  static List<String> decodings(String text) {
    List<String> out = new ArrayList<>();
    out.add(text);
    String cur = text;
    for (int i = 0; i < 3 && cur.indexOf('%') >= 0; i++) {
      String next;
      try {
        next = java.net.URLDecoder.decode(cur.replace("+", "%2B"), java.nio.charset.StandardCharsets.UTF_8);
      } catch (IllegalArgumentException e) {
        break;
      }
      if (next.equals(cur)) break;
      out.add(next);
      cur = next;
    }
    return out;
  }

  /** 一段文字：日期序号编号、不是本人的客户号（原文和 URL 解码后的每一层都看） */
  static void scanText(String where, String text, Long self, Map<Long, String> nos, Set<String> found) {
    if (text == null || text.isEmpty()) return;
    for (String layer : decodings(text)) scanLayer(where, layer, self, nos, found);
  }

  private static void scanLayer(String where, String text, Long self, Map<Long, String> nos, Set<String> found) {
    if (SEQUENTIAL.matcher(text).find()) found.add("SEQUENTIAL " + where);
    String t = norm(text);
    for (var e : nos.entrySet()) {
      if (e.getKey().equals(self)) continue;
      if (t.contains(norm(e.getValue()))) found.add("OTHER_NO " + where);
    }
  }

  /** JSON：键名像内部 id、字符串值按文本扫；对象、数组、顶层是什么都扫 */
  static void scanJson(String endpoint, JsonNode n, Long self, Map<Long, String> nos, Set<String> found) {
    scanJson(endpoint, n, self, nos, Set.of(), found);
  }

  /** 同上；sentRequestIds：契约测试自己发过的请求编号（只有回应里 requestId 的值等于其中之一才放过） */
  static void scanJson(String endpoint, JsonNode n, Long self, Map<Long, String> nos, Set<String> sentRequestIds, Set<String> found) {
    if (n.isObject()) {
      for (var e : n.properties()) {
        String k = e.getKey();
        if (traceName(k)) {
          if (!e.getValue().isNull() && !(e.getValue().isString() && UUID32.matcher(e.getValue().asString()).matches())) {
            found.add("KEY " + endpoint + " " + k + " 不是随机 UUID");
          }
        } else if (clientRequestId(k, e.getValue(), sentRequestIds)) {
          // 客户自己提交时带的请求编号（Q6 A：门户按 requestId 认出金单，不显示单号）：不是我们生成的编号；值照样按文本扫
        } else if (idName(k)) {
          found.add("KEY " + endpoint + " " + k);
        }
        scanText(endpoint, k, self, nos, found);
        scanJson(endpoint, e.getValue(), self, nos, sentRequestIds, found);
      }
    } else if (n.isArray()) {
      for (JsonNode x : n) scanJson(endpoint, x, self, nos, sentRequestIds, found);
    } else if (!n.isNull()) {
      scanText(endpoint, n.isString() ? n.asString() : n.toString(), self, nos, found);
    }
  }

  /** 响应正文（🟡2）：先整段按文本扫（不是 JSON 的也扫），能按 JSON 解析的再按 JSON 扫键名（顶层是数组、字符串也扫） */
  static void scanBody(String endpoint, String body, Long self, Map<Long, String> nos, Set<String> found) {
    scanBody(endpoint, body, self, nos, Set.of(), found);
  }

  /** 同上；sentRequestIds 见 {@link #clientRequestId} */
  static void scanBody(String endpoint, String body, Long self, Map<Long, String> nos, Set<String> sentRequestIds, Set<String> found) {
    if (body == null || body.isBlank()) return;
    scanText(endpoint, body, self, nos, found);
    JsonNode n;
    try {
      n = JSON.readTree(body);
    } catch (JacksonException e) {
      return;
    }
    if (n != null && !n.isMissingNode()) scanJson(endpoint, n, self, nos, sentRequestIds, found);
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

  /**
   * 函数式路由（{@code RouterFunction}，B1 核对 🟡1）：门户路径上不许有。{@link #portal} 只看注解路由表，函数式路由不在里面，
   * 契约测试的"每个门户接口都调到"管不到它，所以直接禁。返回每条可能落到 {@code /api/portal} 的路由的说明；
   * 看不出路径的（自定义谓词、或 / 非、静态资源、不认识的路由）一律算——宁可误报。
   */
  static List<String> functionalPortalRoutes(org.springframework.web.servlet.function.RouterFunction<?> fn) {
    List<String> bad = new ArrayList<>();
    java.util.Deque<List<String>> prefixes = new java.util.ArrayDeque<>();
    prefixes.push(List.of(""));
    fn.accept(new org.springframework.web.servlet.function.RouterFunctions.Visitor() {
      @Override
      public void startNested(org.springframework.web.servlet.function.RequestPredicate p) {
        List<String> inner = paths(p);
        List<String> next = new ArrayList<>();
        for (String outer : prefixes.peek()) {
          if (outer == null || inner == null || inner.isEmpty()) next.add(null);
          else for (String i : inner) next.add(outer + i);
        }
        prefixes.push(next);
      }

      @Override
      public void endNested(org.springframework.web.servlet.function.RequestPredicate p) {
        prefixes.pop();
      }

      @Override
      public void route(org.springframework.web.servlet.function.RequestPredicate p, org.springframework.web.servlet.function.HandlerFunction<?> h) {
        List<String> own = paths(p);
        for (String outer : prefixes.peek()) {
          if (outer == null || own == null || own.isEmpty()) {
            bad.add("看不出路径 " + p);
            continue;
          }
          for (String o : own) if (mayHitPortal(outer + o)) bad.add("门户路径 " + outer + o);
        }
      }

      @Override
      public void resources(java.util.function.Function<org.springframework.web.servlet.function.ServerRequest,
          java.util.Optional<org.springframework.core.io.Resource>> f) {
        bad.add("静态资源路由 " + f);
      }

      @Override
      public void attributes(Map<String, Object> attributes) {}

      @Override
      public void unknown(org.springframework.web.servlet.function.RouterFunction<?> r) {
        bad.add("不认识的路由 " + r);
      }
    });
    return bad;
  }

  /** 谓词里的路径；有"或""非"、不认识的谓词就回 null（看不出来） */
  static List<String> paths(org.springframework.web.servlet.function.RequestPredicate p) {
    List<String> out = new ArrayList<>();
    boolean[] unclear = {false};
    p.accept(new org.springframework.web.servlet.function.RequestPredicates.Visitor() {
      public void method(Set<org.springframework.http.HttpMethod> methods) {}
      public void path(String pattern) { out.add(pattern); }
      public void pathExtension(String extension) {}
      public void header(String name, String value) {}
      public void param(String name, String value) {}
      public void version(String version) {}
      public void startAnd() {}
      public void and() {}
      public void endAnd() {}
      public void startOr() { unclear[0] = true; }
      public void or() { unclear[0] = true; }
      public void endOr() { unclear[0] = true; }
      public void startNegate() { unclear[0] = true; }
      public void endNegate() { unclear[0] = true; }
      public void unknown(org.springframework.web.servlet.function.RequestPredicate x) { unclear[0] = true; }
    });
    return unclear[0] ? null : out;
  }

  /** 路径模式可能落到 /api/portal：取第一个通配（{@code { * ?}）之前的字面部分，不分大小写，它以 /api/portal 开头，或者还能长成 /api/portal */
  static boolean mayHitPortal(String pattern) {
    String lit = pattern.toLowerCase(Locale.ROOT);
    for (char c : new char[] {'{', '*', '?'}) {
      int i = lit.indexOf(c);
      if (i >= 0) lit = lit.substring(0, i);
    }
    boolean wild = lit.length() < pattern.length();
    return lit.startsWith("/api/portal") || (wild && "/api/portal".startsWith(lit));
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
