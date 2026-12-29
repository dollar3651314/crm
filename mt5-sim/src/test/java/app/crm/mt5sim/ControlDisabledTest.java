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
    assertThat(c.status("/sim/heartbeat/staging")).as("假心跳服务也只在控制接口开着时有（B6-7）").isEqualTo(404);
    assertThat(c.status("/sim/topup")).as("TopUP 模拟器的控制接口也只在控制接口开着时有（crm-demo-env#1）").isEqualTo(404);
    assertThat(c.status("/sim/demo/seed")).as("灌演示数据也只在控制接口开着时有（crm-demo-env#1）").isEqualTo(404);
    assertThat(c.status("/sim/demo/trade")).as("造成交也只在控制接口开着时有（crm-demo-env#4；开着时 GET 是 405）").isEqualTo(404);
    assertThat(c.status("/sim/demo/missing")).as("查缺哪些账号、补账号也只在控制接口开着时有（crm-demo-env#5）").isEqualTo(404);
    assertThat(c.status("/sim/demo/restore-accounts")).isEqualTo(404);
    assertThat(SimClient.done(c.api("/api/time/server"))).isTrue();
  }
}
