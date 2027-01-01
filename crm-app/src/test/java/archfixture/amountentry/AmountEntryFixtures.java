package archfixture.amountentry;

import java.math.BigDecimal;
import java.util.List;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** {@code AmountEntryStrictTest} 的反例：请求体里没标严格解析的 BigDecimal（含嵌在 List 里的）、控制器里自己 new BigDecimal(String) */
public final class AmountEntryFixtures {
  private AmountEntryFixtures() {}

  public record Inner(@tools.jackson.databind.annotation.JsonDeserialize(using = app.crm.common.money.Amounts.Strict.class) BigDecimal ok, BigDecimal bad) {}

  public record Body(String name, BigDecimal amount, List<Inner> rows,
      @tools.jackson.databind.annotation.JsonDeserialize(using = app.crm.common.money.Amounts.Strict.class) BigDecimal fine) {}

  public record Plain(String amount) {}

  @RestController
  public static class BadController {
    @PostMapping("/x")
    public Object create(@RequestBody Body b) {
      return b;
    }

    @PostMapping("/y")
    public Object parse(@RequestBody Plain p) {
      return new BigDecimal(p.amount());
    }
  }

  @RestController
  public static class GoodController {
    @PostMapping("/z")
    public Object parse(@RequestBody Plain p) {
      return app.crm.common.money.Amounts.parse(p.amount());
    }
  }
}
