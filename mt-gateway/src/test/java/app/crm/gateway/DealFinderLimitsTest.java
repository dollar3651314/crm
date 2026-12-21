package app.crm.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;

/**
 * 第 6 批 B6-6（#120 审查 🟡3 升必修）：按备注找成交时，"查不全"不能当"没找到"——crm 的划转日对账会把"没找到"当成 MT5 没这笔去解冻。
 * 回包不是列表、翻满 {@link DealFinder#MAX_PAGES} 页最后一页还是满的，都要抛（控制器回 502，crm 当查询出错继续冻结）。
 */
class DealFinderLimitsTest {
  static final JsonMapper JSON = JsonMapper.builder().build();

  /** 不连 MT5：每次 deal/get_page 按 offset 交给 page 生成回包 */
  static DealFinder finder(Function<Long, JsonNode> page, List<Long> offsets) {
    GatewayProperties props = new GatewayProperties("http://127.0.0.1:1", "", "", Duration.ofSeconds(1), List.of("deal/get_page"));
    Mt5Client c = new Mt5Client(props, false) {
      @Override
      public Result execute(String command, Map<String, ?> params) {
        long offset = ((Number) params.get("offset")).longValue();
        offsets.add(offset);
        return new Result(Outcomes.Outcome.DONE, "0", page.apply(offset), false, false);
      }
    };
    return new DealFinder(c);
  }

  static ArrayNode deals(int n, String comment) {
    ArrayNode a = JSON.createArrayNode();
    for (int i = 0; i < n; i++) {
      a.addObject().put("Deal", 1000 + i).put("Comment", comment).put("Profit", 30.0).put("Action", "2").put("Time", 1L);
    }
    return a;
  }

  @Test
  @DisplayName("最后一页不满 = 翻完了：照常返回备注相等的那些")
  void partialLastPage() {
    List<Long> offsets = new ArrayList<>();
    DealFinder f = finder(o -> o == 0 ? deals(DealFinder.PAGE, "x") : deals(3, "CRM#W2M-1"), offsets);
    assertThat(f.byRemark(1, "CRM#W2M-1", 0, 10)).hasSize(3);
    assertThat(offsets).containsExactly(0L, (long) DealFinder.PAGE);
  }

  @Test
  @DisplayName("翻满 50 页最后一页还是满的 → 抛（不把翻到的部分当全部）")
  void truncatedThrows() {
    List<Long> offsets = new ArrayList<>();
    DealFinder f = finder(o -> deals(DealFinder.PAGE, "x"), offsets);
    assertThatThrownBy(() -> f.byRemark(1, "CRM#W2M-1", 0, 10)).isInstanceOf(IllegalStateException.class).hasMessageContaining("还没翻完");
    assertThat(offsets).hasSize(DealFinder.MAX_PAGES);
  }

  @Test
  @DisplayName("回包不是列表（空 / 对象）→ 抛，不当这一页没有")
  void notArrayThrows() {
    assertThatThrownBy(() -> finder(o -> null, new ArrayList<>()).byRemark(1, "CRM#W2M-1", 0, 10)).isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() -> finder(o -> JSON.createObjectNode().put("error", "x"), new ArrayList<>()).byRemark(1, "CRM#W2M-1", 0, 10))
        .isInstanceOf(IllegalStateException.class);
  }
}
