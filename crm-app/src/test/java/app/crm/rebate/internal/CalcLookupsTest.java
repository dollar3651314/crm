package app.crm.rebate.internal;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

/**
 * B214/B222：提佣核对批量重算在内存里挑段（{@link CalcLookups#segAt}、{@link CalcLookups#verAt}），要和写明细逐条查库的 SQL（{@link CalcLookups#SEG_AT}、
 * {@link CalcLookups#VER_AT}）挑出同一段。造一个没人用的账号，写一组故意刁钻的组段 / 归属段（起点为空、起点相同靠 id 定、段落重叠、终点 = 查询时刻、带毫秒的时刻），
 * 在每个边界前后逐一比两边的结果。
 */
@SpringBootTest(properties = {"crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-b214-lookups"})
@ActiveProfiles("test")
class CalcLookupsTest {
  @Autowired JdbcTemplate jdbc;

  static final LocalDateTime T0 = LocalDateTime.parse("2031-03-01T10:00:00");
  static final LocalDateTime T1 = T0.plusHours(1);
  static final LocalDateTime T2 = T0.plusHours(2);
  static final LocalDateTime T3 = T0.plusHours(3);
  /** 组段同一账号只能有一段终点为空（uk_account_group_log_open），别的"不封口"段用很远的终点 */
  static final LocalDateTime FAR = T3.plusYears(100);

  long login() {
    return 9_000_000_000L + ThreadLocalRandom.current().nextLong(1_000_000_000L);
  }

  void seg(long login, String group, Long ib, LocalDateTime from, LocalDateTime to) {
    jdbc.update("INSERT INTO account_group_log (login, old_group, new_group, effective_from_mt5_utc, effective_to_mt5_utc) VALUES (?, NULL, ?, ?, ?)", login, group, from, to);
    jdbc.update("INSERT INTO account_attr_log (login, ib_id, effective_from_mt5_utc, effective_to_mt5_utc, source, created_at) VALUES (?, ?, ?, ?, 'OPEN', NOW(3))", login, ib,
        from, to);
  }

  static List<LocalDateTime> probes() {
    List<LocalDateTime> out = new ArrayList<>();
    for (LocalDateTime b : List.of(T0, T1, T2, T3)) {
      out.add(b.minusSeconds(1));
      out.add(b);
      out.add(b.plusNanos(500_000_000));
      out.add(b.plusSeconds(1));
    }
    out.add(T0.minusYears(5));
    out.add(T3.plusYears(5));
    return out;
  }

  @Test
  @DisplayName("段落类（组段、归属段、上级段同一条件）：内存挑段和逐条 SQL 每个边界前后都一致")
  void segmentsMatchSql() {
    long login = login();
    seg(login, "g-null-null", 6L, null, FAR); // 起点终点都为空、id 小：被后面同样起点为空的段盖过
    seg(login, "g-null-open", 1L, null, T1); // 第一段（不设起点）
    seg(login, "g-T0-open", 2L, T0, null); // 和上一段在 [T0, T1) 重叠：起点非空的优先
    seg(login, "g-T1-T2-a", 3L, T1, T2);
    seg(login, "g-T1-T2-b", null, T1, T2); // 起点相同：id 大的优先；归属段里上级为空
    seg(login, "g-T2-T3", 5L, T2, T3); // 终点 = T3：T3 不在段里
    CalcLookups direct = CalcLookups.direct(jdbc);
    CalcLookups pre = CalcLookups.preloaded(jdbc);
    List<String> seen = new ArrayList<>();
    for (LocalDateTime t : probes()) {
      assertThat(pre.groupAt(login, t)).as("组段 t=%s", t).isEqualTo(direct.groupAt(login, t));
      assertThat(pre.attrAt(login, t)).as("归属段 t=%s", t).isEqualTo(direct.attrAt(login, t));
      seen.add(direct.groupAt(login, t));
    }
    // 造的数真的覆盖了这几种情况（不是两边都返回同一个默认值）
    assertThat(seen).contains("g-null-open", "g-T0-open", "g-T1-T2-b", "g-T2-T3").doesNotContain("g-T1-T2-a", "g-null-null");
    assertThat(direct.groupAt(login() + 1, T0)).isNull();
    assertThat(pre.groupAt(login() + 1, T0)).isNull();
  }

  @Test
  @DisplayName("版本类（链路额度版本、方案绑定、方案版本同一条件）：起点为空的不算、起点降序 id 降序——内存挑段和 VER_AT 的 SQL 每个边界前后都一致")
  void versionsMatchSql() {
    long login = login();
    seg(login, "v-null", 1L, null, FAR); // 起点为空：版本类不算
    seg(login, "v-T0-T2", 2L, T0, T2);
    seg(login, "v-T1-open-a", 3L, T1, FAR);
    seg(login, "v-T1-open-b", 4L, T1, null);
    seg(login, "v-T2-T3", 5L, T2, T3);
    List<CalcLookups.Seg> all = jdbc.query(CalcLookups.GROUP, (rs, i) -> new CalcLookups.Seg(rs.getLong(1), rs.getObject(2, LocalDateTime.class),
        rs.getObject(3, LocalDateTime.class), null, rs.getString(4)), login);
    List<String> seen = new ArrayList<>();
    for (LocalDateTime t : probes()) {
      List<String> sql = jdbc.queryForList("SELECT new_group FROM account_group_log WHERE login = ?" + CalcLookups.VER_AT, String.class, login, t, t);
      CalcLookups.Seg mem = CalcLookups.verAt(all, t);
      assertThat(mem == null ? null : mem.text()).as("t=%s", t).isEqualTo(sql.isEmpty() ? null : sql.get(0));
      seen.add(mem == null ? null : mem.text());
    }
    assertThat(seen).contains(null, "v-T0-T2", "v-T1-open-b", "v-T2-T3").doesNotContain("v-null", "v-T1-open-a");
  }
}
