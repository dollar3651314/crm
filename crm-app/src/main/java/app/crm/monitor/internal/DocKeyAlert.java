package app.crm.monitor.internal;

import app.crm.common.crypto.DocKeyCheck.DocKeyCheckFailed;
import app.crm.common.outbound.OutboundGate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * 证件密钥自检失败的提醒（第 7 批 B7-6，Amos 12-23 定）：{@link app.crm.common.crypto.DocKeyCheck} 每个失败的版本发一个事件，这里发一条<b>高级</b>提醒，
 * 走第 6 批监控已有的提醒通道（{@link MonitorRules#on}：写 {@code mt_alert} + 模板 MONITOR_ALERT 邮件），收件人同"外部心跳没报到"（运营 MT5 类 + Amos，{@link MonitorRules#OPS_AMOS}）。
 * <ul>
 *   <li>去重：对象 = "v版本:原因代号"，同一版本同一原因还待处理时只有一条（{@code open_key_u}），重启不重复发；处理掉之后下次启动还失败会再提醒。</li>
 *   <li>正文只写版本号、结论、变量名（CRM_DOC_KEYS / CRM_DOC_HMAC_KEY），不含密钥、样本（底线 1）。</li>
 *   <li>不挡启动、不暂停上传：发提醒出错只记日志。</li>
 *   <li>演练模式（verify）：只经 {@link OutboundGate#record} 记一笔，不写提醒、不发信。</li>
 * </ul>
 */
@Component
class DocKeyAlert {
  private static final Logger log = LoggerFactory.getLogger(DocKeyAlert.class);
  static final String T_DOC_KEY = "MON_DOC_KEY";

  private final MonitorRules rules;
  private OutboundGate gate = OutboundGate.SEND;

  DocKeyAlert(MonitorRules rules) {
    this.rules = rules;
  }

  @Autowired(required = false)
  void setOutboundGate(OutboundGate gate) {
    if (gate != null) this.gate = gate;
  }

  /** 对象键：版本 + 原因代号 */
  static String object(DocKeyCheckFailed e) {
    return "v" + e.version() + ":" + e.reason();
  }

  @EventListener
  void on(DocKeyCheckFailed e) {
    if (gate.recordOnly()) {
      gate.record(OutboundGate.Channel.SMTP, "ALERT", T_DOC_KEY, object(e));
      return;
    }
    try {
      rules.on(T_DOC_KEY, object(e), MonitorRules.OPS_AMOS, new MonitorRules.Text(
          "证件密钥自检失败：v" + e.version(), "Document key self-check failed: v" + e.version(),
          "证件密钥版本 v" + e.version() + "：" + e.verdict() + "。请核对服务器上的 CRM_DOC_KEYS、CRM_DOC_HMAC_KEY（只核对，不要把值发到邮件或聊天里）。crm-app 照常启动、证件上传没有暂停。",
          "Document key version v" + e.version() + " failed the self-check (" + e.reason() + "). Check CRM_DOC_KEYS and CRM_DOC_HMAC_KEY on the server. crm-app started normally; uploads are not paused."));
    } catch (RuntimeException ex) {
      log.error("证件密钥自检 v{}：提醒没写进去（{}）", e.version(), ex.getClass().getSimpleName());
    }
  }
}
