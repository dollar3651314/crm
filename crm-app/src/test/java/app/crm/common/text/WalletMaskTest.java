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
  }

  @Test
  @DisplayName("不打码：41 位十六进制整词、有一段少于 4 位的不并（0x 单独一段时后面 40 位自己打码）")
  void 边界() {
    String hex41 = HEX + "A";
    assertThat(WalletMask.mask("编号 " + hex41)).isEqualTo("编号 " + hex41);
    // 并起来正好 0x + 40 位，但中间有两段只有 2 位：不并
    String pieces = "编号 0x5290 8400 09 85 2788 6E0F 7030 0698 57D2 E416 9EE7";
    assertThat(WalletMask.mask(pieces)).isEqualTo(pieces);
    String head = "编号 0x 52908400098527886E0F7030069857D2E4169EE7";
    assertThat(WalletMask.mask(head)).isEqualTo("编号 0x 529084…9EE7");
  }
}
