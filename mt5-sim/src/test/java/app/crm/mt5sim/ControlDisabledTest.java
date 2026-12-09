package app.crm.mt5sim;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

/** 不带 dev / test profile 启动时：/sim/ 控制接口关闭（404），/api/ 照常。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ControlDisabledTest {
  @LocalServerPort
  int port;

  @Test
  void 默认关闭控制接口() throws Exception {
    SimClient c = new SimClient(port);
    assertThat(c.status("/sim/events")).isEqualTo(404);
    assertThat(SimClient.done(c.api("/api/time/server"))).isTrue();
  }
}
