package app.crm.common.trace;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** 追踪号：合法的沿用，不合法的（防日志注入）换新的。 */
class TraceIdFilterTest {
  @Test
  void 沿用合法的_换掉不合法的() {
    assertThat(TraceIdFilter.accept("abcd-1234-efgh")).isEqualTo("abcd-1234-efgh");
    assertThat(TraceIdFilter.accept("bad\nvalue")).hasSize(32).doesNotContain("\n");
    assertThat(TraceIdFilter.accept(null)).hasSize(32);
  }
}
