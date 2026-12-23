package app.crm.common;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import app.crm.CrmApplication;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;

/** 真的启动 crm-app（命令行参数和环境变量一样会覆盖配置文件）：生产下开了假支付、指向模拟器，就在连数据库之前退出（技术方案 1.3，"CI 加一条检查这件事"）。 */
class ProductionStartupTest {

  @Test
  void 生产配置开假支付_启动失败() {
    assertThatThrownBy(() -> new SpringApplicationBuilder(CrmApplication.class).profiles("prod")
        .run("--crm.payment.mode=fake", "--server.port=0"))
        .hasStackTraceContaining("拒绝以生产配置启动").hasStackTraceContaining("支付模式必须是 topup");
  }

  @Test
  void 生产配置指向模拟器_启动失败() {
    assertThatThrownBy(() -> new SpringApplicationBuilder(CrmApplication.class).profiles("prod")
        .run("--crm.gateway.url=http://mt5-sim:8095", "--server.port=0"))
        .hasStackTraceContaining("MT5 模拟器");
  }

  @Test
  void 忘了设profile又开假邮件_启动失败() {
    assertThatThrownBy(() -> new SpringApplicationBuilder(CrmApplication.class)
        .run("--crm.mail.mode=fake", "--server.port=0"))
        .hasStackTraceContaining("拒绝以生产配置启动").hasStackTraceContaining("邮件模式必须是 smtp");
  }

  /** 第 7 批 B7-6：生产配置（只带 prod，或没带非生产 profile）开演练模式 → 在连数据库之前退出 */
  @Test
  void 生产配置开演练模式_启动失败() {
    assertThatThrownBy(() -> new SpringApplicationBuilder(CrmApplication.class).profiles("prod", "verify").run("--server.port=0"))
        .hasStackTraceContaining("拒绝以生产配置启动").hasStackTraceContaining("演练模式（verify profile");
    assertThatThrownBy(() -> new SpringApplicationBuilder(CrmApplication.class).profiles("verify").run("--server.port=0"))
        .hasStackTraceContaining("拒绝以生产配置启动").hasStackTraceContaining("演练模式（verify profile");
  }
}
