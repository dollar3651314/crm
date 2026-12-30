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
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Profile;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockHttpServletRequest;

/**
 * 模拟邮箱页（crm-sim-mailbox#1）的生产防护，不起 Spring（集成测试都跑在 test profile，碰不到这一道）：
 * 两个类都带非生产 profile 和 {@link NonProductionOnly}；万一在生产里被造出来，接口 404（不读假邮箱、不写审计），"我是谁"的 simMailbox 为假。
 */
class SimMailboxProdTest {
  final SimMailboxClient client = mock(SimMailboxClient.class);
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
  @DisplayName("两个类：非生产 profile（和 ProductionGuard.NON_PROD 一字不差）+ @NonProductionOnly")
  void 注解齐() {
    for (Class<?> c : new Class<?>[] {SimMailboxController.class, SimMailboxClient.class}) {
      assertThat(c.getAnnotation(Profile.class).value()).as(c.getSimpleName()).containsExactly(ProductionGuard.NON_PROD);
      assertThat(c.isAnnotationPresent(NonProductionOnly.class)).as(c.getSimpleName()).isTrue();
    }
  }

  @Test
  @DisplayName("生产（prod / 没带 profile）：超管调也 404 HTTP_404，不读假邮箱、不写审计；enabled() 为假")
  void 生产404() {
    for (MockEnvironment e : new MockEnvironment[] {env("prod"), env()}) {
      SimMailboxController c = new SimMailboxController(client, audit, e);
      assertThat(c.enabled()).isFalse();
      assertThatThrownBy(() -> c.list("a@example.test", saRequest())).isInstanceOfSatisfying(BizException.class, ex -> {
        assertThat(ex.status()).isEqualTo(404);
        assertThat(ex.code()).isEqualTo("HTTP_404");
      });
    }
    verifyNoInteractions(client, audit);
  }

  @Test
  @DisplayName("我是谁：生产里没有这个 Bean / Bean 说不可用 → simMailbox 假；非生产 + 超管 → 真，非生产 + 非超管 → 假")
  @SuppressWarnings("unchecked")
  void 我是谁() {
    ObjectProvider<SimMailboxController> none = mock(ObjectProvider.class);
    ObjectProvider<SimMailboxController> prod = mock(ObjectProvider.class);
    ObjectProvider<SimMailboxController> staging = mock(ObjectProvider.class);
    when(prod.getIfAvailable()).thenReturn(new SimMailboxController(client, audit, env("prod")));
    when(staging.getIfAvailable()).thenReturn(new SimMailboxController(client, audit, env("staging")));
    MockHttpServletRequest nonSa = new MockHttpServletRequest();
    nonSa.setAttribute(AdminContext.ATTR, new AdminContext(2, "客服", "cs@example.test", "cs", Set.of("XT-01"), "203.0.113.8", "h", false));
    // crm-sim-console#1：构造多了测试环境页的 Bean（这里没有，只看 simMailbox）
    ObjectProvider<SimConsoleController> noConsole = mock(ObjectProvider.class);
    assertThat(new AdminMeController(none, noConsole).me(saRequest())).containsEntry("simMailbox", false);
    assertThat(new AdminMeController(prod, noConsole).me(saRequest())).containsEntry("simMailbox", false);
    assertThat(new AdminMeController(staging, noConsole).me(saRequest())).containsEntry("simMailbox", true);
    Map<String, Object> m = new AdminMeController(staging, noConsole).me(nonSa);
    assertThat(m).containsEntry("simMailbox", false);
  }
}
