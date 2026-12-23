package archfixture.outbound;

import app.crm.common.outbound.OutboundGate;

/** 反例 X2：自己实现一个永远照常发的闸门 */
public class BadOwnGate implements OutboundGate {
  @Override
  public boolean recordOnly() {
    return false;
  }

  @Override
  public void record(Channel channel, String method, String path, String ref) {}
}
