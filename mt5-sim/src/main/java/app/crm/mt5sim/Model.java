package app.crm.mt5sim;

import java.util.LinkedHashMap;
import java.util.Map;

/** 模拟器的数据（只在内存）。字段名照 MT5 Web API 的习惯用大写开头（Login、Group、Leverage…）输出。 */
public final class Model {
  private Model() {}

  /** MT5 deal 的 Action（和 MQL5 的 ENUM_DEAL_TYPE 顺序一致）。 */
  public static final int DEAL_BUY = 0;
  public static final int DEAL_SELL = 1;
  public static final int DEAL_BALANCE = 2;
  public static final int DEAL_CREDIT = 3;
  /** MT5 deal 的 Entry（ENUM_DEAL_ENTRY）。 */
  public static final int ENTRY_IN = 0;
  public static final int ENTRY_OUT = 1;

  public static final class User {
    long login;
    String group;
    int leverage;
    String name = "";
    String email = "";
    String comment = "";
    String passMainHash;
    String passInvestorHash;
    double balance;
    double credit;
    long registration;

    Map<String, Object> toJson() {
      Map<String, Object> m = new LinkedHashMap<>();
      m.put("Login", login);
      m.put("Group", group);
      m.put("Leverage", leverage);
      m.put("Name", name);
      m.put("Email", email);
      m.put("Comment", comment);
      m.put("Balance", balance);
      m.put("Credit", credit);
      m.put("Registration", registration);
      return m;
    }
  }

  public static final class Position {
    long position;
    long login;
    String symbol;
    int action; // 0 买 1 卖
    double lots;
    double priceOpen;
    long timeCreate;

    Map<String, Object> toJson(double priceCurrent, double profit) {
      Map<String, Object> m = new LinkedHashMap<>();
      m.put("Position", position);
      m.put("Login", login);
      m.put("Symbol", symbol);
      m.put("Action", action);
      m.put("Volume", Math.round(lots * 10000));
      m.put("PriceOpen", priceOpen);
      m.put("PriceCurrent", priceCurrent);
      m.put("Profit", profit);
      m.put("TimeCreate", timeCreate);
      return m;
    }
  }

  public static final class Deal {
    long deal;
    long login;
    long order;
    long positionId;
    int action;
    int entry;
    String symbol = "";
    double lots;
    double price;
    double profit;
    double commission;
    double storage;
    String comment = "";
    long time;
    long timeMsc;

    Map<String, Object> toJson() {
      Map<String, Object> m = new LinkedHashMap<>();
      m.put("Deal", deal);
      m.put("Login", login);
      m.put("Order", order);
      m.put("PositionID", positionId);
      m.put("Action", action);
      m.put("Entry", entry);
      m.put("Symbol", symbol);
      m.put("Volume", Math.round(lots * 10000));
      m.put("Price", price);
      m.put("Profit", profit);
      m.put("Commission", commission);
      m.put("Storage", storage);
      m.put("Comment", comment);
      m.put("Time", time);
      m.put("TimeMsc", timeMsc);
      return m;
    }
  }
}
