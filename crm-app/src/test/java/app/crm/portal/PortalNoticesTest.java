package app.crm.portal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import tools.jackson.databind.JsonNode;
import jakarta.servlet.http.Cookie;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 门户「消息」（crm-proto-gap#1 第 2 项；说明书 32 TZ-1、TZ-8；{@link app.crm.customer.web.PortalNoticeController}）：
 * 主流程：客户有 3 条站内信（2 条未读）→ 列表最新在前、未读数 2 → 按页面上最新那条的时间标已读 → 未读 0，之后新到的仍是未读。
 * 意外：只看得到、只标得了自己的；没登录 401；upTo 格式不对 400、什么都不改；标已读不删行（只增不删）。
 */
class PortalNoticesTest extends PortalTestSupport {
  static app.crm.arch.LeftoverRowsGuard.Marks marks;

  @org.junit.jupiter.api.BeforeAll
  static void markRows() {
    marks = app.crm.arch.TestRows.mark();
  }

  @org.junit.jupiter.api.AfterAll
  static void deleteRows() {
    app.crm.arch.TestRows.deleteSince(marks);
  }

  private Cookie login(String email) throws Exception {
    return postJson("/api/portal/auth/login", Map.of("email", email, "password", PASSWORD)).andExpect(status().isOk()).andReturn().getResponse()
        .getCookie("crm_portal");
  }

  private void notice(long customerId, String title, String at, boolean read) {
    jdbc.update("INSERT INTO customer_notice (customer_id, event, title_zh, title_en, body_zh, body_en, created_at, read_at) VALUES (?,?,?,?,?,?,?,?)",
        customerId, "E-11", title, title + " en", title + " 正文", title + " body", LocalDateTime.parse(at), read ? LocalDateTime.parse(at) : null);
  }

  private long unreadRows(long customerId) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM customer_notice WHERE customer_id = ? AND read_at IS NULL", Long.class, customerId);
  }

  @Test
  @DisplayName("消息主流程：列表最新在前、带未读标记和未读数；按最新那条的时间标已读后未读 0，之后新到的仍是未读；不回 id、事件码")
  void 主流程() throws Exception {
    String email = uniqueEmail("notice");
    long id = seedVerifiedCustomer(email, PASSWORD, "TH", LocalDateTime.parse("2026-01-01T00:00:00"));
    notice(id, "出金完成", "2026-12-01T08:00:00", true);
    notice(id, "认证已通过", "2026-12-02T08:00:00", false);
    notice(id, "入金到账", "2026-12-03T08:10:05.123", false);
    Cookie me = login(email);

    JsonNode list = body(getAs("/api/portal/notices", me).andExpect(status().isOk()));
    List<String> titles = new ArrayList<>();
    for (JsonNode n : list.get("items")) titles.add(n.get("titleZh").asString());
    assertThat(titles).containsExactly("入金到账", "认证已通过", "出金完成");
    assertThat(list.get("unread").asLong()).isEqualTo(2);
    JsonNode first = list.get("items").get(0);
    assertThat(first.get("unread").asBoolean()).isTrue();
    assertThat(list.get("items").get(2).get("unread").asBoolean()).isFalse();
    assertThat(first.get("titleEn").asString()).isEqualTo("入金到账 en");
    assertThat(first.get("bodyZh").asString()).isEqualTo("入金到账 正文");
    assertThat(first.has("id")).isFalse();
    assertThat(first.has("event")).isFalse();
    assertThat(first.has("customerId")).isFalse();
    assertThat(body(getAs("/api/portal/notices/unread", me)).get("unread").asLong()).isEqualTo(2);

    String upTo = first.get("createdAt").asString();
    // 页面读完之后又到了一条：不能被一起标掉
    notice(id, "出金申请已提交", "2026-12-03T09:00:00", false);
    JsonNode r = body(postJson("/api/portal/notices/read", Map.of("upTo", upTo), me).andExpect(status().isOk()));
    assertThat(r.get("marked").asInt()).isEqualTo(2);
    assertThat(r.get("unread").asLong()).isEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM customer_notice WHERE customer_id = ?", Long.class, id)).isEqualTo(4);

    // 不带 upTo：全部标已读
    assertThat(body(postJson("/api/portal/notices/read", Map.of(), me).andExpect(status().isOk())).get("unread").asLong()).isZero();
    assertThat(unreadRows(id)).isZero();
  }

  @Test
  @DisplayName("消息的意外：只看得到、只标得了自己的；没登录 401；upTo 格式不对 400 且什么都不改；没有消息时列表空、未读 0")
  void 意外() throws Exception {
    String a = uniqueEmail("noticeA");
    String b = uniqueEmail("noticeB");
    long idA = seedVerifiedCustomer(a, PASSWORD, "TH", LocalDateTime.parse("2026-01-01T00:00:00"));
    long idB = seedVerifiedCustomer(b, PASSWORD, "TH", LocalDateTime.parse("2026-01-01T00:00:00"));
    notice(idB, "B 的入金到账", "2026-12-03T08:00:00", false);
    Cookie ca = login(a);

    JsonNode list = body(getAs("/api/portal/notices", ca).andExpect(status().isOk()));
    assertThat(list.get("items")).isEmpty();
    assertThat(list.get("unread").asLong()).isZero();
    postJson("/api/portal/notices/read", Map.of(), ca).andExpect(status().isOk());
    assertThat(unreadRows(idB)).as("A 标已读不碰 B 的").isEqualTo(1);

    getAs("/api/portal/notices").andExpect(status().isUnauthorized());
    getAs("/api/portal/notices/unread").andExpect(status().isUnauthorized());
    postJson("/api/portal/notices/read", Map.of()).andExpect(status().isUnauthorized());
    assertThat(unreadRows(idB)).isEqualTo(1);

    Cookie cb = login(b);
    postJson("/api/portal/notices/read", Map.of("upTo", "昨天"), cb).andExpect(status().isBadRequest());
    assertThat(unreadRows(idB)).as("格式不对什么都不改").isEqualTo(1);
    assertThat(unreadRows(idA)).isZero();
  }
}
