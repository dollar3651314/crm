package app.crm.common.text;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** 员工手写原因里的钱包地址打码（35 LB-11；crm-scope-fix#2，#279 审查 🟡2：探针实测的每种绕过写法各一条） */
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
}
