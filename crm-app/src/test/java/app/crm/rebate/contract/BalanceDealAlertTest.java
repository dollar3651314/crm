package app.crm.rebate.contract;

import static org.assertj.core.api.Assertions.assertThat;

import app.crm.rebate.api.CommissionCalcOps.Outcome;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;

/**
 * B6-7（技术方案 4.10，运维安全 🟡3）：拉成交每轮见到备注不是 CRM# 的余额类成交（余额 2、信用 3）→ 马上一条高级提醒"MT5 后台改余额"，
 * 发安全类收件人（4.9：只从 SECURITY_ALERT_EMAILS 读，测试配置里是 alert1、alert2）；CRM# 开头的（crm 自己发的）不提醒；同一笔只一条。
 */
@SpringBootTest(properties = {"crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-b67-balance"})
@ActiveProfiles("test")
@Import(CommissionCalcContractSupport.Config.class)
class BalanceDealAlertTest extends CommissionCalcContractSupport {
  List<Map<String, Object>> alerts(long deal) {
    return jdbc.queryForList("SELECT level, category, status, title_zh, body_zh FROM mt_alert WHERE open_key = ?", "MTBAL:" + deal);
  }

  List<String> mailsTo(String addr, long login) {
    return jdbc.queryForList("SELECT subject FROM mail_outbox WHERE kind = 'MONITOR_ALERT' AND to_addr = ? AND subject LIKE ? ORDER BY id", String.class, addr,
        "%" + login + "%");
  }

  @AfterEach
  void clean() {
    jdbc.update("DELETE FROM mt_alert WHERE category = 'MT5_BALANCE' AND title_zh LIKE ?", "%" + w.budi + "%");
    jdbc.update("DELETE FROM mail_outbox WHERE kind = 'MONITOR_ALERT' AND subject LIKE ?", "%" + w.budi + "%");
  }

  @Test
  @DisplayName("拉成交：备注不是 CRM# 的余额、信用成交各一条高级提醒发安全类收件人；CRM# 的、交易成交不提醒；再拉一轮不重复")
  void nonCrmBalanceDeal() {
    var manual = new CommissionCalcMt5Fake.Deal(next(), w.budi, now.minusSeconds(400), 2, 0, "", 0, 0, "manual fix", 50.0);
    var credit = new CommissionCalcMt5Fake.Deal(next(), w.budi, now.minusSeconds(390), 3, 0, "", 0, 0, "", 20.0);
    var ours = new CommissionCalcMt5Fake.Deal(next(), w.budi, now.minusSeconds(380), 2, 0, "", 0, 0, "CRM#W2M-261209-000001", -30.0);
    mt5.add(manual);
    mt5.add(credit);
    mt5.add(ours);
    var trade = out(w.budi, now.minusSeconds(300), w.eur, 10_000);
    assertThat(ops.runRound().outcome()).isEqualTo(Outcome.DONE);

    assertThat(alerts(manual.deal())).hasSize(1);
    assertThat(alerts(manual.deal()).get(0)).containsEntry("level", "HIGH").containsEntry("category", "MT5_BALANCE").containsEntry("status", "OPEN");
    assertThat((String) alerts(manual.deal()).get(0).get("title_zh")).isEqualTo("MT5 后台改余额：账号 " + w.budi);
    assertThat((String) alerts(manual.deal()).get(0).get("body_zh")).contains("余额类成交 " + manual.deal()).contains("金额 50.0").contains("备注 manual fix");
    assertThat(alerts(credit.deal())).as("信用（赠金）成交也算改余额").hasSize(1);
    assertThat((String) alerts(credit.deal()).get(0).get("body_zh")).contains("备注 （空）");
    assertThat(alerts(ours.deal())).as("crm 自己发的（CRM# 开头）不提醒").isEmpty();
    assertThat(alerts(trade.deal())).isEmpty();

    for (String to : List.of("alert1@example.test", "alert2@example.test")) {
      assertThat(mailsTo(to, w.budi)).as("安全类收件人 " + to).hasSize(2).allMatch(s -> s.startsWith("【高级提醒】MT5 后台改余额：账号 " + w.budi));
    }
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mail_outbox WHERE kind = 'MONITOR_ALERT' AND subject LIKE ?", Long.class, "%" + w.budi + "%"))
        .as("只发安全类收件人，不发提醒邮箱的类").isEqualTo(4);

    clock.set(now.plusSeconds(300));
    assertThat(ops.runRound().outcome()).isEqualTo(Outcome.DONE);
    assertThat(alerts(manual.deal())).as("已经入库的不再提醒").hasSize(1);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mail_outbox WHERE kind = 'MONITOR_ALERT' AND subject LIKE ?", Long.class, "%" + w.budi + "%")).isEqualTo(4);
  }
}
