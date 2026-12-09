package app.crm.common;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import app.crm.CrmApplication;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;

/** 真的用生产配置启动 crm-app（命令行参数和环境变量一样会覆盖配置文件）：开了假支付就在连数据库之前退出（技术方案 1.3，"CI 加一条检查这件事"）。 */
class ProductionStartupTest {

  @Test
  void 生产配置开假支付_启动失败() {
    assertThatThrownBy(() -> new SpringApplicationBuilder(CrmApplication.class).profiles("prod")
        .run("--crm.payment.mode=fake", "--server.port=0"))
        .hasStackTraceContaining("拒绝以生产配置启动").hasStackTraceContaining("假支付");
  }

  @Test
  void 生产配置指向模拟器_启动失败() {
    assertThatThrownBy(() -> new SpringApplicationBuilder(CrmApplication.class).profiles("prod")
        .run("--crm.gateway.url=http://mt5-sim:8095", "--server.port=0"))
        .hasStackTraceContaining("MT5 模拟器");
  }
}
