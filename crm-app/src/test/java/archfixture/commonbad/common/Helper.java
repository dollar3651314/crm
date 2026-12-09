package archfixture.commonbad.common;

import archfixture.commonbad.funds.Wallet;

/** 反例：common 依赖业务模块。 */
public class Helper {
  public int run() {
    return new Wallet().id();
  }
}
