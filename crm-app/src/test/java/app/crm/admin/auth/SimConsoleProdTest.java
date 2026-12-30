package app.crm.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import app.crm.admin.api.AdminContext;
import app.crm.common.audit.Audit;
import app.crm.common.error.BizException;
import app.crm.common.guard.NonProductionOnly;
import app.crm.common.guard.ProductionGuard;
import app.crm.mtsync.api.SimTradeTargets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Profile;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockHttpServletRequest;

/**
 * 测试环境页（crm-sim-console#1）的生产防护，不起 Spring（集成测试都跑在 test profile，碰不到这一道）：
 * 三个类都带非生产 profile 和 {@link NonProductionOnly}；万一在生产里被造出来，六个接口都 404（不碰模拟器、不查库、不写审计），"我是谁"的 simConsole 为假。
 * 生产编排里没有 mt5-sim、没有 /sim/ 见 deploy/crm.test.mjs（crm-demo-env#1、B8-1）；注册进生产拒绝启动见 ProductionGuardTest。
 */
class SimConsoleProdTest {
  final SimConsoleClient client = mock(SimConsoleClient.class);
  final SimTradeTargets targets = mock(SimTradeTargets.class);
  final Audit audit = mock(Audit.class);

  static MockEnvironment env(String... profiles) {
    MockEnvironment e = new MockEnvironment();
    e.setActiveProfiles(profiles);
    return e;
  }

  static MockHttpServletRequest saRequest() {
    MockHttpServletRequest req = new MockHttpServletRequest();
    req.setAttribute(AdminContext.ATTR, new AdminContext(1, "超管", "sa@example.test", "sa", Set.of(), "203.0.113.8", "h", false));
    return req;
  }

  @Test
  @DisplayName("三个类：非生产 profile（和 ProductionGuard.NON_PROD 一字不差）+ @NonProductionOnly")
  void 注解齐() throws Exception {
    for (Class<?> c : new Class<?>[] {SimConsoleController.class, SimConsoleClient.class, Class.forName("app.crm.mtsync.internal.SimTradeTargetsRepo")}) {
      assertThat(c.getAnnotation(Profile.class).value()).as(c.getSimpleName()).containsExactly(ProductionGuard.NON_PROD);
      assertThat(c.isAnnotationPresent(NonProductionOnly.class)).as(c.getSimpleName()).isTrue();
    }
  }

  @Test
  @DisplayName("生产（prod / 没带 profile）：超管调六个接口都 404 HTTP_404，参数再对也不碰模拟器、不查库、不写审计；enabled() 为假")
  void 生产404() {
    Map<String, Object> deposit = Map.of("customerNo", "C8M3QZ7KD2X6", "amount", "100");
    Map<String, Object> trade = Map.of("target", "100001");
    for (MockEnvironment e : new MockEnvironment[] {env("prod"), env()}) {
      SimConsoleController c = new SimConsoleController(client, targets, audit, e);
      assertThat(c.enabled()).isFalse();
      List<Consumer<MockHttpServletRequest>> calls = List.of(r -> c.status(r), r -> c.deposit(deposit, r), r -> c.replay(Map.of("eventId", "evt_abc"), r),
          r -> c.pause(Map.of("paused", true), r), r -> c.trade(trade, r), r -> c.dealLots(Map.of("deal", "5", "lots", "0.2"), r),
          r -> c.deal("5", r));
      for (Consumer<MockHttpServletRequest> call : calls) {
        assertThatThrownBy(() -> call.accept(saRequest())).isInstanceOfSatisfying(BizException.class, ex -> {
          assertThat(ex.status()).isEqualTo(404);
          assertThat(ex.code()).isEqualTo("HTTP_404");
        });
      }
    }
    verifyNoInteractions(client, targets, audit);
  }

  @Test
  @DisplayName("我是谁：生产里没有这个 Bean / Bean 说不可用 → simConsole 假；非生产 + 超管 → 真，非生产 + 非超管 → 假")
  @SuppressWarnings("unchecked")
  void 我是谁() {
    ObjectProvider<SimMailboxController> noMail = mock(ObjectProvider.class);
    ObjectProvider<SimConsoleController> none = mock(ObjectProvider.class);
    ObjectProvider<SimConsoleController> prod = mock(ObjectProvider.class);
    ObjectProvider<SimConsoleController> staging = mock(ObjectProvider.class);
    when(prod.getIfAvailable()).thenReturn(new SimConsoleController(client, targets, audit, env("prod")));
    when(staging.getIfAvailable()).thenReturn(new SimConsoleController(client, targets, audit, env("staging")));
    MockHttpServletRequest nonSa = new MockHttpServletRequest();
    nonSa.setAttribute(AdminContext.ATTR, new AdminContext(2, "客服", "cs@example.test", "cs", Set.of("XT-01"), "203.0.113.8", "h", false));
    assertThat(new AdminMeController(noMail, none).me(saRequest())).containsEntry("simConsole", false);
    assertThat(new AdminMeController(noMail, prod).me(saRequest())).containsEntry("simConsole", false);
    assertThat(new AdminMeController(noMail, staging).me(saRequest())).containsEntry("simConsole", true).containsEntry("simMailbox", false);
    assertThat(new AdminMeController(noMail, staging).me(nonSa)).containsEntry("simConsole", false);
    verifyNoInteractions(client, targets, audit);
  }
}
