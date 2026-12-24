package app.crm.tradeacct.internal;

import app.crm.customer.api.Customers;
import app.crm.customer.api.MaskedName;
import app.crm.notify.api.MailVars;
import app.crm.notify.api.TemplateKey;
import app.crm.notify.api.TemplateMailer;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 开户、改杠杆、改 MT5 密码的客户通知（第 2 批开户缺口；说明书 32 的 E-08、E-09、E-10，03 的 3.6，15 的 15.6）。
 * 和单据改状态在<b>同一个事务</b>里调：单据回滚通知跟着回滚，提交了通知一定在。
 * <ul>
 *   <li>站内信经 {@link Customers#addNotice}（已禁用的客户不发，TZ-7）；文字和 KYC、注册的站内信一样写在代码里，中英两份。</li>
 *   <li>邮件只有开户成功一封（E-08：登录号、服务器名，不含密码，R-03-13），走模板 {@link TemplateKey#CUST_MT_OPENED}；
 *       E-09、E-10、改密码在需求里只有站内信，不发邮件。</li>
 *   <li>开户成功另给上级 IB 一条站内信"名下客户新开账号"（E-08），只写客户打码名（{@link MaskedName}，36 的 MG-6），不写登录号。</li>
 *   <li>原因写大白话（R-03-08、R-15-05）：原始错误码只留在单据和后台。</li>
 * </ul>
 */
@Component
public class TradeNotices {
  private final Customers customers;
  private final TemplateMailer mailer;
  private final JdbcTemplate jdbc;
  private final String serverName;

  public TradeNotices(Customers customers, TemplateMailer mailer, JdbcTemplate jdbc, @Value("${crm.mt.server-name:}") String serverName) {
    this.customers = customers;
    this.mailer = mailer;
    this.jdbc = jdbc;
    this.serverName = serverName == null ? "" : serverName.strip();
  }

  /** MT5 服务器名（配置项 CRM_MT5_SERVER_NAME）；没配返回 null */
  public String serverName() {
    return serverName.isEmpty() ? null : serverName;
  }

  private String serverOrDash() {
    return serverName.isEmpty() ? "—" : serverName;
  }

  // ------------------------------------------------------------------ 开户（E-08、E-09、3.6）

  /** 开户成功（直接成功、复查查到、客服核对查到、客服标已开户都走这里）：客户站内信 + 邮件，上级 IB 站内信 */
  void opened(long customerId, long login) {
    String server = serverOrDash();
    boolean sent = customers.addNotice(customerId, "E-08", "MT5 账号已开通", "MT5 account opened",
        "你的 MT5 交易账号已开通。登录号：" + login + "，服务器：" + server + "。请在\"交易账号\"页设置 MT5 主密码后登录。",
        "Your MT5 trading account is ready. Login: " + login + ", server: " + server + ". Set your MT5 main password on the Accounts page, then log in.");
    if (sent) {
      Customers.Customer c = customers.get(customerId);
      mailer.send(TemplateKey.CUST_MT_OPENED, c.email(), MailVars.of().put("login", login).put("server", server));
    }
    notifyIb(customerId);
  }

  /** 上级 IB（customer.parent_ib_id 是 IB 的客户号）：站内信"名下客户新开账号"，只写打码名 */
  private void notifyIb(long customerId) {
    Customers.Customer c = customers.get(customerId);
    if (c.parentIbId() == null) return;
    String masked = MaskedName.of(c.name(), c.email());
    customers.addNotice(c.parentIbId(), "E-08", "名下客户新开账号", "Your client opened an account", "你名下的客户 " + masked + " 新开了一个 MT5 交易账号。",
        "Your client " + masked + " opened a new MT5 trading account.");
  }

  /** 开户没成功的原因（门户和站内信共用一套分类）：MT5 明确拒绝 / 连不上交易服务器（确定没发出） / 客服核对后作废 */
  public enum OpenFail { MT5_REFUSED, GATEWAY, VOID }

  /** 按开户单的 error_code 分类（REFUSED 的单才有意义） */
  public static OpenFail openFail(String errorCode) {
    String e = errorCode == null ? "" : errorCode;
    if (e.startsWith("MT5_REFUSED")) return OpenFail.MT5_REFUSED;
    if (e.startsWith("GATEWAY_")) return OpenFail.GATEWAY;
    return OpenFail.VOID;
  }

  /** 开户没成功（E-09，大白话原因） */
  void openFailed(long customerId, OpenFail why) {
    List<String> body = switch (why) {
      case MT5_REFUSED -> List.of("交易服务器拒绝了这次开户，没有开出账号，这个登录号不会再用。你可以重新开户（会换一个新的登录号）。",
          "The trading server declined this request and no account was opened. You can open again; you will get a new login.");
      case GATEWAY -> List.of("暂时连不上交易服务器，这次没有开户。请稍后再试。", "We could not reach the trading server, so no account was opened. Please try again later.");
      case VOID -> List.of("客服核对后确认这次开户没有成功，名额已经释放，你可以重新开户。",
          "Support checked and confirmed this account was not opened. The slot is free again; you can open a new account.");
    };
    customers.addNotice(customerId, "E-09", "开户未成功", "Account not opened", body.get(0), body.get(1));
  }

  /** 开户结果暂时不明（E-09 的"处理中"）：不重发，按登录号核对，查清后再通知 */
  void openPending(long customerId) {
    customers.addNotice(customerId, "E-09", "开户处理中", "Account opening in progress",
        "交易服务器响应慢，开户正在核对，不需要重新提交。查清后会再通知你。",
        "The trading server is slow to respond. We are checking the result; there is no need to submit again. We will let you know.");
  }

  // ------------------------------------------------------------------ 改杠杆（E-10、15.6）

  /** 改杠杆单的客户号和前后杠杆 */
  private record Lev(long customerId, long login, int from, int to) {}

  private Lev lev(long orderId) {
    return jdbc.query("SELECT customer_id, login, from_leverage, to_leverage FROM mt_leverage_order WHERE id=?",
        rs -> rs.next() ? new Lev(rs.getLong(1), rs.getLong(2), rs.getInt(3), rs.getInt(4)) : null, orderId);
  }

  /** 改杠杆完成 */
  void leverageDone(long orderId) {
    Lev o = lev(orderId);
    if (o == null) return;
    customers.addNotice(o.customerId(), "E-10", "杠杆已修改", "Leverage changed", "MT5 " + o.login() + " 的杠杆已改成 1:" + o.to() + "。",
        "The leverage of MT5 " + o.login() + " is now 1:" + o.to() + ".");
  }

  /** 改杠杆没改成：MT5 明确拒绝（manual = false），或客服核对后标失败（manual = true）；杠杆不变 */
  void leverageFailed(long orderId, boolean manual) {
    Lev o = lev(orderId);
    if (o == null) return;
    String zh = manual ? "客服核对后确认没有改成" : "交易服务器拒绝了这次修改";
    String en = manual ? "Support checked and confirmed the change did not go through" : "The trading server declined the change";
    customers.addNotice(o.customerId(), "E-10", "杠杆没有改成", "Leverage not changed",
        "MT5 " + o.login() + " 改成 1:" + o.to() + " 没有成功：" + zh + "。杠杆还是 1:" + o.from() + "，可以重新提交。",
        "Changing MT5 " + o.login() + " to 1:" + o.to() + " failed: " + en + ". The leverage is still 1:" + o.from() + "; you can submit again.");
  }

  /** 改杠杆被客服驳回（E-10，带客服写的原因） */
  void leverageRejected(long orderId, String reason) {
    Lev o = lev(orderId);
    if (o == null) return;
    String why = reason == null || reason.isBlank() ? "—" : reason.strip();
    customers.addNotice(o.customerId(), "E-10", "改杠杆申请被驳回", "Leverage request rejected",
        "MT5 " + o.login() + " 改成 1:" + o.to() + " 的申请被驳回，原因：" + why + "。杠杆还是 1:" + o.from() + "。",
        "Your request to change MT5 " + o.login() + " to 1:" + o.to() + " was rejected. Reason: " + why + ". The leverage is still 1:" + o.from() + ".");
  }

  // ------------------------------------------------------------------ 改 MT5 密码（03 的 3.6：客户站内信"已修改"）

  /** 改密码不在事务里（调网关）：站内信自己开事务、先锁客户行（规则 15 #11，Customers#inOwnTxLocked） */
  void passwordChanged(long customerId, long login, boolean main) {
    customers.inOwnTxLocked(customerId, () -> customers.addNotice(customerId, "MT5_PASSWORD", main ? "MT5 主密码已修改" : "MT5 只读密码已修改", main ? "MT5 main password changed" : "MT5 investor password changed",
        "MT5 " + login + " 的" + (main ? "主密码" : "只读密码") + "已修改。不是你本人操作请马上联系客服。",
        "The " + (main ? "main" : "investor") + " password of MT5 " + login + " has been changed. Not you? Contact support immediately."));
  }
}
