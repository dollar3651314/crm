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
  /** 反手：一笔成交先平掉原持仓（VolumeClosed）再开反方向的新仓。 */
  public static final int ENTRY_INOUT = 2;
  /** 用反向持仓对冲平仓（close by）。 */
  public static final int ENTRY_OUT_BY = 3;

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
    /** 成交量原值（手数 × 10000，MT5 Web API 的口径【推断，上线前实测 T7】）。 */
    long volume;
    /** INOUT、OUT、OUT_BY 平掉的量（原值）；IN 为 0。 */
    long volumeClosed;
    double price;
    double profit;
    double commission;
    double storage;
    String comment = "";
    /** 成交那一刻账号所在的组（组掩码"按成交时的组"语义用）。 */
    String group = "";
    long time;
    long timeMsc;
    /** 什么时候起查得到（UTC 毫秒）；0 = 马上。用来模拟"晚 N 秒才查得到"。 */
    long visibleAtUtcMs;

    double lots() {
      return volume / 10000.0;
    }

    Map<String, Object> toJson() {
      Map<String, Object> m = new LinkedHashMap<>();
      m.put("Deal", deal);
      m.put("Login", login);
      m.put("Order", order);
      m.put("PositionID", positionId);
      m.put("Action", action);
      m.put("Entry", entry);
      m.put("Symbol", symbol);
      m.put("Volume", volume);
      m.put("VolumeClosed", volumeClosed);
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
