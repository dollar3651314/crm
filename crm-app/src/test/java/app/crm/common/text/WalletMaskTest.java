package app.crm.common.text;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 员工手写原因里的钱包地址打码（35 LB-11；crm-scope-fix#2，#279 审查 🟡2：探针实测的每种绕过写法各一条；
 * crm-scope-fix#3，#283 审查 🟡3：空格隔开的单号、金额、英文句子、交易哈希不打码的反例）
 */
class WalletMaskTest {
  static final String EVM = "0x52908400098527886E0F7030069857D2E4169EE7";
  static final String HEX = "52908400098527886E0F7030069857D2E4169EE7";
  static final String TRON = "Tvd9ERMQiVtGxUa8hzkc1kY3ZFmvtCeSZv";

  @Test
  @DisplayName("原来就认的：0x + 40 位十六进制、T + 33 位 base58，只留前 6 后 4，别的字原样")
  void 原来的写法() {
    assertThat(WalletMask.mask("客户说钱到了 " + EVM + "，另一个 " + TRON + " 也查过")).isEqualTo("客户说钱到了 0x5290…9EE7，另一个 Tvd9ER…eSZv 也查过");
  }

  @Test
  @DisplayName("大写 0X 前缀")
  void 大写前缀() {
    assertThat(WalletMask.mask("地址 0X52908400098527886E0F7030069857D2E4169EE7 已核")).isEqualTo("地址 0X5290…9EE7 已核");
  }

  @Test
  @DisplayName("去掉 0x 的 40 位十六进制，前后贴着别的字母数字也算（整段打码）")
  void 不带前缀() {
    assertThat(WalletMask.mask("地址" + HEX + "已核")).isEqualTo("地址529084…9EE7已核");
    assertThat(WalletMask.mask("addr" + HEX + "ok")).doesNotContain(HEX).doesNotContain("8527886E0F7030069857D2");
  }

  @Test
  @DisplayName("地址中间夹空格、全角空格、零宽字符：夹着的字一起换掉")
  void 夹空格() {
    assertThat(WalletMask.mask("地址 0x5290 8400 0985 2788 6E0F 7030 0698 57D2 E416 9EE7 已核")).isEqualTo("地址 0x5290…9EE7 已核");
    assertThat(WalletMask.mask("地址 Tvd9ER\u3000MQiVtGxUa8hzkc1kY3ZF\u200Bmvt CeSZv 已核")).isEqualTo("地址 Tvd9ER…eSZv 已核");
  }

  @Test
  @DisplayName("全角字母数字（首字母全角 Ｔ、全角 ０ｘ）")
  void 全角() {
    assertThat(WalletMask.mask("地址 Ｔvd9ERMQiVtGxUa8hzkc1kY3ZFmvtCeSZv 已核")).isEqualTo("地址 Tvd9ER…eSZv 已核");
    assertThat(WalletMask.mask("地址 ０ｘ52908400098527886E0F7030069857D2E4169EE7")).isEqualTo("地址 0x5290…9EE7");
  }

  @Test
  @DisplayName("不像地址的不动：39 位十六进制、普通中英文、空串和 null")
  void 不像地址() {
    String short39 = HEX.substring(1);
    assertThat(WalletMask.mask("编号 " + short39)).isEqualTo("编号 " + short39);
    assertThat(WalletMask.mask("客户来电说没到账，已让他截图")).isEqualTo("客户来电说没到账，已让他截图");
    assertThat(WalletMask.mask("")).isEmpty();
    assertThat(WalletMask.mask(null)).isNull();
  }

  @Test
  @DisplayName("不打码：空格隔开的一串单号不会被并成地址")
  void 单号不打码() {
    String s = "合并处理 2026123100001 2026123100002 2026123100003 2026123100004";
    assertThat(WalletMask.mask(s)).isEqualTo(s);
  }

  @Test
  @DisplayName("不打码：空格隔开的金额（每段 4 位、并起来正好 40 位也不算，纯数字）")
  void 金额不打码() {
    String s = "金额 1000 2000 3000 4000 5000 6000 7000 8000 9000 2000";
    assertThat(WalletMask.mask(s)).isEqualTo(s);
  }

  @Test
  @DisplayName("不打码：英文句子不会被并成 T 开头的地址")
  void 英文句子不打码() {
    String s = "The customer requested a refund because the transfer was late";
    assertThat(WalletMask.mask(s)).isEqualTo(s);
    String t = "Transfer requested by customer because funds arrived late";
    assertThat(WalletMask.mask(t)).isEqualTo(t);
  }

  @Test
  @DisplayName("不打码：64 位交易哈希（带不带 0x、前面写 TxID 加空格），空格原样留着")
  void 交易哈希不打码() {
    String hash = "9f2c4e6a8b0d1f3e5a7c9b1d3f5e7a9c0b2d4f6e8a1c3e5b7d9f0a2c4e6b8d0f";
    assertThat(WalletMask.mask("TxID " + hash)).isEqualTo("TxID " + hash);
    assertThat(WalletMask.mask("TxID 0x" + hash + " 已核")).isEqualTo("TxID 0x" + hash + " 已核");
    assertThat(WalletMask.mask("哈希" + hash + "，地址 " + EVM)).isEqualTo("哈希" + hash + "，地址 0x5290…9EE7");
    assertThat(WalletMask.mask("TxHash" + hash)).as("贴着英文字母的哈希也不打").isEqualTo("TxHash" + hash);
  }

  @Test
  @DisplayName("不打码：贴着字母的 40 位纯数字单号、标点隔开的两个短编号、空格隔开但没有数字或没有大写的英文")
  void 更多不像地址() {
    String no = "单号No2026123100001202612310000220261231000039";
    assertThat(WalletMask.mask(no)).isEqualTo(no);
    String two = "两个批次号 a1b2c3d4e5f6a7b8c9d1、e1f2a3b4c5d6e7f8a9b1";
    assertThat(WalletMask.mask(two)).isEqualTo(two);
    String noDigit = "Thats Great News from yours teams update";
    assertThat(WalletMask.mask(noDigit)).isEqualTo(noDigit);
    String noUpper = "Thats great news from yours 2389 updates";
    assertThat(WalletMask.mask(noUpper)).isEqualTo(noUpper);
    String longWord = "订单备注 TransferNoteForCustomerAccountWhatsappGroup";
    assertThat(WalletMask.mask(longWord)).as("贴字的 TRON 也要像随机串：长英文词不算").isEqualTo(longWord);
    String oneLetter = "编号 a 52908400098527886E0F7030069857D2E4169EE";
    assertThat(WalletMask.mask(oneLetter)).as("只有 1 位的段不并").isEqualTo(oneLetter);
  }

  @Test
  @DisplayName("不打码：41 位十六进制整词、中间有一段少于 4 位的不并；0x 单独一段照样并")
  void 边界() {
    String hex41 = HEX + "A";
    assertThat(WalletMask.mask("编号 " + hex41)).isEqualTo("编号 " + hex41);
    // 并起来正好 0x + 40 位，但中间有两段只有 2 位：不并
    String pieces = "编号 0x5290 8400 09 85 2788 6E0F 7030 0698 57D2 E416 9EE7";
    assertThat(WalletMask.mask(pieces)).isEqualTo(pieces);
    // "0x" 单独一段（第一段可以只有 2 位）：并起来是完整地址，整段打码
    String head = "编号 0x 52908400098527886E0F7030069857D2E4169EE7";
    assertThat(WalletMask.mask(head)).isEqualTo("编号 0x5290…9EE7");
  }

  @Test
  @DisplayName("TRON 贴着英文或数字写（addrT…、T…ok、1T…）：整段打码（#285 审查 🟡1）")
  void TRON贴字() {
    assertThat(WalletMask.mask("addr" + TRON)).isEqualTo("addrTvd9ER…eSZv");
    assertThat(WalletMask.mask(TRON + "ok")).isEqualTo("Tvd9ER…eSZvok");
    assertThat(WalletMask.mask("钱包1" + TRON + "已核")).isEqualTo("钱包1Tvd9ER…eSZv已核");
  }

  @Test
  @DisplayName("TRON 按 4 位一组空格隔开（最后一段只剩 2 位）、第一段只有 2 位：整段打码（#285 审查 🟡1）")
  void TRON短段() {
    assertThat(WalletMask.mask("地址 Tvd9 ERMQ iVtG xUa8 hzkc 1kY3 ZFmv tCeS Zv 已核")).isEqualTo("地址 Tvd9ER…eSZv 已核");
    assertThat(WalletMask.mask("地址 Tv d9ERMQiVtGxUa8hzkc1kY3ZFmvtCeSZv")).isEqualTo("地址 Tvd9ER…eSZv");
    assertThat(WalletMask.mask("地址 0x52 9084 0009 8527 886E 0F70 3006 9857 D2E4 169E E7")).isEqualTo("地址 0x5290…9EE7");
  }

  /**
   * 新旧对比（#285 审查 🟡1）：一组固定的探针——#279 / #283 审查实测过的写法加 #285 审查找到的漏打，每条都必须打码。
   * 以后改认法，跑这一组就知道有没有退回去。核法：把输出折成半角、去掉空白和零宽字符后，地址中段一个字都不剩，且有"…"。
   */
  static final java.util.List<String> PROBES = java.util.List.of(
      "到账 " + EVM,
      "到账 0X52908400098527886E0F7030069857D2E4169EE7",
      "到账 0x52908400098527886e0f7030069857d2e4169ee7",
      "地址" + HEX + "已核",
      "addr" + HEX + "ok",
      "(" + EVM + ")",
      "address=" + EVM + "&chain=ERC20",
      "地址：" + EVM + "。",
      "地址 0x5290 8400 0985 2788 6E0F 7030 0698 57D2 E416 9EE7 已核",
      "地址 5290 8400 0985 2788 6E0F 7030 0698 57D2 E416 9EE7 已核",
      "地址 0x52908400 09852788 6E0F7030 069857D2 E4169EE7",
      "地址 0x5290\u30008400\u30000985\u30002788\u30006E0F\u30007030\u30000698\u300057D2\u3000E416\u30009EE7",
      "地址 0x5290\u00a08400\u00a00985\u00a02788\u00a06E0F\u00a07030\u00a00698\u00a057D2\u00a0E416\u00a09EE7",
      "地址 0x5290840009852788\u200B6E0F7030069857D2E4169EE7",
      "地址\n0x5290 8400 0985 2788\n6E0F 7030 0698 57D2 E416 9EE7",
      "地址 ０ｘ52908400098527886E0F7030069857D2E4169EE7",
      "地址 ０ｘ５２９０８４０００９８５２７８８６Ｅ０Ｆ７０３００６９８５７Ｄ２Ｅ４１６９ＥＥ７",
      "收到 " + TRON,
      "地址" + TRON + "已核",
      "地址 Ｔvd9ERMQiVtGxUa8hzkc1kY3ZFmvtCeSZv",
      "地址 Tvd9ER\u3000MQiVtGxUa8hzkc1kY3ZF\u200Bmvt CeSZv",
      "地址 Tvd9ERMQ iVtGxUa8 hzkc1kY3 ZFmvtCeS Zv",
      "两个地址 " + EVM + " 和 " + TRON,
      "addr" + TRON,
      TRON + "ok",
      "1" + TRON,
      "地址 Tvd9 ERMQ iVtG xUa8 hzkc 1kY3 ZFmv tCeS Zv",
      "地址 Tv d9ERMQiVtGxUa8hzkc1kY3ZFmvtCeSZv",
      "地址 0x 5290 8400 0985 2788 6E0F 7030 0698 57D2 E416 9EE7");

  /** 另一个真 TRON 地址（有数字），和一个整段写、没有数字的 TRON 形式 */
  static final String TRON2 = "TQn9Y2khEsLJW1ChVWFMSMeRDow5KcbLSE";
  static final String TRON_NO_DIGIT = "TQnYkhEsLJWChVWFMSMeRDowKcbLSEabcd";
  static final String DIGITS40 = "1234567890123456789012345678901234567890";

  /**
   * #285 复审补的探针（crm-a-batch#3）：主会话给的 9 种写法，其中 "TRC20" 贴地址带冒号、不带冒号各一条，共 10 条；每条是输入、地址中段（输出里不许再有）。
   */
  static final java.util.List<String[]> PROBES_285 = java.util.List.of(
      new String[] {"地址 TQn9Y2khEsLJW1ChV\nWFMSMeRDow5KcbLSE 已核", "EsLJW1ChVWFMSMeRDow"},
      new String[] {"TRC20:" + TRON2, "EsLJW1ChVWFMSMeRDow"},
      new String[] {"TRC20" + TRON2, "EsLJW1ChVWFMSMeRDow"},
      new String[] {"地址 " + HEX + " 已核", "8527886E0F7030069857D2"},
      new String[] {DIGITS40, "7890123456789012345678901234"},
      new String[] {"addr" + EVM + "ok", "8527886E0F7030069857D2"},
      new String[] {"ID" + HEX, "8527886E0F7030069857D2"},
      new String[] {TRON_NO_DIGIT, "EsLJWChVWFMSMeRDowK"},
      new String[] {TRON2 + "a", "EsLJW1ChVWFMSMeRDow"},
      new String[] {"地址 TQn9Y2kh\u200BEsLJW1Ch\u200CVWFMSMeRDow\u2060" + "5KcbLSE 已核", "EsLJW1ChVWFMSMeRDow"});

  @Test
  @DisplayName("新旧对比：固定的一组探针（#279 / #283 / #285 审查实测的写法）每条都打码")
  void 探针都打码() {
    for (String probe : PROBES) {
      String shown = WalletMask.mask(probe);
      String flat = java.text.Normalizer.normalize(shown, java.text.Normalizer.Form.NFKC).replaceAll("[\\s\\u200B]", "");
      assertThat(shown).as("探针：%s", probe).contains("…");
      assertThat(flat).as("探针：%s → %s", probe, shown).doesNotContainIgnoringCase("8527886E0F7030069857D2").doesNotContain("MQiVtGxUa8hzkc1kY3");
    }
    for (String[] p : PROBES_285) {
      String shown = WalletMask.mask(p[0]);
      String flat = java.text.Normalizer.normalize(shown, java.text.Normalizer.Form.NFKC).replaceAll("[\\s\\u200B-\\u200D\\u2060]", "");
      assertThat(shown).as("#285 复审探针：%s", p[0]).contains("…");
      assertThat(flat).as("#285 复审探针：%s → %s", p[0], shown).doesNotContain(p[1]);
    }
  }

  /**
   * 必须原样输出的固定反例（crm-a-batch#3，#285 复审）：#283 时被多打的 7 条——单号、金额、两句英文、"TxID 哈希"、0x + 64 位哈希、"TxID:"贴哈希。
   */
  static final String HASH = "9f2c4e6a8b0d1f3e5a7c9b1d3f5e7a9c0b2d4f6e8a1c3e5b7d9f0a2c4e6b8d0f";
  static final java.util.List<String> KEEP_283 = java.util.List.of(
      "合并处理 2026123100001 2026123100002 2026123100003 2026123100004",
      "金额 1000 2000 3000 4000 5000 6000 7000 8000 9000 2000",
      "The customer requested a refund because the transfer was late",
      "Transfer requested by customer because funds arrived late",
      "TxID " + HASH,
      "0x" + HASH,
      "TxID:" + HASH);

  @Test
  @DisplayName("#283 多打的 7 条固定反例：原样输出")
  void 反例原样() {
    for (String keep : KEEP_283) assertThat(WalletMask.mask(keep)).as(keep).isEqualTo(keep);
  }

  @Test
  @DisplayName("#285 复审 🟡1：TxHash 贴 64 位哈希，不会被当成 TRON 打掉前半截——专门放一个前 28 位没有 0 的哈希，再加 500 个随机哈希")
  void TxHash贴哈希() {
    String no0 = "9f2c4e6a8b1d1f3e5a7c9b1d3f5e7a9c1b2d4f6e8a1c3e5b7d9f1a2c4e6b8d1f";
    assertThat(no0.substring(0, 28)).doesNotContain("0");
    assertThat(WalletMask.mask("TxHash" + no0)).isEqualTo("TxHash" + no0);
    assertThat(WalletMask.mask("TxHash" + no0.toUpperCase())).isEqualTo("TxHash" + no0.toUpperCase());
    java.util.Random r = new java.util.Random(20261231L);
    for (int i = 0; i < 500; i++) {
      StringBuilder h = new StringBuilder();
      for (int k = 0; k < 64; k++) h.append("0123456789abcdef".charAt(r.nextInt(16)));
      String s = "TxHash" + h;
      assertThat(WalletMask.mask(s)).as(s).isEqualTo(s);
    }
    // 真 TRON 后面贴着短的十六进制照样打（不是长串哈希）
    assertThat(WalletMask.mask(TRON2 + "abc123")).isEqualTo("TQn9Y2…bLSEabc123");
  }
}
