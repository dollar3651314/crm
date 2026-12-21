package app.crm.payment.deposit;

import app.crm.common.error.BizException;
import app.crm.common.time.ServerTime;
import app.crm.customer.api.Customers;
import app.crm.funds.api.FundTx;
import app.crm.funds.api.FundTxService;
import app.crm.payment.api.TopUpArrivals;
import app.crm.payment.topup.TopUpClient;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;

/** {@link TopUpArrivals} 的实现（第 6 批 B6-4）：逐客户查 TopUP 到账，按（链、交易哈希）找 crm 的入金单。只读。 */
@Service
class TopUpArrivalsService implements TopUpArrivals {
  private static final Logger log = LoggerFactory.getLogger(TopUpArrivalsService.class);

  private final JdbcTemplate jdbc;
  private final Customers customers;
  private final FundTxService funds;
  private final TopUpClient topup;

  TopUpArrivalsService(JdbcTemplate jdbc, Customers customers, FundTxService funds, TopUpClient topup) {
    this.jdbc = jdbc;
    this.customers = customers;
    this.funds = funds;
    this.topup = topup;
  }

  @Override
  public Day arrivals(LocalDate serverDay) {
    List<Long> ids = jdbc.queryForList("SELECT DISTINCT customer_id FROM deposit_address ORDER BY customer_id", Long.class);
    List<Arrival> out = new ArrayList<>();
    List<Long> failed = new ArrayList<>();
    for (Long id : ids) {
      JsonNode res;
      try {
        res = topup.deposits(customers.get(id).no());
      } catch (RuntimeException e) {
        // 查失败的客户不判（13.7、AC-13-03）：不出假差异，批次覆盖少这一个
        failed.add(id);
        if (!(e instanceof BizException b && ("TOPUP_URL_MISSING".equals(b.code()) || "TOPUP_KEY_MISSING".equals(b.code())))) {
          log.warn("TopUP 入金对账：客户 {} 查到账失败：{}", id, e.toString());
        }
        continue;
      }
      for (JsonNode item : res.path("items")) {
        Item it = Item.of(item);
        if (it == null || !serverDay.equals(ServerTime.serverDay(it.at()))) continue;
        Long fundId = TopUpCallbackService.bookedFund(jdbc, id, it.chain(), it.txid());
        FundTx fund = fundId == null ? null : funds.byId(fundId);
        out.add(new Arrival(id, it.depositId(), it.chain(), it.txid(), it.amountRaw(), it.at(), fund == null ? null : fund.id(),
            fund == null ? null : (fund.paidAmount() == null ? fund.amount() : fund.paidAmount())));
      }
    }
    return new Day(List.copyOf(out), ids.size() - failed.size(), ids.size(), List.copyOf(failed));
  }

  /** TopUP 到账列表里的一项（{@code GET /api/v1/deposits} 的 items[]）；缺编号 / 交易哈希、链不认识、时刻不对的返回 null（不判） */
  record Item(String depositId, String chain, String address, String txid, String amountRaw, String feeRaw, Instant at) {
    static Item of(JsonNode item) {
      String id = item.path("id").asString("").strip();
      String txid = item.path("txid").asString("").strip();
      if (id.isEmpty() || txid.isEmpty()) return null;
      String chain;
      try {
        chain = TopUpCallbackService.chain(item);
      } catch (BizException e) {
        return null;
      }
      Instant at;
      try {
        at = Instant.parse(item.path("time").asString(""));
      } catch (RuntimeException e) {
        return null;
      }
      return new Item(id, chain, item.path("address").asString(null), txid, item.path("amount").asString("0").strip(),
          item.path("fee").asString("0").strip(), at);
    }
  }
}
