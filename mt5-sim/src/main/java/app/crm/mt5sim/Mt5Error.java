package app.crm.mt5sim;

/**
 * 业务错误，按 MT5 Web API 的习惯返回 {"retcode":"<代码> <说明>"}。
 * 代码：3 参数不对、13 没找到、3004 账号已存在、10019 钱不够（10019 来自 MQL5 公开文档 TRADE_RETCODE_NO_MONEY，其余是推断）。
 */
public class Mt5Error extends RuntimeException {
  public static final String PARAMS = "3 Invalid parameters";
  public static final String NOT_FOUND = "13 Not found";
  public static final String USER_EXISTS = "3004 User exists";
  public static final String NO_MONEY = "10019 No money";

  private final String retcode;

  public Mt5Error(String retcode, String detail) {
    super(detail);
    this.retcode = retcode;
  }

  public String retcode() {
    return retcode;
  }
}
