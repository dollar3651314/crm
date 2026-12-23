package app.crm.monitor.internal;

import app.crm.common.monitor.MonitorCounts;
import app.crm.funds.api.FundsHealth;
import app.crm.monitor.api.Monitor;
import app.crm.mtsync.api.MtAlerts;
import app.crm.rebate.api.RebateHealth;
import java.time.LocalDate;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/** {@link Monitor} 的实现（第 6 批 B6-7）。 */
@Component
class MonitorImpl implements Monitor {
  private static final Logger log = LoggerFactory.getLogger(MonitorImpl.class);

  static final String T_HEARTBEAT = "MON_HEARTBEAT";
  static final String T_WALLET = "MON_WALLET";
  static final String T_RECHECK = "MON_RECHECK";
  /** 提醒正文里最多列几条（邮件的 detail 变量按字截到 500，见 TemplateKey.VAR_MAX） */
  static final int LIST_MAX = 6;

  private final MonitorService service;
  private final HeartbeatClient heartbeat;
  private final MtAlerts alerts;
  private final MonitorCounts counts;
  private final FundsHealth funds;
  private final RebateHealth rebate;
  private final MonitorRules rules;

  MonitorImpl(MonitorService service, HeartbeatClient heartbeat, MtAlerts alerts, MonitorCounts counts, FundsHealth funds, RebateHealth rebate, MonitorRules rules) {
    this.rules = rules;
    this.service = service;
    this.heartbeat = heartbeat;
    this.alerts = alerts;
    this.counts = counts;
    this.funds = funds;
    this.rebate = rebate;
  }

  @Override
  public boolean disk(String path, int usedPercent) {
    if (usedPercent < 0 || usedPercent > 100) throw new IllegalArgumentException("磁盘用量要在 0～100 之间");
    return service.disk(path, usedPercent);
  }

  @Override
  public Heartbeat heartbeat(LocalDate serverDay) {
    return heartbeat(serverDay, heartbeat);
  }

  /** 同上，发送用哪个客户端由调用方给（同包的用例换成指向本机假服务、或网址为空的客户端） */
  Heartbeat heartbeat(LocalDate serverDay, HeartbeatClient client) {
    try {
      if (!client.configured()) {
        log.warn("外部心跳没配（CRM_HEARTBEAT_URL 为空），{} 的夜间任务链做完了但没报到", serverDay);
        return Heartbeat.NOT_CONFIGURED;
      }
      String why = client.ping();
      if (why == null) {
        log.info("外部心跳：{} 已报到", serverDay);
        return Heartbeat.SENT;
      }
      log.error("外部心跳没报到（{}）：{}", serverDay, why);
      once(T_HEARTBEAT, serverDay, MonitorRules.OPS_AMOS, new MonitorRules.Text("外部心跳没报到：" + serverDay, "External heartbeat failed: " + serverDay,
          serverDay + " 的夜间任务链第 ④ 步已做完，但向外部心跳服务报到失败（" + why + "）。外部服务到点收不到会另发邮件；链本身不受影响。"
              + "请检查服务器能不能访问外部心跳服务、.env 里的 CRM_HEARTBEAT_URL 是否正确（网址不写在这封信里）。",
          "The nightly chain for " + serverDay + " finished step 4, but the ping to the external heartbeat service failed. The external service"
              + " will email if it gets no ping in time; the chain itself is not affected. Check outbound access and CRM_HEARTBEAT_URL in .env."));
      return Heartbeat.FAILED;
    } catch (RuntimeException e) {
      log.error("外部心跳出错（{}），不挡夜间任务链", serverDay, e);
      return Heartbeat.FAILED;
    }
  }

  @Override
  public Checks nightlyChecks(LocalDate serverDay) {
    FundsHealth.WalletCheck w = funds.checkWallets();
    if (w.mismatchCount() > 0) {
      StringBuilder zh = new StringBuilder();
      StringBuilder en = new StringBuilder();
      for (FundsHealth.WalletMismatch m : w.mismatches().subList(0, Math.min(LIST_MAX, w.mismatches().size()))) {
        zh.append("· 钱包 ").append(m.walletId()).append("（客户 ").append(m.customerId()).append("，").append(m.kind()).append("）").append(itemZh(m.item()))
            .append("：钱包里 ").append(m.wallet().toPlainString()).append("，按").append(m.item().equals("FROZEN") ? "单子" : "流水").append("算 ")
            .append(m.expected().toPlainString()).append('\n');
        en.append("· wallet ").append(m.walletId()).append(" (customer ").append(m.customerId()).append(", ").append(m.kind()).append(") ")
            .append(m.item().toLowerCase(java.util.Locale.ROOT)).append(": wallet ").append(m.wallet().toPlainString()).append(", expected ")
            .append(m.expected().toPlainString()).append('\n');
      }
      once(T_WALLET, serverDay, new MonitorRules.Route(MtAlerts.Level.HIGH, Set.of(), true), new MonitorRules.Text(
          "钱包核对不一致：" + w.mismatchCount() + " 处（" + serverDay + "）", "Wallet check mismatch: " + w.mismatchCount() + " (" + serverDay + ")",
          serverDay + " 夜间钱包核对（余额 = 流水合计、欠款 = 最后一条流水、冻结 = 在途单子合计）有 " + w.mismatchCount() + " 处对不上，系统没有自动改：\n" + zh
              + "请核对后按调账处理。",
          "The nightly wallet check for " + serverDay + " found " + w.mismatchCount() + " mismatch(es); nothing was changed automatically:\n" + en
              + "Check them and fix with an adjustment."));
    }
    RebateHealth.Recheck r = rebate.recheckDay(serverDay);
    if (r.mismatchCount() > 0) {
      StringBuilder zh = new StringBuilder();
      StringBuilder en = new StringBuilder();
      for (RebateHealth.Mismatch m : r.mismatches().subList(0, Math.min(LIST_MAX, r.mismatches().size()))) {
        zh.append("· 成交 ").append(m.deal()).append(" IB ").append(m.ibId()).append("：明细 ").append(m.stored().toPlainString()).append("，重算 ")
            .append(m.recomputed().toPlainString()).append('\n');
        en.append("· deal ").append(m.deal()).append(" IB ").append(m.ibId()).append(": stored ").append(m.stored().toPlainString()).append(", recomputed ")
            .append(m.recomputed().toPlainString()).append('\n');
      }
      once(T_RECHECK, serverDay, new MonitorRules.Route(MtAlerts.Level.HIGH, Set.of(), true), new MonitorRules.Text(
          "佣金重算对比不一致：" + r.mismatchCount() + " 条（" + serverDay + "）", "Commission recheck mismatch: " + r.mismatchCount() + " (" + serverDay + ")",
          serverDay + " 的佣金明细按现在的数据重算一遍，有 " + r.mismatchCount() + " 条金额对不上（只比不改）：\n" + zh + "可能有人改过方案、链路额度或成交副本，请核对。",
          "Recomputing the commission items of " + serverDay + " gave " + r.mismatchCount() + " different amount(s) (compared only, nothing changed):\n" + en
              + "Plans, chain quotas or deal copies may have been changed; please check."));
    }
    return new Checks(w.wallets(), w.mismatchCount(), r.checked(), r.mismatchCount(), r.incomplete());
  }

  private static String itemZh(String item) {
    return switch (item) {
      case "BALANCE" -> "余额";
      case "DEBT" -> "欠款";
      default -> "冻结";
    };
  }

  /**
   * 任务类提醒（4.9）：同一 (服务器日, 类型) 只提醒一次（行和信都只一次，确认后重跑也不再写），任务重跑不重复发；
   * 名额和写行、排信同一事务（#113 审查 🟡2）。🟡1"名额只闸邮件"只用于按小时的那几类（MonitorRules）
   */
  /** 宿主机 crm 命令报来的服务器事件（第 8 批 B8-1） */
  static final String T_SERVER = "MON_SERVER";
  /** 服务器事件的说明最多留多少个字（邮件变量按字截到 500，见 TemplateKey.VAR_MAX） */
  static final int SERVER_DETAIL_MAX = 500;

  @Override
  public boolean serverAlert(String kind, String object, String titleZh, String detail) {
    if (kind == null || !kind.matches("[a-z][a-z0-9-]{0,31}")) throw new IllegalArgumentException("类别只许小写字母、数字和 -（最多 32 个字）");
    if (object == null || !object.matches("[0-9A-Za-z:T.-]{1,32}")) throw new IllegalArgumentException("对象只许时刻那样的字（最多 32 个字）");
    String t = clip(titleZh == null || titleZh.isBlank() ? "服务器告警：" + kind : titleZh.strip(), 100);
    String d = clip(detail == null ? "" : detail.strip(), SERVER_DETAIL_MAX);
    return rules.on(T_SERVER, kind + "@" + object, MonitorRules.AMOS_HIGH, new MonitorRules.Text(t, "Server alert: " + kind,
        d + "（服务器上的 crm 命令报来的，" + object + " UTC）",
        "Reported by the crm command on the server (" + kind + ", " + object + " UTC). See the Chinese text for details."));
  }

  private static String clip(String s, int max) {
    return s.codePointCount(0, s.length()) <= max ? s : s.substring(0, s.offsetByCodePoints(0, max));
  }

  private void once(String type, LocalDate serverDay, MonitorRules.Route route, MonitorRules.Text t) {
    alerts.raiseMonitorOnce(new MtAlerts.Alert(route.level(), type, MonitorRules.openKey(type, serverDay.toString()), t.titleZh(), t.titleEn(), t.bodyZh(), t.bodyEn()),
        route.categories(), route.security(), () -> counts.once(type + ":" + serverDay, serverDay.atStartOfDay()));
  }
}
