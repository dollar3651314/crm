package app.crm.funds.withdraw;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** crm-a-batch#3（#144 审查 🟡6）：TRC20 收款地址核 base58 校验和（纯单元测试） */
class TronChecksumTest {
  @Test
  @DisplayName("真地址过；抄错一位、两位对调、版本字节不是 0x41（校验和对得上的也不过）都不过")
  void checksum() {
    for (String ok : new String[] {"TPL3gGZGY7JtWyEh512vRhYyYFTLPgWcxu", "TLa2f6VPqDgRE67v1736s7bJ8Ray5wYjU7", "TQn9Y2khEsLJW1ChVWFMSMeRDow5KcbLSE",
        "TR7NHqjeKQxGTCi8q8ZY4pL8otSzgjLj6t"}) {
      assertThat(WithdrawalPayoutService.tronChecksumOk(ok)).as(ok).isTrue();
    }
    String a = "TPL3gGZGY7JtWyEh512vRhYyYFTLPgWcxu";
    assertThat(WithdrawalPayoutService.tronChecksumOk(a.substring(0, 33) + "v")).as("最后一位错").isFalse();
    assertThat(WithdrawalPayoutService.tronChecksumOk(a.substring(0, 5) + a.charAt(6) + a.charAt(5) + a.substring(7))).as("两位对调").isFalse();
    assertThat(WithdrawalPayoutService.tronChecksumOk("Tvd9ERMQiVtGxUa8hzkc1kY3ZFmvtCeSZv")).as("旧用例里编的地址").isFalse();
    assertThat(WithdrawalPayoutService.tronChecksumOk("TQ8yZZEND1111111111111111111111111")).isFalse();
    assertThat(WithdrawalPayoutService.tronChecksumOk("Tzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzz")).as("最大的 34 位").isFalse();
    // 校验和对得上、T 开头 34 位，但版本字节是 0x40 / 0x42（不是 TRON 主网地址）
    assertThat(WithdrawalPayoutService.tronChecksumOk("T7m4x6b48uF8FN7SCmSJJ4sWvzFyeQToyB")).as("版本 0x40").isFalse();
    assertThat(WithdrawalPayoutService.tronChecksumOk("TvSGvKBdZGAstEPcFc6wGKR6Bzms4hqavw")).as("版本 0x42").isFalse();
  }
}
