package app.crm.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import jakarta.servlet.http.Cookie;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * B223（#99 审查，安全）：客户列表、档案的"上级 IB"。{@code customer.parent_ib_id} 存的是上级 IB 的<b>客户 id</b>，以前拿它连
 * {@code ib_node.id}，会把 ib_node.id 碰巧等于这个客户 id 的另一位 IB（可能在数据范围外）的姓名、客户号显示成上级。
 * 造数故意让"另一位 IB"的 ib_node.id = 上级 IB 的客户 id（诱饵），两位 IB 都挂在别的团队的销售名下（数据范围外）。
 * 主流程：数据范围内的客户（名下 / 本团队）看到的是真上级的姓名 + 客户号，不回任何上级的内部 id；越权反例：范围外的客户打开 404，
 * 回应里没有这位客户和上级的任何信息，记一条"越权访问"；列表里查不到。
 */
class CustomerParentIbScopeTest extends AdminTestSupport {
  private static int seq;
  final List<Long> myNodes = new ArrayList<>();

  @AfterEach
  void dropNodes() {
    for (Long id : myNodes) jdbc.update("DELETE FROM ib_node WHERE id = ?", id);
  }

  long team(Cookie sa, String name) throws Exception {
    return body(postJson("/api/admin/teams", OFFICE_IP, Map.of("name", name, "reason", "建团队", "confirm", true), sa).andExpect(status().isOk()))
        .get("id").asLong();
  }

  void setTeam(Cookie sa, long staffId, long teamId) throws Exception {
    postJson("/api/admin/staff/" + staffId + "/team", OFFICE_IP, Map.of("teamId", teamId, "reason", "调团队", "confirm", true), sa).andExpect(status().isOk());
  }

  record Cust(long id, String no, String name) {}

  Cust customer(String name, Long salesId, Long parentCustomerId) {
    String no = "P" + System.nanoTime() % 1_000_000_000L + (++seq);
    String email = no.toLowerCase() + "@example.test";
    String n = name + seq;
    jdbc.update("INSERT INTO customer (customer_no, email, email_lc, name, password_hash, country_code, status, sales_id, parent_ib_id, ref_source,"
        + " created_at, updated_at) VALUES (?,?,?,?, 'x', 'CN', 'ACTIVE', ?, ?, '自然流量', ?, ?)", no, email, email, n, salesId, parentCustomerId,
        LocalDateTime.now(), LocalDateTime.now());
    return new Cust(jdbc.queryForObject("SELECT id FROM customer WHERE customer_no = ?", Long.class, no), no, n);
  }

  void node(long id, long customerId) {
    jdbc.update("INSERT INTO ib_node (id, customer_id, parent_ib_id, level, promo_code, status, became_ib_at_utc, created_at) VALUES (?, ?, NULL, 1, NULL,"
        + " 'ACTIVE', ?, ?)", id, customerId, LocalDateTime.of(2026, 12, 1, 0, 0), LocalDateTime.of(2026, 12, 1, 0, 0));
    myNodes.add(id);
  }

  int denied(long staffId) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE action = '越权访问' AND actor_type = 'STAFF' AND actor_id = ?", Integer.class, staffId);
  }

  JsonNode listRow(Cookie who, Cust c) throws Exception {
    JsonNode p = body(getAs("/api/admin/customers?size=50&q=" + c.no(), OFFICE_IP, who).andExpect(status().isOk()));
    for (JsonNode r : p.get("items")) if (r.get("id").asLong() == c.id()) return r;
    return null;
  }

  /** 看得到的客户：上级是真上级（姓名 + 客户号），不带上级的任何内部 id，诱饵 IB 的东西一个字都没有 */
  void seesRealParent(JsonNode r, Cust parent, Cust decoy) {
    assertThat(r).as("客户在范围内应能看到").isNotNull();
    assertThat(r.get("parentIbName").asString()).isEqualTo(parent.name());
    assertThat(r.get("parentIbNo").asString()).isEqualTo(parent.no());
    assertThat(r.propertyNames()).doesNotContain("parentIbId");
    String text = r.toString();
    assertThat(text).doesNotContain(decoy.name()).doesNotContain(decoy.no());
  }

  @Test
  @DisplayName("B223、AC-31-02（名下 / 本团队范围外的档案 404 + 越权访问）：上级 IB 按客户 id 找（诱饵 IB 的 ib_node.id = 真上级的客户 id）；名下（OWN）、本团队（TEAM）看到真上级的姓名 + 客户号、不回内部 id；"
      + "越权反例：别的团队的客户打开 404、回应里没有客户和上级的信息、各记一条越权访问，列表里查不到")
  void 上级IB只在范围内且是真上级() throws Exception {
    Cookie sa = login(staff("sa", "上级超管"), OFFICE_IP);
    long t1 = team(sa, "上级一组" + System.nanoTime());
    long t2 = team(sa, "上级二组" + System.nanoTime());
    Staff wang = staff("slm", "上级王五");
    Staff zhang = staff("sl", "上级张三");
    Staff li = staff("sl", "上级李四");
    setTeam(sa, wang.id(), t1);
    setTeam(sa, zhang.id(), t1);
    setTeam(sa, li.id(), t2);

    // 真上级 P（李四名下，范围外），ib_node.id 取一个不等于 P 客户 id 的空号；诱饵 IB 的 ib_node.id = P 的客户 id
    Cust p = customer("真上级", li.id(), null);
    Cust decoy = customer("诱饵IB", li.id(), null);
    long free = Math.max(p.id(), jdbc.queryForObject("SELECT COALESCE(MAX(id), 0) FROM ib_node", Long.class)) + 1;
    node(free, p.id());
    Long taken = jdbc.query("SELECT customer_id FROM ib_node WHERE id = ?", rs -> rs.next() ? rs.getLong(1) : null, p.id());
    if (taken == null) {
      node(p.id(), decoy.id());
    } else {
      // ib_node.id = P 的客户 id 已被别人占了：那位就是诱饵（旧写法会把他显示成上级）
      decoy = jdbc.queryForObject("SELECT id, customer_no, name FROM customer WHERE id = ?", (rs, i) -> new Cust(rs.getLong(1), rs.getString(2),
          rs.getString(3)), taken);
    }
    assertThat(decoy.id()).isNotEqualTo(p.id());

    Cust rina = customer("张三的客户", zhang.id(), p.id());
    Cust liCust = customer("李四的客户", li.id(), p.id());

    // 名下（OWN）：张三看自己的客户
    Cookie zhangC = login(zhang, OFFICE_IP);
    seesRealParent(listRow(zhangC, rina), p, decoy);
    seesRealParent(body(getAs("/api/admin/customers/" + rina.id(), OFFICE_IP, zhangC).andExpect(status().isOk())), p, decoy);

    // 本团队（TEAM）：王五看张三的客户
    Cookie wangC = login(wang, OFFICE_IP);
    seesRealParent(listRow(wangC, rina), p, decoy);
    seesRealParent(body(getAs("/api/admin/customers/" + rina.id(), OFFICE_IP, wangC).andExpect(status().isOk())), p, decoy);

    // 越权反例：别的团队（李四）的客户——列表查不到；打开 404，回应里没有这位客户、上级、诱饵的任何信息；各记一条越权访问
    for (Object[] who : new Object[][] {{wang, wangC}, {zhang, zhangC}}) {
      Staff s = (Staff) who[0];
      Cookie c = (Cookie) who[1];
      assertThat(listRow(c, liCust)).isNull();
      int d0 = denied(s.id());
      String out = getAs("/api/admin/customers/" + liCust.id(), OFFICE_IP, c).andExpect(status().isNotFound())
          .andExpect(jsonPath("$.code").value("CUSTOMER_NOT_FOUND")).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
      for (String leak : List.of(liCust.name(), liCust.no(), p.name(), p.no(), decoy.name(), decoy.no())) assertThat(out).doesNotContain(leak);
      assertThat(denied(s.id())).as(s.name() + "：打开范围外的客户记一条越权访问").isEqualTo(d0 + 1);
    }
  }
}
