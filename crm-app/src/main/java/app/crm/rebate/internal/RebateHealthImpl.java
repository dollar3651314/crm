package app.crm.rebate.internal;

import app.crm.rebate.api.RebateHealth;
import java.math.BigDecimal;
import java.sql.Date;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** {@link RebateHealth} 的实现（第 6 批 B6-7）：只普通读。 */
@Component
class RebateHealthImpl implements RebateHealth {
  private final JdbcTemplate jdbc;
  private final CommissionCalcService calc;

  RebateHealthImpl(JdbcTemplate jdbc, CommissionCalcService calc) {
    this.jdbc = jdbc;
    this.calc = calc;
  }

  @Override
  public Optional<Instant> dealsPulledTo() {
    return jdbc.queryForList("SELECT pulled_to_mt5_utc FROM pull_cursor WHERE stream = ?", LocalDateTime.class, CommissionCalcService.STREAM).stream().findFirst()
        .map(t -> t.toInstant(ZoneOffset.UTC));
  }

  private record Item(long deal, long ib, BigDecimal amount) {}

  @Override
  public Recheck recheckDay(LocalDate serverDay) {
    Map<Long, List<Item>> byIb = new LinkedHashMap<>();
    jdbc.query("SELECT deal, ib_id, amount FROM commission_item WHERE server_day = ? ORDER BY ib_id, deal", rs -> {
      Item it = new Item(rs.getLong(1), rs.getLong(2), rs.getBigDecimal(3));
      byIb.computeIfAbsent(it.ib(), k -> new ArrayList<>()).add(it);
    }, Date.valueOf(serverDay));
    int checked = 0;
    int incomplete = 0;
    int mismatchCount = 0;
    List<Mismatch> mismatches = new ArrayList<>();
    for (Map.Entry<Long, List<Item>> e : byIb.entrySet()) {
      List<Item> items = e.getValue();
      List<Optional<CommissionCalcService.Recomputed>> again = calc.recomputeAll(items.stream().map(Item::deal).toList(), e.getKey());
      for (int i = 0; i < items.size(); i++) {
        Item it = items.get(i);
        Optional<CommissionCalcService.Recomputed> r = again.get(i);
        checked++;
        if (r.isPresent() && r.get().incomplete()) {
          incomplete++;
          continue;
        }
        BigDecimal should = r.map(CommissionCalcService.Recomputed::amount).orElse(BigDecimal.ZERO.setScale(2));
        if (should.compareTo(it.amount()) != 0) {
          mismatchCount++;
          if (mismatches.size() < MISMATCH_MAX) mismatches.add(new Mismatch(it.deal(), it.ib(), it.amount(), should));
        }
      }
    }
    return new Recheck(serverDay, checked, mismatchCount, List.copyOf(mismatches), incomplete);
  }
}
