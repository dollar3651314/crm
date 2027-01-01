package app.crm.notify.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 模板文字检查 {@link TemplateText#check} 的网址规则和渲染上限（PR #19 测试审查 🔴1、🟡4；纯单元测试，不起 Spring）。
 * 名单逐条来自审查报告：漏网的都要报 LINK，误报的都要能保存。
 */
class TemplateTextTest {
  /** 查一段正文（E49_ALERT 的正文：变量 operator、staffId、reason、email） */
  static TemplateText.Problem body(String s) {
    return TemplateText.checkOne(TemplateKey.E49_ALERT, s, false);
  }

  static final List<String> MISSES = List.of("Evil.Zone", "evil.Zone", "192.168.1.10/login", "1.2.3.4", "пример.рф", "例子.com", "例子.中国",
      "x@EVIL.ZONE", "EVIL.GOV", "evil.EDU", "evil.MOBI", "EVIL.TK", "EVIL.LOL", "ｅｖｉｌ．ｃｏｍ", "evil{reason}.com",
      // PR #19 第 3 轮复审 🟡1：上一轮改成只认列表里的顶级域名后，这些小写的冷门顶级域名、和文件扩展名同形的都放过了；第 2 轮审定的"点 + 小写字母一律算"恢复后照拦
      "evil.me", "crm-login.in", "verify.to", "secure.us", "account.it", "paypaz-support.help", "login.email", "crm.security", "admin.support", "evil.cam",
      "evil.network", "evil.bank", "crm-admin.sh", "reset.md", "EVIL.HELP", "ｒｅｓｅｔ．ｍｄ", "evil.Me.com");
  static final List<String> STILL_BLOCKED = List.of("EVIL.NET.", "xn--80ak6aa92e.com", "evil.COM", "evil.Co", "evil.App", "bit.ly/abc", "T.CO/abc",
      "mailto:x@evil.com", "https://a.b", "www.example", "evil.com", "crm.app",
      // 第 3 轮测试审查当误报列的"漏了空格的英文"：和第 2 轮产品审定的规则冲突，按审定的规则照拦（产品接受这类误报，写在项目地图）
      "ok.thanks", "Hi.you", "done.next", "etc.and", "end.so", "email.no", "ID.me");
  static final List<String> FALSE_POSITIVES = List.of("Node.js", "README.md", "CHANGELOG.md", "INSTALL.sh", "renewal.log", "certbot.timer", "Go.Live",
      "evil。com", "v1.2.3", "版本 2.0.1", "3.14", "a.b.c", "config.yml", "data.json", "notes.txt", "FAQ.TXT", "Support.If not you", "Thanks.Coming soon",
      // 第 3 轮复审 🟢2：编号后面跟中文地名、两个大写开头的词中间漏了空格
      "负责区域：1.中国 2.香港", "Saved.Work");

  @Test
  @DisplayName("审查报告里漏网的网址都报 LINK：首字母大写和全大写的冷门顶级域名、IP 地址、非英文域名、全角字母、变量挖掉后连起来的")
  void 漏网的都报() {
    for (String s : MISSES) {
      assertThat(body("请看 " + s + " 处理")).as(s).isNotNull().extracting(TemplateText.Problem::code).isEqualTo("LINK");
    }
  }

  @Test
  @DisplayName("原来就拦的照拦（含 crm.app；漏了空格的小写英文 ok.thanks、ID.me 按第 2 轮审定的「点 + 小写字母一律算」照拦，产品接受的误判，写进项目地图）")
  void 原来拦的照拦() {
    for (String s : STILL_BLOCKED) {
      assertThat(body("请看 " + s + " 处理")).as(s).isNotNull().extracting(TemplateText.Problem::code).isEqualTo("LINK");
    }
  }

  @Test
  @DisplayName("误报都能保存：紧挨在文件名后面的扩展名（Node.js、renewal.log、README.md）、两个大写开头的词、版本号、中文句号、编号后面的中文地名")
  void 误报的都放行() {
    for (String s : FALSE_POSITIVES) {
      assertThat(body("请看 " + s + " 处理")).as(s).isNull();
    }
  }

  @Test
  @DisplayName("渲染上限：变量按最长的值算；主题 {reason} 写 2 次（2 × 501 > 1000）、正文 {reason} 写 40 次（40 × 501 > 20000）报 TOO_LONG_RENDERED，少一次能保存")
  void 渲染上限() {
    assertThat(TemplateText.worstValue("reason")).isEqualTo(501);
    assertThat(TemplateText.worstValue("staffId")).isEqualTo(201);
    TemplateText.Problem p = TemplateText.checkOne(TemplateKey.E49_ALERT, "{reason}{reason}", true);
    assertThat(p).isNotNull();
    assertThat(p.code()).isEqualTo("TOO_LONG_RENDERED");
    assertThat(p.detail()).isEqualTo("1000");
    // 501 + 129 + 201 + 169 = 1000（原文 196 个字，没超 200）
    assertThat(TemplateText.checkOne(TemplateKey.E49_ALERT, "{reason}{operator}{staffId}" + "a".repeat(169), true)).isNull();
    assertThat(TemplateText.checkOne(TemplateKey.E49_ALERT, "{reason}{operator}{staffId}" + "a".repeat(170), true)).extracting(TemplateText.Problem::code).isEqualTo("TOO_LONG_RENDERED");
    assertThat(body("{reason}".repeat(39))).isNull();
    assertThat(body("{reason}".repeat(40))).extracting(TemplateText.Problem::code, TemplateText.Problem::detail).containsExactly("TOO_LONG_RENDERED", "20000");
  }

  @Test
  @DisplayName("文件名放行只认扩展名：本身是真顶级域名的 md、sh 还要前面是全大写的文件名；带多个点的不算文件名")
  void 文件名放行() {
    assertThat(TemplateText.fileName("renewal.log")).isTrue();
    assertThat(TemplateText.fileName("Node.JS")).isTrue();
    assertThat(TemplateText.fileName("README.md")).isTrue();
    assertThat(TemplateText.fileName("reset.md")).isFalse();
    assertThat(TemplateText.fileName("Readme.md")).isFalse();
    assertThat(TemplateText.fileName("crm-admin.sh")).isFalse();
    assertThat(TemplateText.fileName("evil.com")).isFalse();
    assertThat(TemplateText.fileName("a.b.log")).isFalse();
    assertThat(TemplateText.fileName("www.")).isFalse();
    // 前面放行了文件名，后面的网址照样找得到
    assertThat(body("看 renewal.log 再打开 evil.me")).extracting(TemplateText.Problem::detail).isEqualTo("evil.me");
  }

  @Test
  @DisplayName("文件扩展名不进「常见顶级域名」名单（拼正则时也再滤一遍）；是不是网址由小写规则管，文件名靠 fileName 放行")
  void 文件扩展名不是顶级域名() {
    assertThat(TemplateText.alt(List.of("com", "md", "io", "log"))).isEqualTo("com|io");
    assertThat(TemplateText.TLDS()).doesNotContainAnyElementsOf(TemplateText.FILE_EXTENSIONS);
    assertThat(TemplateText.WORD_TLDS()).doesNotContainAnyElementsOf(TemplateText.FILE_EXTENSIONS);
  }

  @Test
  @DisplayName("PR #23 联合审查 🟢 验证码类的信主题里不许放 {code}：STAFF_CODE、CUST_CODE 中英文都报 CODE_IN_SUBJECT（只报主题）；正文里放、别的信不受影响")
  void 验证码不许放主题() {
    for (TemplateKey k : List.of(TemplateKey.STAFF_CODE, TemplateKey.CUST_CODE)) {
      String body = k == TemplateKey.CUST_CODE ? "验证码 {code}，{minutes} 分钟内有效。" : "验证码 {code}";
      assertThat(TemplateText.check(k, new TemplateText.Draft("验证码 {code}", body), new TemplateText.Draft("Code", body)))
          .containsOnlyKeys("zh.subject").extractingByKey("zh.subject").extracting(TemplateText.Problem::code, TemplateText.Problem::detail)
          .containsExactly("CODE_IN_SUBJECT", "code");
      assertThat(TemplateText.check(k, new TemplateText.Draft("验证码", body), new TemplateText.Draft("{code}", body))).containsOnlyKeys("en.subject");
      assertThat(TemplateText.check(k, new TemplateText.Draft("验证码", body), new TemplateText.Draft("Code", body))).as("正文里放照常能过").isEmpty();
    }
    // 只有这两种信受这条规则管
    assertThat(TemplateText.CODE_KEYS).containsExactlyInAnyOrder(TemplateKey.STAFF_CODE, TemplateKey.CUST_CODE);
  }

  @Test
  @DisplayName("固定结尾算进上限：员工模板正文的最坏长度加上空行和固定结尾（中文 2 + 15 字）；安全提醒模板没有固定结尾、整份不能改")
  void 固定结尾算进上限() {
    String tail = TemplateKey.STAFF_CODE.fixedTail("zh");
    assertThat(tail).isEqualTo("不是你本人操作请马上联系超管。");
    int left = 20000 - 99 * TemplateText.worstValue("code") - TemplateText.TAIL_SEP.length() - tail.codePointCount(0, tail.length());
    String ok = "{code}".repeat(99) + "字".repeat(left);
    assertThat(TemplateText.checkOne(TemplateKey.STAFF_CODE, ok, false, "zh")).isNull();
    assertThat(TemplateText.checkOne(TemplateKey.STAFF_CODE, ok + "字", false, "zh")).extracting(TemplateText.Problem::code, TemplateText.Problem::detail)
        .containsExactly("TOO_LONG_RENDERED", "20000");
    // 不带语言（老的三参数入口）不算结尾，所以同一段能过：证明上面那条是结尾算进去才报的
    assertThat(TemplateText.checkOne(TemplateKey.STAFF_CODE, ok + "字", false)).isNull();
    // 主题不加结尾
    assertThat(TemplateText.checkOne(TemplateKey.STAFF_CODE, "{code}", true, "zh")).isNull();
    assertThat(TemplateText.check(TemplateKey.STAFF_CODE, new TemplateText.Draft("验证码", ok + "字"), new TemplateText.Draft("Code", "Your code {code}")))
        .containsOnlyKeys("zh.body");
    assertThat(TemplateText.withTail(TemplateKey.STAFF_CODE, "正文", "en")).isEqualTo("正文\n\nIf this was not you, contact a super admin immediately.");
    assertThat(TemplateText.withTail(TemplateKey.E49_ALERT, "正文", "zh")).isEqualTo("正文");
    assertThat(TemplateKey.E49_ALERT.fixedTail("zh")).isNull();
    assertThat(java.util.Arrays.stream(TemplateKey.values()).filter(TemplateKey::editable).map(TemplateKey::name))
        .containsExactlyInAnyOrder("E49_RESET", "E49_REBOUND", "STAFF_CODE", "STAFF_INVITE", "CUST_CODE", "CUST_REGISTERED",
            "CUST_IB_NEW_CUSTOMER", "CUST_IB_NEW_REFERRAL", "CUST_KYC_APPROVED", "CUST_KYC_REJECTED", "CUST_MT_OPENED",
            "CUST_WITHDRAW_SUBMITTED", "CUST_WITHDRAW_REJECTED", "CUST_WITHDRAW_COMPLETED", "CUST_COMMISSION_SETTLED",
            "CUST_CWD_REJECTED", "CUST_IB_APPROVED", "CUST_TRANSFER_RETURNED", "CUST_WITHDRAW_ADDRESS_DISABLED", "CUST_DEPOSIT_RECEIVED",
            "CUST_PASSWORD_CHANGED", "CUST_WITHDRAW_REFUNDED");
  }

  @Test
  @DisplayName("每个员工模板一句固定结尾（复审 🟡4，Amos 2026-12-11 定文字）：验证码、重新绑定是\"不是你本人操作\"，重置是\"不是你申请的重置\"，邀请是\"没想加入……删掉这封信\"；安全提醒模板都没有")
  void 每个模板的固定结尾() {
    java.util.Map<TemplateKey, java.util.List<String>> want = new java.util.HashMap<>(java.util.Map.of(
        TemplateKey.STAFF_CODE, java.util.List.of("不是你本人操作请马上联系超管。", "If this was not you, contact a super admin immediately."),
        TemplateKey.E49_REBOUND, java.util.List.of("不是你本人操作请马上联系超管。", "If this was not you, contact a super admin immediately."),
        TemplateKey.E49_RESET, java.util.List.of("不是你申请的重置请马上联系超管。", "If you did not request this reset, contact a super admin immediately."),
        TemplateKey.STAFF_INVITE, java.util.List.of("没想加入或不认识邀请你的人，不要打开链接，删掉这封信即可。", "Not expecting this invitation? Do not open the link; just delete this email."),
        TemplateKey.CUST_CODE, java.util.List.of("不是你本人操作请忽略这封信，也不要把验证码给别人。", "If this was not you, ignore this email and never share the code."),
        TemplateKey.CUST_REGISTERED, java.util.List.of("这不是你本人的操作？请马上联系客服。", "Not you? Contact customer support immediately."),
        TemplateKey.CUST_IB_NEW_CUSTOMER, java.util.List.of("这不是你本人的操作？请马上联系客服。", "Not you? Contact customer support immediately."),
        TemplateKey.CUST_IB_NEW_REFERRAL, java.util.List.of("这不是你本人的操作？请马上联系客服。", "Not you? Contact customer support immediately."),
        TemplateKey.CUST_KYC_APPROVED, java.util.List.of("这不是你本人的操作？请马上联系客服。", "Not you? Contact customer support immediately."),
        TemplateKey.CUST_KYC_REJECTED, java.util.List.of("这不是你本人的操作？请马上联系客服。", "Not you? Contact customer support immediately.")));
    want.put(TemplateKey.CUST_MT_OPENED, java.util.List.of("这不是你本人的操作？请马上联系客服。", "Not you? Contact customer support immediately."));
    want.put(TemplateKey.CUST_WITHDRAW_SUBMITTED, java.util.List.of("这不是你本人的操作？请马上联系客服。", "Not you? Contact customer support immediately."));
    want.put(TemplateKey.CUST_WITHDRAW_REJECTED, java.util.List.of("这不是你本人的操作？请马上联系客服。", "Not you? Contact customer support immediately."));
    want.put(TemplateKey.CUST_WITHDRAW_COMPLETED, java.util.List.of("这不是你本人的操作？请马上联系客服。", "Not you? Contact customer support immediately."));
    want.put(TemplateKey.CUST_COMMISSION_SETTLED, java.util.List.of("这不是你本人的操作？请马上联系客服。", "Not you? Contact customer support immediately."));
    want.put(TemplateKey.CUST_CWD_REJECTED, java.util.List.of("这不是你本人的操作？请马上联系客服。", "Not you? Contact customer support immediately."));
    want.put(TemplateKey.CUST_IB_APPROVED, java.util.List.of("这不是你本人的操作？请马上联系客服。", "Not you? Contact customer support immediately."));
    want.put(TemplateKey.CUST_WITHDRAW_ADDRESS_DISABLED, java.util.List.of("这不是你本人的操作？请马上联系客服。", "Not you? Contact customer support immediately."));
    want.put(TemplateKey.CUST_DEPOSIT_RECEIVED, java.util.List.of("这不是你本人的操作？请马上联系客服。", "Not you? Contact customer support immediately."));
    want.put(TemplateKey.CUST_PASSWORD_CHANGED, java.util.List.of("这不是你本人的操作？请马上联系客服。", "Not you? Contact customer support immediately."));
    want.put(TemplateKey.CUST_WITHDRAW_REFUNDED, java.util.List.of("这不是你本人的操作？请马上联系客服。", "Not you? Contact customer support immediately."));
    for (TemplateKey k : TemplateKey.values()) {
      if (want.containsKey(k)) {
        assertThat(k.fixedTail("zh")).as(k + " zh").isEqualTo(want.get(k).get(0));
        assertThat(k.fixedTail("en")).as(k + " en").isEqualTo(want.get(k).get(1));
        assertThat(k.editable()).isTrue();
      } else {
        assertThat(k.fixedTail("zh")).as(k + " 不加").isNull();
        assertThat(k.fixedTail("en")).isNull();
        // B6-6 E-44 只发客户站内信（不是邮件），后台可改、不加邮件的固定结尾；其余不加结尾的都是只读的安全提醒
        assertThat(k.editable()).as(k + " 能不能改").isEqualTo(k == TemplateKey.CUST_TRANSFER_RETURNED);
      }
    }
    assertThat(TemplateText.withTail(TemplateKey.STAFF_INVITE, "正文", "zh")).isEqualTo("正文\n\n没想加入或不认识邀请你的人，不要打开链接，删掉这封信即可。");
    assertThat(TemplateText.withTail(TemplateKey.E49_RESET, "Body", "en")).isEqualTo("Body\n\nIf you did not request this reset, contact a super admin immediately.");
  }
}
