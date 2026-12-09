package app.crm.common;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import app.crm.common.docno.DocNo;
import app.crm.common.docno.DocNo.Type;
import java.time.LocalDate;
import org.junit.jupiter.api.Test;

/** 单号格式和 MT5 备注（技术方案 3.6）。 */
class DocNoTest {
  static final LocalDate DAY = LocalDate.parse("2026-12-09");

  @Test
  void 格式和备注长度() {
    String no = DocNo.format(Type.DEP, DAY, 1);
    assertThat(no).isEqualTo("DEP-261209-000001");
    assertThat(DocNo.mt5Comment(no)).isEqualTo("CRM#DEP-261209-000001").hasSize(21);
    String big = DocNo.format(Type.COM, DAY, 1_000_000);
    assertThat(big).isEqualTo("COM-261209-1000000");
    assertThat(DocNo.mt5Comment(big)).hasSize(22).hasSizeLessThanOrEqualTo(31);
  }

  @Test
  void 从备注认出单号_别人的备注不认() {
    assertThat(DocNo.fromMt5Comment("CRM#W2M-261209-000123")).isEqualTo("W2M-261209-000123");
    assertThat(DocNo.fromMt5Comment("manual")).isNull();
    assertThat(DocNo.fromMt5Comment("CRM#XYZ-261209-000001")).isNull();
    assertThatThrownBy(() -> DocNo.format(Type.DEP, DAY, 0)).isInstanceOf(IllegalArgumentException.class);
  }
}
