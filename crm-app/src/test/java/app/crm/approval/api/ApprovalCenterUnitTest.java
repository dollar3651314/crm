package app.crm.approval.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import app.crm.approval.internal.ApprovalRepo;
import app.crm.approval.internal.ApprovalRepo.TypeRow;
import app.crm.approval.internal.TestApprovalHandler;
import app.crm.common.audit.Audit;
import app.crm.common.docno.DocNoAllocator;
import app.crm.common.error.BizException;
import app.crm.common.guard.NonProductionOnly;
import app.crm.common.guard.ProductionGuard;
import app.crm.common.time.ClockSamples;
import app.crm.common.time.EffectiveTime;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Profile;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** 审批中心的单元测试（不起 Spring、不连库）：锁顺序（业务单 → 审批单）、生产里测试类型的几道拦截。 */
class ApprovalCenterUnitTest {
  static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 9, 8, 0);

  final ApprovalRepo repo = mock(ApprovalRepo.class);
  final Audit audit = mock(Audit.class);
  final DocNoAllocator docNo = mock(DocNoAllocator.class);
  final ApplicationEventPublisher events = mock(ApplicationEventPublisher.class);
  final ApprovalTypeHandler handler = mock(ApprovalTypeHandler.class);

  @BeforeEach
  void tx() {
    TransactionSynchronizationManager.setActualTransactionActive(true);
  }

  @AfterEach
  void noTx() {
    TransactionSynchronizationManager.setActualTransactionActive(false);
  }

  ApprovalCenter center(String... profiles) {
    return center(Clock.fixed(Instant.parse("2026-12-09T08:00:00Z"), ZoneOffset.UTC), profiles);
  }

  /** 时钟可选（夏令时结束那一小时的用例）；时钟取样一条都没有（偏差按 0） */
  ApprovalCenter center(Clock clock, String... profiles) {
    MockEnvironment env = new MockEnvironment();
    env.setActiveProfiles(profiles);
    ClockSamples samples = mock(ClockSamples.class);
    when(samples.latest()).thenReturn(Optional.empty());
    return new ApprovalCenter(repo, audit, clock, docNo, events, List.of(handler), env, mock(PlatformTransactionManager.class), 30,
        new EffectiveTime(clock, samples));
  }

  /** 审核人 7 正领着的单（领取时刻 = 时钟前 1 分钟） */
  static Approval claimedBy7(long id, String type, Instant now) {
    LocalDateTime t = LocalDateTime.ofInstant(now, ZoneOffset.UTC);
    return new Approval(id, "APR-1", type, "REF-1", "单子", null, Approval.BY_STAFF, 99L, "发起人", Approval.CLAIMED, 7L, "审核人", t.minusMinutes(1),
        t.plusDays(1), t.minusHours(1), null, null, null);
  }

  @Test
  @DisplayName("R-16-10 / 34 的 T-11（第 5 批派工前，Q2 A）：会产生生效时刻的类型，MT5 时钟在夏令时结束那天墙上 08:00～08:59（两遍）时通过 → 409 DST_END_HOUR"
      + "\"夏令时切换中，请 09:00 后再批\"，不改状态、不写步骤、不交回原流程、不记审计；详情 dstLocked = true。墙上 07:59:59、09:00:00 能通过")
  void 夏令时结束那一小时不能通过() {
    when(handler.type()).thenReturn("X");
    when(handler.producesEffectiveTime()).thenReturn(true);
    when(repo.type("X")).thenReturn(new TypeRow("X", "某类", "Some", "SP-02", 1440, false, true));
    Reviewer r = new Reviewer(7, "审核人", "r@example.test", false, Set.of("SP-01", "SP-02"), null, "203.0.113.8");
    // 2026-11-01 是夏令时结束那天：UTC 05:00:00 = 墙上 08:00:00（第一遍 GMT+3），UTC 06:20 = 墙上 08:20（第二遍 GMT+2），UTC 06:59:59 = 墙上 08:59:59
    for (String at : List.of("2026-11-01T05:00:00Z", "2026-11-01T05:20:00Z", "2026-11-01T06:20:00Z", "2026-11-01T06:59:59Z")) {
      Instant now = Instant.parse(at);
      Approval a = claimedBy7(1, "X", now);
      when(repo.peek(1)).thenReturn(a);
      when(repo.lockForUpdate(1)).thenReturn(a);
      ApprovalCenter c = center(Clock.fixed(now, ZoneOffset.UTC), "test");
      BizException e = biz(() -> c.approve(r, 1));
      assertThat(e.status()).as(at).isEqualTo(409);
      assertThat(e.code()).as(at).isEqualTo("DST_END_HOUR");
      assertThat(e.getMessage()).as(at).contains("夏令时切换中，请 09:00 后再批");
      assertThat(c.detail(r, 1).get("dstLocked")).as(at + " 详情：通过按钮灰").isEqualTo(true);
    }
    verify(repo, never()).finish(anyLong(), anyString(), anyLong(), any(), any());
    verify(repo, never()).insertStep(anyLong(), anyLong(), anyString(), anyString(), any(), any());
    verify(handler, never()).onApproved(any(), any(), any());
    verifyNoInteractions(audit);
    // 对照：这一小时前后一秒能通过
    when(repo.finish(anyLong(), anyString(), anyLong(), any(), any())).thenReturn(true);
    for (String at : List.of("2026-11-01T04:59:59Z", "2026-11-01T07:00:00Z")) {
      Instant now = Instant.parse(at);
      Approval a = claimedBy7(1, "X", now);
      when(repo.peek(1)).thenReturn(a);
      when(repo.lockForUpdate(1)).thenReturn(a);
      ApprovalCenter c = center(Clock.fixed(now, ZoneOffset.UTC), "test");
      assertThat(c.detail(r, 1).get("dstLocked")).as(at).isEqualTo(false);
      c.approve(r, 1);
    }
    verify(handler, org.mockito.Mockito.times(2)).onApproved(any(), any(), any());
  }

  @Test
  @DisplayName("R-16-10 其他类型照常（第 5 批派工前，Q2 A）：不产生生效时刻的类型在夏令时结束那一小时照常通过，详情 dstLocked = false")
  void 不产生生效时刻的类型照常通过() {
    when(handler.type()).thenReturn("X");
    when(handler.producesEffectiveTime()).thenReturn(false);
    when(repo.type("X")).thenReturn(new TypeRow("X", "某类", "Some", "SP-02", 1440, false, true));
    when(repo.finish(anyLong(), anyString(), anyLong(), any(), any())).thenReturn(true);
    Reviewer r = new Reviewer(7, "审核人", "r@example.test", false, Set.of("SP-01", "SP-02"), null, "203.0.113.8");
    Instant now = Instant.parse("2026-11-01T05:30:00Z");
    Approval a = claimedBy7(1, "X", now);
    when(repo.peek(1)).thenReturn(a);
    when(repo.lockForUpdate(1)).thenReturn(a);
    ApprovalCenter c = center(Clock.fixed(now, ZoneOffset.UTC), "test");
    assertThat(c.detail(r, 1).get("dstLocked")).isEqualTo(false);
    c.approve(r, 1);
    verify(handler).onApproved(any(), any(), any());
  }

  static Approval pending(long id, String type) {
    return new Approval(id, "APR-1", type, "REF-1", "单子", null, Approval.BY_STAFF, 99L, "发起人", Approval.PENDING, null, null, null, NOW.plusDays(1), NOW, null,
        null, null);
  }

  @Test
  @DisplayName("锁顺序（05-5，Amos 12-10 定）：领取时先锁业务单（类型处理器的 lockSubject），再锁审批单（FOR UPDATE OF a）")
  void 先锁业务单再锁审批单() {
    when(handler.type()).thenReturn("X");
    when(repo.type("X")).thenReturn(new TypeRow("X", "某类", "Some", "SP-02", 1440, false, true));
    Approval a = pending(1, "X");
    when(repo.peek(1)).thenReturn(a);
    when(repo.lockForUpdate(1)).thenReturn(a);
    when(repo.claim(anyLong(), anyLong(), anyString(), any())).thenReturn(true);
    Reviewer r = new Reviewer(7, "审核人", "r@example.test", false, Set.of("SP-01", "SP-02"), null, "203.0.113.8");
    assertThat(center("test").claim(r, 1)).isTrue();
    InOrder o = inOrder(handler, repo);
    o.verify(handler).lockSubject(a);
    o.verify(repo).lockForUpdate(1);
    o.verify(repo).claim(1, 7, "审核人", NOW);
  }

  @Test
  @DisplayName("生产里新建测试审批单 → 403 TEST_TYPE_IN_PRODUCTION：不取单号、不插行、不记审计（即使有人把测试处理器注册进了生产）")
  void 生产里不能建测试单() {
    when(handler.type()).thenReturn(TestApprovalHandler.TYPE);
    when(repo.type(TestApprovalHandler.TYPE)).thenReturn(new TypeRow("TEST", "测试审批", "Test approval", "SP-01", 1440, true, true));
    ApprovalCenter prod = center("prod");
    assertThatThrownBy(() -> prod.create(TestApprovalHandler.TYPE, null, "测试", "{}", Approval.BY_STAFF, 1L, "x", null, null))
        .isInstanceOfSatisfying(BizException.class, e -> {
          assertThat(e.status()).isEqualTo(403);
          assertThat(e.code()).isEqualTo("TEST_TYPE_IN_PRODUCTION");
        });
    verifyNoInteractions(docNo, audit);
    verify(repo, never()).insert(anyString(), anyString(), anyString(), anyString(), any(), anyString(), any(), anyString(), any(), any());
    // 非生产可以建（对照）
    when(docNo.next(any(), any())).thenReturn("APR-1");
    when(repo.insert(anyString(), anyString(), anyString(), anyString(), any(), anyString(), any(), anyString(), any(), any())).thenReturn(5L);
    assertThat(center("test").create(TestApprovalHandler.TYPE, null, "测试", "{}", Approval.BY_STAFF, 1L, "x", Audit.Actor.system(), null))
        .isEqualTo(5L);
  }

  @Test
  @DisplayName("测试类型处理器只在非生产 profile 注册（@Profile 非生产），并带 @NonProductionOnly（生产里被注册进来时 ProductionGuard 拒绝启动）")
  void 测试处理器只在非生产() {
    assertThat(TestApprovalHandler.class.getAnnotation(Profile.class).value()).containsExactly(ProductionGuard.NON_PROD);
    assertThat(TestApprovalHandler.class.isAnnotationPresent(NonProductionOnly.class)).isTrue();
  }

  @Test
  @DisplayName("只有测试类型能指定截止（产品审查 PR #17 🟡3）：别的类型带 deadlineMinutes → 400 DEADLINE_NOT_ALLOWED，不取单号、不插行、不记审计；不带就按类型配置")
  void 别的类型不能指定截止() {
    when(handler.type()).thenReturn("X");
    when(repo.type("X")).thenReturn(new TypeRow("X", "某类", "Some", "SP-02", 1440, false, true));
    ApprovalCenter c = center("test");
    for (int m : new int[] {1440, 180, -60}) {
      assertThatThrownBy(() -> c.create("X", "REF", "单子", "{}", Approval.BY_STAFF, 1L, "x", Audit.Actor.system(), null, m))
          .isInstanceOfSatisfying(BizException.class, e -> {
            assertThat(e.status()).isEqualTo(400);
            assertThat(e.code()).isEqualTo("DEADLINE_NOT_ALLOWED");
          });
    }
    verifyNoInteractions(docNo, audit);
    verify(repo, never()).insert(anyString(), anyString(), anyString(), anyString(), any(), anyString(), any(), anyString(), any(), any());
    when(docNo.next(any(), any())).thenReturn("APR-1");
    when(repo.insert(anyString(), anyString(), anyString(), anyString(), any(), anyString(), any(), anyString(), any(), any())).thenReturn(5L);
    assertThat(c.create("X", "REF", "单子", "{}", Approval.BY_STAFF, 1L, "x", Audit.Actor.system(), null, null)).isEqualTo(5L);
    verify(repo).insert(anyString(), anyString(), anyString(), anyString(), any(), anyString(), any(), anyString(), org.mockito.ArgumentMatchers.eq(NOW.plusMinutes(1440)),
        any());
  }

  @Test
  @DisplayName("生产里测试类型当不存在（kind() 那一道，PR #17 测试审查 🟡2 X13）：即使注册了 TEST 处理器、看的人有 SP-01，列表的类型里没有 TEST、canCreateTest 为 false，"
      + "领取、详情都 404，不锁业务单、不锁审批单；非生产对照：类型里有 TEST")
  void 生产里测试类型当不存在() {
    when(handler.type()).thenReturn(TestApprovalHandler.TYPE);
    TypeRow test = new TypeRow("TEST", "测试审批", "Test approval", "SP-01", 1440, true, true);
    when(repo.type(TestApprovalHandler.TYPE)).thenReturn(test);
    when(repo.types()).thenReturn(List.of(test));
    Approval a = pending(1, TestApprovalHandler.TYPE);
    when(repo.peek(1)).thenReturn(a);
    Reviewer r = new Reviewer(7, "审核人", "r@example.test", false, Set.of("SP-01"), null, "203.0.113.8");
    ApprovalCenter prod = center("prod");
    var l = prod.list(r, false);
    assertThat((List<?>) l.get("types")).isEmpty();
    assertThat(l.get("canCreateTest")).isEqualTo(false);
    for (org.assertj.core.api.ThrowableAssert.ThrowingCallable call : List.<org.assertj.core.api.ThrowableAssert.ThrowingCallable>of(() -> prod.claim(r, 1),
        () -> prod.detail(r, 1))) {
      assertThatThrownBy(call).isInstanceOfSatisfying(BizException.class, e -> {
        assertThat(e.status()).isEqualTo(404);
        assertThat(e.code()).isEqualTo("NOT_FOUND");
      });
    }
    verify(handler, never()).lockSubject(any());
    verify(repo, never()).lockForUpdate(anyLong());
    verify(repo, never()).claim(anyLong(), anyLong(), anyString(), any());
    // 非生产对照
    var nl = center("test").list(r, false);
    assertThat((List<?>) nl.get("types")).hasSize(1);
    assertThat(nl.get("canCreateTest")).isEqualTo(true);
  }

  static BizException biz(org.assertj.core.api.ThrowableAssert.ThrowingCallable c) {
    Throwable t = org.assertj.core.api.Assertions.catchThrowable(c);
    assertThat(t).isInstanceOf(BizException.class);
    return (BizException) t;
  }

  @Test
  @DisplayName("看不到的单（不能审这种类型、又不是发起人）：领取、批量领取、通过、驳回、放弃、撤回一律 404 NOT_FOUND，和没有这张单一样；不锁业务单、不锁审批单、不记审计（PR #17 运维安全审查 🟡1）")
  void 看不到的单一律404且不锁业务单() {
    when(handler.type()).thenReturn("X");
    when(repo.type("X")).thenReturn(new TypeRow("X", "某类", "Some", "SP-02", 1440, false, true));
    Approval a = pending(1, "X");
    when(repo.peek(1)).thenReturn(a);
    when(repo.lockForUpdate(1)).thenReturn(a);
    ApprovalCenter c = center("test");
    Reviewer r = new Reviewer(7, "审核人", "r@example.test", false, Set.of("SP-01"), null, "203.0.113.8");
    for (org.assertj.core.api.ThrowableAssert.ThrowingCallable call : List.<org.assertj.core.api.ThrowableAssert.ThrowingCallable>of(() -> c.claim(r, 1),
        () -> c.approve(r, 1), () -> c.reject(r, 1, "资料不全"), () -> c.release(r, 1), () -> c.withdraw(r, 1), () -> c.detail(r, 1))) {
      BizException e = biz(call);
      assertThat(e.status()).isEqualTo(404);
      assertThat(e.code()).isEqualTo("NOT_FOUND");
    }
    // 批量领取每张单单独一个事务（PR #24 联合审查 🟡1）：每张走 claimOne，结果按 batchResult 拼；断言和以前一样（这一张跳过、原因 NOT_FOUND）
    assertThat(ApprovalCenter.batchResult(List.of(1L), List.of(c.claimOne(r, 1L))).get("items")).asList().singleElement()
        .isEqualTo(java.util.Map.of("id", 1L, "code", "NOT_FOUND"));
    verify(handler, never()).lockSubject(any());
    verify(repo, never()).lockForUpdate(anyLong());
    verifyNoInteractions(audit);
    // 对照：能审这种类型的人照常领取（先锁业务单）；发起人自己看得到，撤回不是 404（待领取时能撤回）
    when(repo.claim(anyLong(), anyLong(), anyString(), any())).thenReturn(true);
    assertThat(c.claim(new Reviewer(8, "审核人2", "r2@example.test", false, Set.of("SP-01", "SP-02"), null, "203.0.113.8"), 1)).isTrue();
    verify(handler).lockSubject(a);
    when(repo.withdraw(anyLong(), anyString(), any())).thenReturn(true);
    when(handler.withdrawableIn(Approval.PENDING)).thenReturn(true);
    c.withdraw(new Reviewer(99, "发起人", "i@example.test", false, Set.of("SP-01"), null, "203.0.113.8"), 1);
    verify(repo).withdraw(1, Approval.PENDING, NOW);
  }

  @Test
  @DisplayName("审批人是这张单的客户本人默认就拦（R-16-06，PR #17 运维安全审查 🟡2）：发起人是客户、客户号 = 审批人关联的客户号 → 403 SELF_CUSTOMER，处理器没报也拦；处理器报的涉及客户也拦；involvedCustomers 没有默认实现")
  void 审批人是客户本人默认拦() throws Exception {
    when(handler.type()).thenReturn("X");
    when(repo.type("X")).thenReturn(new TypeRow("X", "某类", "Some", "SP-02", 1440, false, true));
    Approval a = new Approval(1, "APR-1", "X", "REF-1", "单子", null, Approval.BY_CUSTOMER, 555L, "客户", Approval.PENDING, null, null, null, NOW.plusDays(1), NOW,
        null, null, null);
    when(repo.peek(1)).thenReturn(a);
    when(repo.lockForUpdate(1)).thenReturn(a);
    when(repo.claim(anyLong(), anyLong(), anyString(), any())).thenReturn(true);
    when(handler.involvedCustomers(a)).thenReturn(List.of());
    ApprovalCenter c = center("test");
    Set<String> perms = Set.of("SP-01", "SP-02");
    BizException e = biz(() -> c.claim(new Reviewer(7, "审核人", "r@example.test", false, perms, 555L, "203.0.113.8"), 1));
    assertThat(e.status()).isEqualTo(403);
    assertThat(e.code()).isEqualTo("SELF_CUSTOMER");
    verify(repo, never()).claim(anyLong(), anyLong(), anyString(), any());
    // 处理器报的涉及客户（不是发起人）也拦
    when(handler.involvedCustomers(a)).thenReturn(List.of(777L));
    assertThat(biz(() -> c.claim(new Reviewer(7, "审核人", "r@example.test", false, perms, 777L, "203.0.113.8"), 1)).code()).isEqualTo("SELF_CUSTOMER");
    // 对照：关联的是别的客户、没关联客户的，照常领
    assertThat(c.claim(new Reviewer(7, "审核人", "r@example.test", false, perms, 556L, "203.0.113.8"), 1)).isTrue();
    assertThat(ApprovalTypeHandler.class.getMethod("involvedCustomers", Approval.class).isDefault()).as("没有默认实现，新类型必须自己写").isFalse();
  }

  @Test
  @DisplayName("#169 复审（顺带补）：管理员单人完成只放开\"自己发起\"，不放开\"审自己作为客户的单\"——超管关联的客户号就是这张单的客户 / 涉及客户 → 照样 403 SELF_CUSTOMER、不领取")
  void 超管也不能审自己作为客户的单() throws Exception {
    when(handler.type()).thenReturn("X");
    when(repo.type("X")).thenReturn(new TypeRow("X", "某类", "Some", "SP-02", 1440, false, true));
    Approval a = new Approval(1, "APR-1", "X", "REF-1", "单子", null, Approval.BY_CUSTOMER, 555L, "客户", Approval.PENDING, null, null, null, NOW.plusDays(1), NOW,
        null, null, null);
    when(repo.peek(1)).thenReturn(a);
    when(repo.lockForUpdate(1)).thenReturn(a);
    when(repo.claim(anyLong(), anyLong(), anyString(), any())).thenReturn(true);
    when(handler.involvedCustomers(a)).thenReturn(List.of(777L));
    ApprovalCenter c = center("test");
    Set<String> perms = Set.of("SP-01", "SP-02");
    for (long cust : new long[] {555L, 777L}) {
      BizException e = biz(() -> c.claim(new Reviewer(7, "超管", "sa@example.test", true, perms, cust, "203.0.113.8"), 1));
      assertThat(e.status()).isEqualTo(403);
      assertThat(e.code()).isEqualTo("SELF_CUSTOMER");
    }
    verify(repo, never()).claim(anyLong(), anyLong(), anyString(), any());
    // 对照：同一个超管关联的是别的客户 → 照常领
    assertThat(c.claim(new Reviewer(7, "超管", "sa@example.test", true, perms, 556L, "203.0.113.8"), 1)).isTrue();
  }

  @Test
  @DisplayName("定时释放每张单单独 try（PR #17 运维安全审查 🟢2）：一张出错不拖住这一轮别的单；日志写异常类名和消息（去换行、截到 300 字）")
  void 定时释放一张出错不拖住别的() {
    Approval b = new Approval(2, "APR-2", "X", "REF-2", "单子", null, Approval.BY_STAFF, 99L, "发起人", Approval.CLAIMED, 7L, "审核人", NOW.minusHours(1),
        NOW.plusDays(1), NOW, null, null, null);
    when(repo.expiredClaims(any(), org.mockito.ArgumentMatchers.anyInt())).thenReturn(List.of(1L, 2L));
    when(repo.peek(1)).thenThrow(new org.springframework.dao.DeadlockLoserDataAccessException("死锁\n第二行", null));
    when(repo.peek(2)).thenReturn(b);
    when(repo.releaseIfExpired(org.mockito.ArgumentMatchers.eq(2L), any())).thenReturn(true);
    assertThat(center("test").releaseExpired()).isEqualTo(1);
    verify(repo).releaseIfExpired(org.mockito.ArgumentMatchers.eq(2L), any());
    verify(audit).write(any());
    assertThat(ApprovalCenter.errorText(new IllegalStateException("a\nb" + "x".repeat(400)))).startsWith("java.lang.IllegalStateException: a b").endsWith("…")
        .doesNotContain("\n");
  }

  @Test
  @DisplayName("审批的三个配置项都能用环境变量改，默认 30 分钟 / 60000 毫秒 / 60000 毫秒（PR #17 运维安全审查 🟡6）")
  void 配置项有环境变量写法() throws Exception {
    var src = new org.springframework.boot.env.YamlPropertySourceLoader().load("app", new org.springframework.core.io.ClassPathResource("application.yml")).get(0);
    assertThat(String.valueOf(src.getProperty("crm.approval.claim-minutes"))).isEqualTo("${CRM_APPROVAL_CLAIM_MINUTES:30}");
    assertThat(String.valueOf(src.getProperty("crm.approval.release-poll-ms"))).isEqualTo("${CRM_APPROVAL_RELEASE_POLL_MS:60000}");
    assertThat(String.valueOf(src.getProperty("crm.approval.release-initial-delay-ms"))).isEqualTo("${CRM_APPROVAL_RELEASE_INITIAL_DELAY_MS:60000}");
  }
}
