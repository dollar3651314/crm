package app.crm.rebate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import app.crm.common.error.BizException;
import app.crm.mtsync.api.MtDirectory;
import app.crm.mtsync.api.MtSync;
import app.crm.rebate.internal.Cells.Cap;
import app.crm.rebate.internal.Cells.Cell;
import app.crm.testsupport.TestClockConfig;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.test.context.ActiveProfiles;

/**
 * AC-08-53（第 5 批 B5-1；R-08-09）：模拟器删掉方案里配过的产品 → 走一遍 MT5 同步 → 方案里那一格标"失效"、新建版本选不到、已有版本不变。
 *
 * <p>用假 {@link MtDirectory}：这一轮给库里现有的全部用户组、全部没删的产品，只少 GBPUSD（不动别的用例的产品；不给账号，账号表不动）。
 * 同步写的 mt_sync_run 用完删掉，GBPUSD 由 {@link #ensureSymbol} 还原。
 */
@SpringBootTest(properties = {"crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-b5-1-symbol", "crm.approval.claim-minutes=1440"})
@ActiveProfiles("test")
@Import({TestClockConfig.class, RebateSymbolGoneDbTest.Cfg.class})
@app.crm.arch.RestoresSharedRows({"mt_group", "mt_symbol"})
class RebateSymbolGoneDbTest extends RebateTestSupport {
  static final class FakeDir implements MtDirectory {
    volatile List<Group> groups = List.of();
    volatile List<Symbol> symbols = List.of();
    volatile List<Account> accounts = List.of();

    @Override
    public List<Group> groups() {
      return groups;
    }

    @Override
    public List<Symbol> symbols() {
      return symbols;
    }

    @Override
    public List<Account> accounts() {
      return accounts;
    }
  }

  @TestConfiguration
  static class Cfg {
    @Bean
    @Primary
    FakeDir rebateFakeDir() {
      return new FakeDir();
    }
  }

  @Autowired
  FakeDir dir;
  @Autowired
  MtSync sync;

  @SuppressWarnings("unchecked")
  static List<Map<String, Object>> cells(Map<String, Object> detail) {
    return (List<Map<String, Object>>) ((Map<String, Object>) detail.get("active")).get("cells");
  }

  /** 同步一轮：MT5 给的是库里现有的组和没删的产品，去掉 gone */
  MtSync.Run syncWithout(String gone) {
    dir.groups = jdbc.query("SELECT name, currency FROM mt_group ORDER BY name", (rs, i) -> new MtDirectory.Group(rs.getString(1), rs.getString(2)));
    List<MtDirectory.Symbol> syms = new ArrayList<>();
    jdbc.query("SELECT symbol, description, path, digits FROM mt_symbol WHERE deleted_at IS NULL AND symbol <> ? ORDER BY symbol", rs -> {
      syms.add(new MtDirectory.Symbol(rs.getString(1), rs.getString(2), rs.getString(3), rs.getInt(4)));
    }, gone);
    dir.symbols = syms;
    // crm-mt5-sync-guard#1：MT5 给的是全部账号——照库里现有的原样给（不变），否则"crm 有、MT5 一个没给"整轮按账号数异常作废
    dir.accounts = jdbc.query("SELECT login, group_name, leverage, balance, credit, opened_at FROM mt_account", (rs, i) -> new MtDirectory.Account(rs.getLong(1),
        rs.getString(2), rs.getObject(3, Integer.class), rs.getBigDecimal(4), rs.getBigDecimal(5), rs.getObject(6, LocalDateTime.class)));
    // 被删的那个上次同步时刻要早于这一轮（别的用例可能把它的同步时刻写得比用例时钟还晚）
    jdbc.update("UPDATE mt_symbol SET synced_at = ? WHERE symbol = ?", LocalDateTime.of(2026, 12, 1, 0, 0), gone);
    long before = jdbc.queryForObject("SELECT COALESCE(MAX(id), 0) FROM mt_sync_run", Long.class);
    try {
      return sync.sync("MANUAL");
    } finally {
      jdbc.update("DELETE FROM mt_sync_run WHERE id > ?", before);
    }
  }

  @Test
  @SuppressWarnings("unchecked")
  @DisplayName("AC-08-53 模拟器删掉产品 GBPUSD（方案里配过）→ 方案里那一格标\"失效\"，新建版本时选不到（options 没有、存草稿被拒）；已有版本不变")
  void ac0853产品删了格子失效() {
    World w = new World();
    ensureSymbol("GBPUSD", "Forex\\GBPUSD", 5);
    Cell gbp = new Cell(w.group, "", "GBPUSD");
    List<Cap> caps = List.of(new Cap(w.cell, new BigDecimal("10.00")), new Cap(gbp, new BigDecimal("8.00")));
    long plan = rebate.create(ctx(w.o1), w.name("标准 G"), caps);
    approve(w.o2, (String) rebate.submit(ctx(w.o1), plan, null, "上线", List.of()).get("approvalNo"));
    Map<String, Object> before = rebate.detail(plan);
    assertThat(cells(before)).allSatisfy(c -> assertThat(c.get("invalid")).isEqualTo(false));
    assertThat((Collection<Object>) rebate.options().get("symbols")).contains("GBPUSD");

    MtSync.Run r = syncWithout("GBPUSD");
    assertThat(r.result()).isEqualTo("OK");
    assertThat(jdbc.queryForObject("SELECT deleted_at IS NOT NULL FROM mt_symbol WHERE symbol = 'GBPUSD'", Boolean.class)).isTrue();

    Map<String, Object> after = rebate.detail(plan);
    Map<String, Object> was = (Map<String, Object>) before.get("active");
    Map<String, Object> now = (Map<String, Object>) after.get("active");
    assertThat(now.get("id")).as("已有版本不变").isEqualTo(was.get("id"));
    assertThat(cells(after)).hasSize(2);
    for (Map<String, Object> c : cells(after)) {
      boolean isGbp = "GBPUSD".equals(c.get("symbol"));
      assertThat(c.get("invalid")).as("格子 %s", c).isEqualTo(isGbp);
    }
    assertThat(cells(after).stream().map(c -> c.get("cap")).toList()).isEqualTo(cells(before).stream().map(c -> c.get("cap")).toList());
    assertThat((Collection<Object>) rebate.options().get("symbols")).doesNotContain("GBPUSD").contains("EURUSD");

    assertThatThrownBy(() -> rebate.saveDraft(ctx(w.o1), plan, caps)).isInstanceOfSatisfying(BizException.class, e -> {
      assertThat(e.code()).isEqualTo("SYMBOL_UNAVAILABLE");
      assertThat(e.getMessage()).contains("GBPUSD");
    });
    rebate.saveDraft(ctx(w.o1), plan, List.of(new Cap(w.cell, new BigDecimal("10.00"))));
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM plan_version WHERE plan_id = ? AND status = 'DRAFT'", Integer.class, plan)).isEqualTo(1);
  }
}
