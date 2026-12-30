package app.crm.customer.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** 客户号格式、校验字符、输入规范化、分段显示（PR-③ 方案 6.3；C162）。纯单元测试，不连库。 */
class CustomerNoTest {
  /** 固定种子：失败能复现 */
  static List<String> samples(int n) {
    Random r = new Random(20261214L);
    List<String> l = new ArrayList<>();
    for (int i = 0; i < n; i++) l.add(CustomerNo.generate(r));
    return l;
  }

  @Test
  @DisplayName("B0 格式：C + 10 个随机 + 1 个校验 = 12 个字符，只用 Crockford Base32（没有 I L O U），放得进 VARCHAR(16)")
  void 格式() {
    for (String no : samples(2000)) {
      assertThat(no).hasSize(CustomerNo.LENGTH).hasSize(12).startsWith("C").matches("C[0-9A-HJKMNP-TV-Z]{11}");
      assertThat(no).doesNotContain("I", "L", "O", "U", "-", " ");
      assertThat(CustomerNo.isNew(no)).isTrue();
      assertThat(CustomerNo.isOld(no)).isFalse();
    }
    assertThat(CustomerNo.ALPHABET).hasSize(32);
    assertThat(new HashSet<>(CustomerNo.ALPHABET.chars().boxed().toList())).hasSize(32);
  }

  @Test
  @DisplayName("B0 不可推算：随机部分 10 个位置每个都用到全部 32 个字符；2000 个号没有重复、按生成先后排不出顺序")
  void 随机() {
    List<String> l = samples(2000);
    assertThat(new HashSet<>(l)).hasSize(l.size());
    for (int pos = 1; pos <= CustomerNo.RANDOM_CHARS; pos++) {
      Set<Character> seen = new HashSet<>();
      for (String no : l) seen.add(no.charAt(pos));
      assertThat(seen).as("第 %d 位", pos).hasSize(32);
    }
    // 先后生成的号按字典序不是递增的（序号类编号会是）
    int ascending = 0;
    for (int i = 1; i < l.size(); i++) if (l.get(i).compareTo(l.get(i - 1)) > 0) ascending++;
    assertThat(ascending).isBetween(800, 1200);
  }

  @Test
  @DisplayName("B0 校验字符：任何一个字符抄错都查得出（全量枚举 300 个号 × 11 个位置 × 31 种错法）")
  void 单字符抄错() {
    for (String no : samples(300)) {
      for (int i = 1; i < no.length(); i++) {
        for (char c : CustomerNo.ALPHABET.toCharArray()) {
          if (c == no.charAt(i)) continue;
          String bad = no.substring(0, i) + c + no.substring(i + 1);
          assertThat(CustomerNo.isNew(bad)).as("%s → %s", no, bad).isFalse();
        }
      }
    }
  }

  @Test
  @DisplayName("B0 校验字符：相邻两个字符对调，除 0↔Z 外都查得出；0↔Z 是 Luhn mod 32 的已知例外（N 是偶数时 0 和 N−1 对调校验和不变）")
  void 相邻对调() {
    for (String no : samples(300)) {
      for (int i = 1; i + 1 < no.length(); i++) {
        char a = no.charAt(i);
        char b = no.charAt(i + 1);
        if (a == b) continue;
        String swapped = no.substring(0, i) + b + a + no.substring(i + 2);
        boolean zeroAndZ = (a == '0' && b == 'Z') || (a == 'Z' && b == '0');
        if (zeroAndZ) {
          assertThat(CustomerNo.isNew(swapped)).as("已知例外 %s → %s", no, swapped).isTrue();
        } else {
          assertThat(CustomerNo.isNew(swapped)).as("%s → %s", no, swapped).isFalse();
        }
      }
    }
    // 例外本身也构造一个确定的断言（不靠随机样本里碰巧有 0Z 相邻）
    String body = "0Z23456789";
    String no = "C" + body + CustomerNo.checkChar(body);
    String swapped = "C" + "Z0" + body.substring(2) + no.charAt(11);
    assertThat(CustomerNo.isNew(no)).isTrue();
    assertThat(CustomerNo.isNew(swapped)).as("0↔Z 对调查不出（已知例外）").isTrue();
  }

  @Test
  @DisplayName("B0 输入规范化：小写、空格、连字符、制表符和不换行空格、O→0、I/L→1 都认；校验不对、长度不对、混进别的字符都不认")
  void 规范化() {
    String no = "C" + "8M3QZ7KD2X" + CustomerNo.checkChar("8M3QZ7KD2X");
    assertThat(no).isEqualTo("C8M3QZ7KD2X6");
    assertThat(CustomerNo.normalize("c8m3 qz7k d2x6")).contains(no);
    assertThat(CustomerNo.normalize(" C8M3-QZ7K-D2X6 ")).contains(no);
    // crm-regression-fix-b#1 第 5 项：全角字母数字、全角空格、全角连字符
    assertThat(CustomerNo.normalize("Ｃ８Ｍ３　ＱＺ７Ｋ－Ｄ２Ｘ６")).contains(no);
    assertThat(CustomerNo.normalize("ｃ８ｍ３ｑｚ７ｋｄ２ｘ６")).contains(no);
    assertThat(CustomerNo.normalize("C8M3\tQZ7K D2X6")).contains(no);
    String withZeroOne = "C" + "01ABCDEFGH" + CustomerNo.checkChar("01ABCDEFGH");
    assertThat(CustomerNo.normalize(withZeroOne.replace('0', 'O').replace('1', 'l'))).contains(withZeroOne);
    assertThat(CustomerNo.normalize(withZeroOne.replace('1', 'I'))).contains(withZeroOne);
    assertThat(CustomerNo.normalize("C8M3QZ7KD2X7")).as("校验字符不对").isEmpty();
    assertThat(CustomerNo.normalize("C8M3QZ7KD2X")).as("少一位").isEmpty();
    assertThat(CustomerNo.normalize("C8M3QZ7KD2X66")).as("多一位").isEmpty();
    assertThat(CustomerNo.normalize("X8M3QZ7KD2X6")).as("前缀不对").isEmpty();
    assertThat(CustomerNo.normalize("C8M3QZ7KD2XU")).as("U 不在字符集里").isEmpty();
    assertThat(CustomerNo.normalize("c8m3qz7kd2x6@example.test")).as("邮箱不是客户号").isEmpty();
    assertThat(CustomerNo.normalize("C8M3" + " ".repeat(CustomerNo.INPUT_MAX) + "QZ7KD2X6")).as("超长输入不处理").isEmpty();
    assertThat(CustomerNo.normalize(null)).isEmpty();
    assertThat(CustomerNo.normalize("")).isEmpty();
  }

  @Test
  @DisplayName("B0 和别的编号不混：旧客户号照认、推广码 IB…、权限点 KH-01、MT5 登录号（纯数字）、审批单号都不是客户号")
  void 不混() {
    assertThat(CustomerNo.normalize("KH-261209-000001")).contains("KH-261209-000001");
    assertThat(CustomerNo.normalize(" kh-261209-000001 ")).contains("KH-261209-000001");
    assertThat(CustomerNo.isOld("KH-261209-000001")).isTrue();
    assertThat(CustomerNo.isValid("KH-261209-000001")).isTrue();
    assertThat(CustomerNo.normalize("IB3F7A9C21")).isEmpty();
    assertThat(CustomerNo.normalize("KH-01")).isEmpty();
    assertThat(CustomerNo.normalize("50012345")).isEmpty();
    assertThat(CustomerNo.normalize("123456789012")).as("12 位纯数字（像 MT5 号）").isEmpty();
    assertThat(CustomerNo.normalize("APR-261209-000001")).isEmpty();
    // 推广码当作客户号输入：IB + 8 个十六进制，最多 10 个字符，不以 C 开头
    for (int i = 0; i < 200; i++) {
      String promo = "IB" + String.format("%08X", new Random(i).nextInt());
      assertThat(CustomerNo.normalize(promo)).isEqualTo(Optional.empty());
    }
  }

  @Test
  @DisplayName("B0 分段显示：新号 4-4-4（14 个字符，邮件变量上限 16 放得下）；旧号原样")
  void 显示() {
    assertThat(CustomerNo.display("C8M3QZ7KD2X6")).isEqualTo("C8M3 QZ7K D2X6").hasSizeLessThanOrEqualTo(16);
    assertThat(CustomerNo.display("KH-261209-000001")).isEqualTo("KH-261209-000001");
    assertThat(CustomerNo.display(null)).isNull();
    assertThat(CustomerNo.normalize(CustomerNo.display("C8M3QZ7KD2X6"))).contains("C8M3QZ7KD2X6");
  }
}
