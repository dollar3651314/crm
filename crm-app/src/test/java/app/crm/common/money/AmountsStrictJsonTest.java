package app.crm.common.money;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import app.crm.common.error.BizException;
import app.crm.funds.adjustment.AdminAdjustmentsController;
import app.crm.funds.withdraw.AdminWithdrawSettingsController;
import app.crm.rebate.web.AdminRebateController;
import java.math.BigDecimal;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

/**
 * crm-accept-fix#1（整体验收 🟡1：后台调账收了 JSON 数字 1e1）：后台几个请求体里的 BigDecimal 金额字段按 {@link Amounts.Strict} 解析——
 * JSON 数字和字符串两种写法都按原文查：1e1、"1e1"、全角"１"都拒（原因链里是 400 AMOUNT_INVALID reason=FORMAT）；正常的 100、"100.50"、null 照收。
 * 接到 HTTP 上回 400 的在 {@code ReconDiffPageTest}（调账）、{@code SystemParamsTest}（出金设置）。
 */
class AmountsStrictJsonTest {
  static final JsonMapper JSON = JsonMapper.builder().build();

  static BizException bizIn(Throwable t) {
    for (Throwable x = t; x != null; x = x.getCause()) if (x instanceof BizException b) return b;
    return null;
  }

  static void refused(Class<?> type, String json) {
    assertThatThrownBy(() -> JSON.readValue(json, type)).as(type.getSimpleName() + " " + json).satisfies(t -> {
      BizException b = bizIn(t);
      assertThat(b).as("原因链里有 BizException").isNotNull();
      assertThat(b.code()).isEqualTo("AMOUNT_INVALID");
      assertThat(b.extra()).containsEntry("reason", "FORMAT");
    });
  }

  static final String[] BAD = {"1e1", "1E1", "1e-2", "\"1e1\"", "\"1e0\"", "\"\uFF11\"", "\"+1\"", "\"1,000\"", "\".5\"", "true", "[1]", "{\"a\":1}"};

  @Test
  @DisplayName("后台调账 CreateBody.amount：数字 100 / 字符串 \"100.50\" 照收；1e1、\"1e1\"、全角、正号、千分位、.5、布尔、数组、对象都拒 AMOUNT_INVALID FORMAT")
  void adjustment() throws Exception {
    Class<?> t = AdminAdjustmentsController.CreateBody.class;
    assertThat(((AdminAdjustmentsController.CreateBody) JSON.readValue("{\"amount\":100}", t)).amount()).isEqualByComparingTo("100");
    assertThat(((AdminAdjustmentsController.CreateBody) JSON.readValue("{\"amount\":\"100.50\"}", t)).amount().toPlainString()).isEqualTo("100.50");
    assertThat(((AdminAdjustmentsController.CreateBody) JSON.readValue("{\"amount\":100.50}", t)).amount().toPlainString()).isEqualTo("100.50");
    assertThat(((AdminAdjustmentsController.CreateBody) JSON.readValue("{\"amount\":null}", t)).amount()).isNull();
    for (String v : BAD) refused(t, "{\"amount\":" + v + "}");
  }

  @Test
  @DisplayName("后台出金设置 Update 的 min / maxPerTx / maxPerDay：三个字段各自 1e1、\"1e1\"、全角都拒；正常值、不填照收")
  void withdrawSettings() throws Exception {
    Class<?> t = AdminWithdrawSettingsController.Update.class;
    AdminWithdrawSettingsController.Update ok = (AdminWithdrawSettingsController.Update) JSON.readValue("{\"min\":10,\"maxPerTx\":\"5000\",\"maxPerDay\":20000.5}", t);
    assertThat(ok.min()).isEqualByComparingTo("10");
    assertThat(ok.maxPerTx()).isEqualByComparingTo("5000");
    assertThat(ok.maxPerDay()).isEqualByComparingTo("20000.5");
    assertThat(((AdminWithdrawSettingsController.Update) JSON.readValue("{\"enabled\":true}", t)).min()).isNull();
    for (String f : new String[] {"min", "maxPerTx", "maxPerDay"}) {
      for (String v : BAD) refused(t, "{\"" + f + "\":" + v + "}");
    }
  }

  @Test
  @DisplayName("后台返佣：一格上限 CellBody.cap、每手额度 RateBody.rate（嵌在 ChainBody.rates 里也一样）：1e1、\"1e1\"、全角都拒；正常值、null（没填）照收")
  void rebate() throws Exception {
    assertThat(((AdminRebateController.CellBody) JSON.readValue("{\"cap\":\"12.00\"}", AdminRebateController.CellBody.class)).cap()).isEqualByComparingTo("12");
    assertThat(((AdminRebateController.RateBody) JSON.readValue("{\"ib\":1,\"rate\":null}", AdminRebateController.RateBody.class)).rate()).isNull();
    assertThat(((AdminRebateController.RateBody) JSON.readValue("{\"ib\":1,\"rate\":5}", AdminRebateController.RateBody.class)).rate()).isEqualByComparingTo("5");
    for (String v : BAD) {
      refused(AdminRebateController.CellBody.class, "{\"cap\":" + v + "}");
      refused(AdminRebateController.RateBody.class, "{\"ib\":1,\"rate\":" + v + "}");
      refused(AdminRebateController.ChainBody.class, "{\"bottomIbId\":1,\"rates\":[{\"ib\":1,\"rate\":" + v + "}]}");
    }
  }

  @Test
  @DisplayName("没标严格解析的 BigDecimal（对照）：Jackson 默认把 1e1 收成 10——说明上面拒掉靠的是 Amounts.Strict")
  void plainJacksonAccepts() throws Exception {
    record Plain(BigDecimal amount) {}
    assertThat(JSON.readValue("{\"amount\":1e1}", Plain.class).amount()).isEqualByComparingTo("10");
    assertThat(JSON.readValue("{\"amount\":\"1e1\"}", Plain.class).amount()).isEqualByComparingTo("10");
  }
}
