package app.crm.common.outbound;

/**
 * 对外发请求前的闸门（第 7 批 B7-6，技术方案 13.6"恢复演练"）：TopUP、MT5 网关、外部心跳的每个发请求的方法<b>第一句</b>先问 {@link #recordOnly()}，
 * 为真就只调 {@link #record} 记一笔、<b>不发出</b>，按"没发出"返回（同连不上：调用方本来就把它当成没发出处理，资金类不自动重发）。
 * 邮件不走这里：{@code verify} profile 下用 {@link RecordOnlyMailSender} 换掉 JavaMailSender。
 * <p>平时没有这个 Bean，各客户端用 {@link #SEND}（照常发）；只有 {@code verify} profile（{@code crm restore --verify-only} 起的 crm-app）注册
 * {@link RecordOnlyOutbound}。生产配置带 {@code verify} 由 {@code ProductionGuard} 拒绝启动。
 * <p>机器检查：{@code OutboundGateUsedTest}——调了 {@code HttpClient.send} 的类必须也调了 {@link #recordOnly()}，新加的外部客户端漏接闸门会红。
 */
public interface OutboundGate {
  /** 渠道：TopUP、MT5 网关、邮件、外部心跳 */
  enum Channel { TOPUP, MT5_GATEWAY, SMTP, HEARTBEAT }

  /** 为真 = 只记录、不发出 */
  boolean recordOnly();

  /**
   * 记一笔没发出的请求。只记渠道、方法、路径（不带查询串）和单号这类引用，<b>不记请求体、地址、密钥、邮件正文</b>（底线 1；日志也一样）。
   */
  void record(Channel channel, String method, String path, String ref);

  /** 照常发（不是演练模式时各客户端的默认值） */
  OutboundGate SEND = new OutboundGate() {
    @Override
    public boolean recordOnly() {
      return false;
    }

    @Override
    public void record(Channel channel, String method, String path, String ref) {
      // 照常发的时候不记
    }
  };

  /** 路径去掉查询串（查询串里有客户号、单号，不进记录） */
  static String pathOnly(String path) {
    if (path == null) return "";
    int q = path.indexOf('?');
    return q < 0 ? path : path.substring(0, q);
  }
}
