package app.crm.kyc.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import app.crm.common.error.BizException;
import app.crm.identity.api.PortalAuth;
import app.crm.kyc.KycSamples;
import app.crm.kyc.api.Kyc;
import app.crm.kyc.api.KycReject;
import app.crm.portal.PortalTestSupport;
import jakarta.servlet.http.Cookie;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 第 2 批 B2（PR-③ 方案第 4 版 6.2、8.2）：G7 新必填项、协议挪到 KYC 提交（D1）、居住国家存这一版并在通过时回写、G5 补件只收被驳回的项、
 * D11 共用文件的 3 个条件、驳回总原因中英分别生成、门户 / 审核页看到的新字段（G8、G10）。被拒的调用都断言"没留单、没留文件、没写协议"。
 */
class PortalKycB2Test extends PortalTestSupport {
  @Autowired
  KycService service;
  @Autowired
  PortalAuth auth;
  @Autowired
  TransactionTemplate tx;

  long newCustomer() {
    return seedVerifiedCustomer(uniqueEmail("kycb2"), PASSWORD, "TH", LocalDateTime.parse("2026-01-01T00:00:00"));
  }

  static Kyc.Submit full(String docType, Map<String, Kyc.Upload> files) {
    return KycSamples.of(docType, "E" + Long.toString(System.nanoTime(), 36).toUpperCase(), "2030-12-31", "1990-01-01", "TH", "TH", files);
  }

  static Kyc.Submit idCard() {
    return full("ID_CARD", KycSamples.files("ID_FRONT", "ID_BACK"));
  }

  /** 照 base 换掉几个字段（个人资料、协议） */
  static Kyc.Submit with(Kyc.Submit b, Map<String, String> f) {
    return new Kyc.Submit(f.getOrDefault("docType", b.docType()), f.getOrDefault("docNo", b.docNo()), f.getOrDefault("expiry", b.expiry()),
        f.getOrDefault("birthDate", b.birthDate()), f.getOrDefault("residenceCountry", b.residenceCountry()), f.getOrDefault("nationality", b.nationality()),
        f.getOrDefault("fullName", b.fullName()), f.getOrDefault("address", b.address()), f.getOrDefault("phone", b.phone()),
        f.getOrDefault("terms", b.terms()), f.getOrDefault("risk", b.risk()), b.files());
  }

  static Map<String, String> kv(String... a) {
    Map<String, String> m = new LinkedHashMap<>();
    for (int i = 0; i < a.length; i += 2) m.put(a[i], a[i + 1]);
    return m;
  }

  Path dir() {
    return Path.of(service.orphans().dir());
  }

  long apps(long customerId) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM kyc_application WHERE customer_id = ?", Long.class, customerId);
  }

  long agreements(long customerId) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM customer_agreement WHERE customer_id = ?", Long.class, customerId);
  }

  long filesOnDisk() throws Exception {
    if (!Files.isDirectory(dir())) return 0;
    try (var s = Files.list(dir())) {
      return s.count();
    }
  }

  /** 被拒：错误码对、没多出认证单、没写协议、磁盘上没多出文件 */
  void refused(long customerId, ThrowingCallable call, String code) throws Exception {
    long a = apps(customerId);
    long g = agreements(customerId);
    long f = filesOnDisk();
    assertThatThrownBy(call).isInstanceOf(BizException.class).extracting(e -> ((BizException) e).code()).as(code).isEqualTo(code);
    assertThat(apps(customerId)).as(code + "：没留单").isEqualTo(a);
    assertThat(agreements(customerId)).as(code + "：没写协议").isEqualTo(g);
    assertThat(filesOnDisk()).as(code + "：没留文件").isEqualTo(f);
  }

  void reject(long app, String... itemAndCode) {
    List<Kyc.RejectItem> l = new java.util.ArrayList<>();
    for (int i = 0; i < itemAndCode.length; i += 2) l.add(new Kyc.RejectItem(itemAndCode[i], itemAndCode[i + 1], null));
    service.markRejected(service.lockForReview(app, service.customerOfOrNull(app)), l, null, true);
  }

  Map<String, Long> uses(long app) {
    Map<String, Long> m = new LinkedHashMap<>();
    for (Map<String, Object> r : jdbc.queryForList("SELECT kind, doc_id FROM kyc_doc_use WHERE application_id = ? ORDER BY kind", app)) {
      m.put((String) r.get("kind"), ((Number) r.get("doc_id")).longValue());
    }
    return m;
  }

  byte[] open(long app, long doc) {
    return service.openDoc(app, doc, staff("看图审核员"), "看图审核员", PORTAL_IP);
  }

  // ------------------------------------------------------------------ G7 新必填项、护照有效期

  @Test
  @DisplayName("AC-37-02（护照不填有效期 400 EXPIRY_REQUIRED）G7：自拍、地址证明必传，姓名、地址、手机必填（长度、看不见的字、格式），护照也要有效期；每种被拒都不留单、不留文件、不写协议")
  void 新必填项() throws Exception {
    long id = newCustomer();
    Map<String, Kyc.Upload> noSelfie = KycSamples.files("ID_FRONT", "ID_BACK", "ADDRESS_PROOF");
    refused(id, () -> service.submit(id, new Kyc.Submit("ID_CARD", "E12345678", "2030-12-31", "1990-01-01", "TH", "TH", KycSamples.NAME, KycSamples.ADDRESS,
        KycSamples.PHONE, "v1", "v1", noSelfie), PORTAL_IP), "DOC_MISSING");
    Map<String, Kyc.Upload> noAddr = KycSamples.files("ID_FRONT", "ID_BACK", "SELFIE");
    refused(id, () -> service.submit(id, new Kyc.Submit("ID_CARD", "E12345678", "2030-12-31", "1990-01-01", "TH", "TH", KycSamples.NAME, KycSamples.ADDRESS,
        KycSamples.PHONE, "v1", "v1", noAddr), PORTAL_IP), "DOC_MISSING");
    // 身份证带了护照页：这种证件不用传这一项
    refused(id, () -> service.submit(id, full("ID_CARD", KycSamples.files("ID_FRONT", "ID_BACK", "PASSPORT")), PORTAL_IP), "DOC_KIND_INVALID");
    // PROFILE 不是文件项
    refused(id, () -> service.submit(id, full("ID_CARD", KycSamples.files("ID_FRONT", "ID_BACK", "PROFILE")), PORTAL_IP), "DOC_KIND_INVALID");
    String[][] bad = {
        {"fullName", "", "NAME_INVALID"}, {"fullName", "   ", "NAME_INVALID"}, {"fullName", "字".repeat(101), "NAME_INVALID"},
        {"fullName", "张三‮", "NAME_INVALID"}, {"fullName", "张​三", "NAME_INVALID"}, {"fullName", "á́́́", "NAME_INVALID"},
        {"address", "", "ADDRESS_INVALID"}, {"address", "x".repeat(256), "ADDRESS_INVALID"}, {"address", "1 Road\u0007", "ADDRESS_INVALID"},
        {"phone", "", "PHONE_INVALID"}, {"phone", "12345", "PHONE_INVALID"}, {"phone", "+" + "1".repeat(21), "PHONE_INVALID"},
        {"phone", "0812abc345", "PHONE_INVALID"}, {"phone", "++66812345678", "PHONE_INVALID"}, {"phone", "-66812345678", "PHONE_INVALID"},
        {"phone", "６６８１２３４５６７８", "PHONE_INVALID"}, {"phone", "1".repeat(33), "PHONE_INVALID"},
    };
    for (String[] b : bad) refused(id, () -> service.submit(id, with(idCard(), kv(b[0], b[1])), PORTAL_IP), b[2]);
    // 护照也要有效期（K-4；以前护照可以不填）
    refused(id, () -> service.submit(id, with(full("PASSPORT", KycSamples.files("PASSPORT")), kv("expiry", "")), PORTAL_IP), "EXPIRY_REQUIRED");
    // 刚好到上限的能过：姓名 100、地址 255、手机 20 位数字（带空格、连字符存成去掉的写法）
    long app = service.submit(id, with(idCard(), kv("fullName", "名".repeat(100), "address", "a".repeat(255), "phone", "+66 81-234 5678901234567")),
        PORTAL_IP);
    Map<String, Object> row = jdbc.queryForMap("SELECT full_name, address, phone, residence_country FROM kyc_application WHERE id = ?", app);
    assertThat(row.get("full_name")).isEqualTo("名".repeat(100));
    assertThat(row.get("address")).isEqualTo("a".repeat(255));
    assertThat(row.get("phone")).isEqualTo("+66812345678901234567");
    assertThat(row.get("residence_country")).isEqualTo("TH");
    assertThat(uses(app).keySet()).containsExactly("ADDRESS_PROOF", "ID_BACK", "ID_FRONT", "SELFIE");
  }

  // ------------------------------------------------------------------ D1 协议

  @Test
  @DisplayName("D1：协议在 KYC 提交时签——没勾 400 AGREEMENT_REQUIRED、勾的是旧版本 400 AGREEMENT_OUTDATED（都不留单、不写协议）；交成功写两条当前版本；补件不用再签、不再写")
  void 协议在提交时签() throws Exception {
    long id = newCustomer();
    assertThat(agreements(id)).as("注册（这里直接造客户）没签协议").isZero();
    refused(id, () -> service.submit(id, with(idCard(), kv("terms", "")), PORTAL_IP), "AGREEMENT_REQUIRED");
    refused(id, () -> service.submit(id, with(idCard(), kv("risk", "")), PORTAL_IP), "AGREEMENT_REQUIRED");
    refused(id, () -> service.submit(id, with(idCard(), kv("terms", null, "risk", null)), PORTAL_IP), "AGREEMENT_REQUIRED");
    refused(id, () -> service.submit(id, with(idCard(), kv("terms", "v0")), PORTAL_IP), "AGREEMENT_OUTDATED");
    refused(id, () -> service.submit(id, with(idCard(), kv("risk", "V1")), PORTAL_IP), "AGREEMENT_OUTDATED");
    long app = service.submit(id, with(idCard(), kv("terms", " v1 ")), PORTAL_IP);
    assertThat(jdbc.queryForList("SELECT CONCAT(agreement, ' ', version, ' ', ip) FROM customer_agreement WHERE customer_id = ? ORDER BY agreement", String.class,
        id)).containsExactly("RISK v1 " + PORTAL_IP, "TERMS v1 " + PORTAL_IP);
    reject(app, "SELFIE", "UNREADABLE");
    service.submit(id, KycSamples.resubmitFiles(KycSamples.files("SELFIE")), PORTAL_IP);
    assertThat(agreements(id)).as("补件不再写").isEqualTo(2);
  }

  // ------------------------------------------------------------------ 居住国家

  @Test
  @DisplayName("AC-37-04（后端：居住国家改成名单里的 400 COUNTRY_EXCLUDED，不留单；存进这一版）居住国家存进这一版；通过时回写 customer.country_code；驳回、撤销不回写；B2 之前的旧版本（没存）通过时客户国家不变")
  void 居住国家回写() throws Exception {
    long a = newCustomer();
    refused(a, () -> service.submit(a, with(idCard(), kv("residenceCountry", "de")), PORTAL_IP), "COUNTRY_EXCLUDED");
    long appA = service.submit(a, with(idCard(), kv("residenceCountry", "vn")), PORTAL_IP);
    assertThat(jdbc.queryForObject("SELECT residence_country FROM kyc_application WHERE id = ?", String.class, appA)).isEqualTo("VN");
    reject(appA, "SELFIE", "UNREADABLE");
    assertThat(jdbc.queryForObject("SELECT country_code FROM customer WHERE id = ?", String.class, a)).as("驳回不回写").isEqualTo("TH");
    long appA2 = service.submit(a, KycSamples.resubmitFiles(KycSamples.files("SELFIE")), PORTAL_IP);
    assertThat(jdbc.queryForObject("SELECT residence_country FROM kyc_application WHERE id = ?", String.class, appA2)).as("补件沿用").isEqualTo("VN");
    KycTestHooks.approve(service, appA2, staff("审核员"));
    assertThat(jdbc.queryForObject("SELECT country_code FROM customer WHERE id = ?", String.class, a)).as("通过回写").isEqualTo("VN");
    service.revoke(a, "测试撤销", staff("审核员"), "审核员", PORTAL_IP);
    assertThat(jdbc.queryForObject("SELECT country_code FROM customer WHERE id = ?", String.class, a)).as("撤销不改回").isEqualTo("VN");

    long b = newCustomer();
    long appB = service.submit(b, with(idCard(), kv("residenceCountry", "MY")), PORTAL_IP);
    jdbc.update("UPDATE kyc_application SET residence_country = NULL WHERE id = ?", appB);
    KycTestHooks.approve(service, appB, staff("审核员"));
    assertThat(jdbc.queryForObject("SELECT country_code FROM customer WHERE id = ?", String.class, b)).as("旧版本没存：不动").isEqualTo("TH");
  }

  // ------------------------------------------------------------------ G5 补件

  @Test
  @DisplayName("AC-02-01（后端：驳回自拍 → 只补自拍，其余沿用）G5：只驳回自拍——补件只收自拍；其余三个文件指向上一版同一行 kyc_doc（不复制、不重新加密），证件号密文、盲索引、后 4 位和其余字段照抄；两版都能打开")
  void 补件沿用没被驳回的() throws Exception {
    long id = newCustomer();
    long v1 = service.submit(id, idCard(), PORTAL_IP);
    Map<String, Long> u1 = uses(v1);
    reject(v1, "SELFIE", "UNREADABLE");
    long files = filesOnDisk();
    long v2 = service.submit(id, KycSamples.resubmitFiles(KycSamples.files("SELFIE")), PORTAL_IP);
    assertThat(filesOnDisk()).as("只多了一个文件（新自拍）").isEqualTo(files + 1);
    Map<String, Long> u2 = uses(v2);
    assertThat(u2.keySet()).containsExactly("ADDRESS_PROOF", "ID_BACK", "ID_FRONT", "SELFIE");
    for (String k : List.of("ADDRESS_PROOF", "ID_BACK", "ID_FRONT")) assertThat(u2.get(k)).as(k + " 沿用上一版那一行").isEqualTo(u1.get(k));
    assertThat(u2.get("SELFIE")).isNotEqualTo(u1.get("SELFIE"));
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM kyc_doc WHERE application_id = ?", Long.class, v2)).as("v2 只新建了自拍一行").isEqualTo(1);
    String cols = "doc_type, doc_no_enc, doc_no_hmac, doc_no_last4, doc_expiry, nationality, full_name, address, phone, residence_country";
    Map<String, Object> r1 = jdbc.queryForMap("SELECT " + cols + " FROM kyc_application WHERE id = ?", v1);
    Map<String, Object> r2 = jdbc.queryForMap("SELECT " + cols + " FROM kyc_application WHERE id = ?", v2);
    for (String c : r1.keySet()) {
      if (r1.get(c) instanceof byte[] x) assertThat(Arrays.equals(x, (byte[]) r2.get(c))).as(c + " 密文原样复制").isTrue();
      else assertThat(r2.get(c)).as(c).isEqualTo(r1.get(c));
    }
    // D11 ②前半：补件后 v1、v2 都能打开共用的文件，内容一样
    long shared = u1.get("ID_FRONT");
    assertThat(open(v2, shared)).isEqualTo(open(v1, shared));
    assertThat(jdbc.queryForObject("SELECT status FROM kyc_application WHERE id = ?", String.class, v2)).isEqualTo("SUBMITTED");
    assertThat(jdbc.queryForObject("SELECT reject_count FROM kyc_application WHERE id = ?", Integer.class, v2)).as("驳回次数接着累计").isEqualTo(1);
  }

  @Test
  @DisplayName("G5：补件传了没被驳回的项（文件、个人资料任一字段、换证件类型）400 KYC_ITEM_NOT_REJECTED / DOC_TYPE_LOCKED，被驳回的没传 400 DOC_MISSING；沿用的居住国家进了名单 400 COUNTRY_EXCLUDED；都不留单、不留文件；证件类型写法不同但相同可以")
  void 补件只收被驳回的() throws Exception {
    long id = newCustomer();
    long v1 = service.submit(id, idCard(), PORTAL_IP);
    reject(v1, "ID_FRONT", "UNREADABLE");
    refused(id, () -> service.submit(id, KycSamples.resubmitFiles(KycSamples.files("ID_FRONT", "SELFIE")), PORTAL_IP), "KYC_ITEM_NOT_REJECTED");
    refused(id, () -> service.submit(id, KycSamples.resubmitFiles(KycSamples.files("ID_BACK")), PORTAL_IP), "KYC_ITEM_NOT_REJECTED");
    refused(id, () -> service.submit(id, KycSamples.resubmitFiles(Map.of()), PORTAL_IP), "DOC_MISSING");
    Kyc.Submit onlyFront = KycSamples.resubmitFiles(KycSamples.files("ID_FRONT"));
    for (String f : List.of("docNo", "expiry", "birthDate", "residenceCountry", "nationality", "fullName", "address", "phone")) {
      refused(id, () -> service.submit(id, with(onlyFront, kv(f, "X")), PORTAL_IP), "KYC_ITEM_NOT_REJECTED");
    }
    refused(id, () -> service.submit(id, with(onlyFront, kv("docType", "PASSPORT")), PORTAL_IP), "KYC_ITEM_NOT_REJECTED");
    // 沿用的居住国家照样再查名单（两次提交之间名单变了；这里直接把上一版改成名单里的 DE 模拟），查完恢复
    jdbc.update("UPDATE kyc_application SET residence_country = 'DE' WHERE id = ?", v1);
    refused(id, () -> service.submit(id, onlyFront, PORTAL_IP), "COUNTRY_EXCLUDED");
    jdbc.update("UPDATE kyc_application SET residence_country = 'TH' WHERE id = ?", v1);
    // 空白当没填；证件类型和上一版相同（大小写、空白不同）可以带
    long v2 = service.submit(id, with(onlyFront, kv("docType", " id_card ", "fullName", "  ")), PORTAL_IP);
    assertThat(uses(v2).get("ID_FRONT")).isNotEqualTo(uses(v1).get("ID_FRONT"));
  }

  @Test
  @DisplayName("G5：个人资料被驳回——资料全重填（生日要再判 18 岁），文件沿用；证件图没全被驳回不能换证件类型（DOC_TYPE_LOCKED）；个人资料 + 正反都被驳回可换成护照，要传护照页，自拍、地址证明沿用")
  void 个人资料被驳回() throws Exception {
    long id = newCustomer();
    long v1 = service.submit(id, idCard(), PORTAL_IP);
    reject(v1, "PROFILE", "MISMATCH", "ID_FRONT", "UNREADABLE");
    Kyc.Submit noFiles = with(KycSamples.resubmitFiles(KycSamples.files("ID_FRONT")), kv("docType", "ID_CARD", "docNo", "G9876543", "expiry", "2031-01-01",
        "birthDate", "1990-01-01", "residenceCountry", "MY", "nationality", "MY", "fullName", "李四", "address", "2 Road", "phone", "0812345678"));
    refused(id, () -> service.submit(id, with(noFiles, kv("birthDate", "")), PORTAL_IP), "BIRTHDAY_REQUIRED");
    refused(id, () -> service.submit(id, with(noFiles, kv("birthDate", "2010-01-01")), PORTAL_IP), "UNDER_18");
    refused(id, () -> service.submit(id, with(noFiles, kv("docType", "PASSPORT")), PORTAL_IP), "DOC_TYPE_LOCKED");
    long v2 = service.submit(id, noFiles, PORTAL_IP);
    Map<String, Object> r = jdbc.queryForMap("SELECT full_name, doc_no_last4, residence_country FROM kyc_application WHERE id = ?", v2);
    assertThat(r.get("full_name")).isEqualTo("李四");
    assertThat(r.get("doc_no_last4")).isEqualTo("6543");
    assertThat(r.get("residence_country")).isEqualTo("MY");
    assertThat(uses(v2).get("ID_BACK")).isEqualTo(uses(v1).get("ID_BACK"));

    long other = newCustomer();
    long w1 = service.submit(other, idCard(), PORTAL_IP);
    reject(w1, "PROFILE", "MISMATCH", "ID_FRONT", "UNREADABLE", "ID_BACK", "UNREADABLE");
    Kyc.Submit passport = with(KycSamples.resubmitFiles(KycSamples.files("PASSPORT")), kv("docType", "passport", "docNo", "P1234567", "expiry", "2031-01-01",
        "birthDate", "1990-01-01", "residenceCountry", "TH", "nationality", "TH", "fullName", "王五", "address", "3 Road", "phone", "0812345679"));
    refused(other, () -> service.submit(other, with(passport, kv("docType", "ID_CARD")), PORTAL_IP), "DOC_KIND_INVALID");
    Kyc.Submit passportAndFront = new Kyc.Submit(passport.docType(), passport.docNo(), passport.expiry(), passport.birthDate(), passport.residenceCountry(),
        passport.nationality(), passport.fullName(), passport.address(), passport.phone(), null, null, KycSamples.files("PASSPORT", "ID_FRONT"));
    refused(other, () -> service.submit(other, passportAndFront, PORTAL_IP), "DOC_KIND_INVALID");
    long w2 = service.submit(other, passport, PORTAL_IP);
    assertThat(jdbc.queryForObject("SELECT doc_type FROM kyc_application WHERE id = ?", String.class, w2)).isEqualTo("PASSPORT");
    Map<String, Long> u = uses(w2);
    assertThat(u.keySet()).containsExactly("ADDRESS_PROOF", "PASSPORT", "SELFIE");
    assertThat(u.get("SELFIE")).isEqualTo(uses(w1).get("SELFIE"));
  }

  @Test
  @DisplayName("G5 旧数据：上一版没有自拍、没存个人资料（B2 之前交的）——自拍和个人资料自动开放、必须重交；驳回项是清单外的旧码（PHOTO）——全部重填")
  void 旧版本补件() throws Exception {
    long id = newCustomer();
    long v1 = service.submit(id, idCard(), PORTAL_IP);
    jdbc.update("DELETE FROM kyc_doc_use WHERE application_id = ? AND kind = 'SELFIE'", v1);
    jdbc.update("UPDATE kyc_application SET full_name = NULL, address = NULL, phone = NULL, residence_country = NULL WHERE id = ?", v1);
    reject(v1, "ID_FRONT", "UNREADABLE");
    assertThat(service.latest(id).orElseThrow().openItems()).containsExactly("ID_FRONT", "SELFIE", "PROFILE");
    refused(id, () -> service.submit(id, KycSamples.resubmitFiles(KycSamples.files("ID_FRONT", "SELFIE")), PORTAL_IP), "COUNTRY_INVALID");
    Kyc.Submit s = with(KycSamples.resubmitFiles(KycSamples.files("ID_FRONT", "SELFIE")), kv("docType", "ID_CARD", "docNo", "E7654321", "expiry",
        "2031-01-01", "birthDate", "1990-01-01", "residenceCountry", "TH", "nationality", "TH", "fullName", "赵六", "address", "4 Road", "phone", "0812345670"));
    long v2 = service.submit(id, s, PORTAL_IP);
    assertThat(uses(v2).get("ID_BACK")).isEqualTo(uses(v1).get("ID_BACK"));

    long other = newCustomer();
    long w1 = service.submit(other, idCard(), PORTAL_IP);
    reject(w1, "PHOTO", "BLURRY");
    assertThat(service.latest(other).orElseThrow().openItems()).as("旧码：全部重填").containsExactly("ID_FRONT", "ID_BACK", "SELFIE", "ADDRESS_PROOF", "PROFILE");
    refused(other, () -> service.submit(other, KycSamples.resubmitFiles(KycSamples.files("ID_FRONT")), PORTAL_IP), "COUNTRY_INVALID");
    assertThat(service.submit(other, idCard(), PORTAL_IP)).isPositive();
  }

  // ------------------------------------------------------------------ D11 共用文件

  @Test
  @DisplayName("D11 ①②：清理证件资料只按客户整体——补件后共用的文件、两版各自的文件都删掉，v1、v2 都打不开（404），姓名 / 地址 / 手机置空；别的客户的文件不动；回滚的事务不删文件")
  void 清理只按客户整体() throws Exception {
    long id = newCustomer();
    long v1 = service.submit(id, idCard(), PORTAL_IP);
    reject(v1, "SELFIE", "UNREADABLE");
    long v2 = service.submit(id, KycSamples.resubmitFiles(KycSamples.files("SELFIE")), PORTAL_IP);
    long other = newCustomer();
    long o1 = service.submit(other, idCard(), PORTAL_IP);
    List<String> mine = jdbc.queryForList("SELECT d.file_key FROM kyc_doc d JOIN kyc_application a ON a.id = d.application_id WHERE a.customer_id = ?",
        String.class, id);
    assertThat(mine).as("v1 四个 + v2 新自拍一个").hasSize(5);
    for (String k : mine) assertThat(Files.exists(dir().resolve(k))).isTrue();
    long shared = uses(v1).get("ID_FRONT");

    // 事务回滚：文件不删、库里不记
    assertThatThrownBy(() -> tx.executeWithoutResult(st -> {
      service.purgeCustomerDocs(id);
      throw new IllegalStateException("回滚（测试注入）");
    })).hasMessageContaining("测试注入");
    for (String k : mine) assertThat(Files.exists(dir().resolve(k))).as("回滚不删").isTrue();
    assertThat(open(v2, shared)).isNotEmpty();

    assertThat((Integer) tx.execute(st -> service.purgeCustomerDocs(id))).isEqualTo(5);
    for (String k : mine) assertThat(Files.exists(dir().resolve(k))).as("磁盘上的文件已删").isFalse();
    for (long app : List.of(v1, v2)) {
      for (long doc : uses(app).values()) {
        assertThatThrownBy(() -> open(app, doc)).extracting(e -> ((BizException) e).status()).as("清理后打不开").isEqualTo(404);
      }
    }
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM kyc_application WHERE customer_id = ? AND (full_name IS NOT NULL OR address IS NOT NULL OR phone"
        + " IS NOT NULL)", Long.class, id)).isZero();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM kyc_doc d JOIN kyc_application a ON a.id = d.application_id WHERE a.customer_id = ? AND"
        + " d.purged_at IS NULL", Long.class, id)).isZero();
    assertThat(service.review(v2).docs()).as("审核页不再列").isEmpty();
    assertThat(service.orphans().missing()).as("清理过的不算库里有、磁盘没有").doesNotContainAnyElementsOf(mine);
    for (long doc : uses(o1).values()) assertThat(open(o1, doc)).as("别的客户的文件还在").isNotEmpty();
    assertThat((Integer) tx.execute(st -> service.purgeCustomerDocs(id))).as("再清一次：没有可清的").isZero();
  }

  @Test
  @DisplayName("D11 ③：共用的文件在磁盘上只有一份、kyc_doc 只有一行（以后换密钥按 kyc_doc 逐行重加密，共用的只加密一次）；另一版的单号配这个文件 404")
  void 共用文件只有一份() throws Exception {
    long id = newCustomer();
    long v1 = service.submit(id, idCard(), PORTAL_IP);
    reject(v1, "ID_BACK", "UNREADABLE");
    long v2 = service.submit(id, KycSamples.resubmitFiles(KycSamples.files("ID_BACK")), PORTAL_IP);
    reject(v2, "SELFIE", "UNREADABLE");
    long v3 = service.submit(id, KycSamples.resubmitFiles(KycSamples.files("SELFIE")), PORTAL_IP);
    long front = uses(v1).get("ID_FRONT");
    assertThat(List.of(uses(v2).get("ID_FRONT"), uses(v3).get("ID_FRONT"))).containsOnly(front);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM kyc_doc WHERE file_key = (SELECT file_key FROM kyc_doc WHERE id = ?)", Long.class, front)).isEqualTo(1);
    long rows = jdbc.queryForObject("SELECT COUNT(*) FROM kyc_doc d JOIN kyc_application a ON a.id = d.application_id WHERE a.customer_id = ?", Long.class, id);
    long distinctUsed = jdbc.queryForObject("SELECT COUNT(DISTINCT u.doc_id) FROM kyc_doc_use u JOIN kyc_application a ON a.id = u.application_id"
        + " WHERE a.customer_id = ?", Long.class, id);
    assertThat(rows).as("4 + 新反面 + 新自拍").isEqualTo(6);
    assertThat(distinctUsed).isEqualTo(rows);
    assertThat(open(v3, front)).isEqualTo(open(v1, front));
    // v2 的新反面不在 v1 里：用 v1 的单号去取 404（只认这一版用到的文件）
    long back2 = uses(v2).get("ID_BACK");
    assertThatThrownBy(() -> open(v1, back2)).extracting(e -> ((BizException) e).status()).isEqualTo(404);
    long other = service.submit(newCustomer(), idCard(), PORTAL_IP);
    assertThatThrownBy(() -> open(other, front)).extracting(e -> ((BizException) e).status()).as("别的客户的单号配这个文件").isEqualTo(404);
  }

  // ------------------------------------------------------------------ 驳回总原因、门户和审核页

  @Test
  @DisplayName("驳回总原因由后端按中英分别生成（按清单顺序，带补充说明）：站内信、邮件里中英各一份；门户看到 openItems、canEdit，已撤销 canEdit = true（G10）")
  void 总原因和门户视图() throws Exception {
    String email = uniqueEmail("kycview");
    long id = seedVerifiedCustomer(email, PASSWORD, "TH", LocalDateTime.parse("2026-01-01T00:00:00"));
    Cookie session = new Cookie("crm_portal", auth.login(email, PASSWORD, PORTAL_IP).token());
    getAs("/api/portal/kyc", session).andExpect(jsonPath("$.agreementsNeeded").value(true)).andExpect(jsonPath("$.agreementVersions.TERMS").value("v1"))
        .andExpect(jsonPath("$.requiredSlots.length()").value(4)).andExpect(jsonPath("$.openItems.length()").value(5)).andExpect(jsonPath("$.openItems[4]").value("PROFILE"));
    long v1 = service.submit(id, idCard(), PORTAL_IP);
    service.markRejected(service.lockForReview(v1, service.customerOfOrNull(v1)), List.of(new Kyc.RejectItem("SELFIE", "OTHER", "请露出整张脸"), new Kyc.RejectItem("ID_FRONT", "UNREADABLE",
        null)), null, true);
    String zh = "证件正面：看不清；自拍：其他（请露出整张脸）";
    String en = "ID front: Unreadable; Selfie: Other (请露出整张脸)";
    assertThat(KycReject.summary(List.of(new KycReject.Entry("SELFIE", "OTHER", "请露出整张脸"), new KycReject.Entry("ID_FRONT", "UNREADABLE", null)), "zh", true))
        .isEqualTo(zh);
    Map<String, Object> n = jdbc.queryForMap("SELECT body_zh, body_en FROM customer_notice WHERE customer_id = ? AND event = 'E-06'", id);
    assertThat((String) n.get("body_zh")).contains(zh);
    assertThat((String) n.get("body_en")).contains(en);
    String mail = jdbc.queryForObject("SELECT body FROM mail_outbox WHERE kind = 'CUST_KYC_REJECTED' AND to_addr = ? ORDER BY id DESC LIMIT 1", String.class,
        email);
    assertThat(mail).contains(zh).contains(en);
    getAs("/api/portal/kyc", session).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("REJECTED")).andExpect(jsonPath("$.canEdit").value(true))
        .andExpect(jsonPath("$.agreementsNeeded").value(false)).andExpect(jsonPath("$.openItems.length()").value(2))
        .andExpect(jsonPath("$.openItems[0]").value("ID_FRONT")).andExpect(jsonPath("$.openItems[1]").value("SELFIE"))
        .andExpect(jsonPath("$.submittedAtUtc").isNotEmpty()).andExpect(jsonPath("$.decidedAtUtc").isNotEmpty())
        .andExpect(jsonPath("$.applicationId").doesNotExist()).andExpect(jsonPath("$.id").doesNotExist());
    long v2 = service.submit(id, KycSamples.resubmitFiles(KycSamples.files("ID_FRONT", "SELFIE")), PORTAL_IP);
    KycTestHooks.approve(service, v2, staff("审核员"));
    getAs("/api/portal/kyc", session).andExpect(jsonPath("$.canEdit").value(false));
    service.revoke(id, "测试撤销", staff("审核员"), "审核员", PORTAL_IP);
    getAs("/api/portal/kyc", session).andExpect(jsonPath("$.status").value("REVOKED")).andExpect(jsonPath("$.canEdit").value(true))
        .andExpect(jsonPath("$.openItems.length()").value(5));
    // 已撤销重交是全新一份（不沿用）
    long v3 = service.submit(id, idCard(), PORTAL_IP);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM kyc_doc WHERE application_id = ?", Long.class, v3)).isEqualTo(4);
  }

  @Test
  @DisplayName("G8：审核页带这一版的文件清单（含沿用上一版的，按清单顺序）、驳回次数、姓名 / 地址 / 手机 / 这一版的居住国家")
  void 审核页新字段() throws Exception {
    long id = newCustomer();
    long v1 = service.submit(id, with(idCard(), kv("residenceCountry", "MY")), PORTAL_IP);
    reject(v1, "ADDRESS_PROOF", "EXPIRED");
    long v2 = service.submit(id, KycSamples.resubmitFiles(Map.of("ADDRESS_PROOF", new Kyc.Upload("ADDRESS_PROOF", "application/pdf",
        "%PDF-1.7 test".getBytes()))), PORTAL_IP);
    Kyc.Review r = service.review(v2);
    assertThat(r.rejectCount()).isEqualTo(1);
    assertThat(r.fullName()).isEqualTo(KycSamples.NAME);
    assertThat(r.address()).isEqualTo(KycSamples.ADDRESS);
    assertThat(r.phone()).isEqualTo(KycSamples.PHONE);
    assertThat(r.residenceCountry()).as("这一版的，不是客户表上的 TH").isEqualTo("MY");
    assertThat(r.docs()).extracting(Kyc.Doc::kind).containsExactly("ID_FRONT", "ID_BACK", "SELFIE", "ADDRESS_PROOF");
    assertThat(r.docs().get(3).contentType()).isEqualTo("application/pdf");
    assertThat(r.docs().get(3).size()).isEqualTo("%PDF-1.7 test".length());
    assertThat(r.docs().get(0).docId()).isEqualTo(uses(v1).get("ID_FRONT"));
  }
}
