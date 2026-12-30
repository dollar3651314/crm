package app.crm.mtsync.api;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

/**
 * MT5 只读目录：组、品种、账号。真实实现走 mt-gateway（{@link MtGatewayClient}），用例里换成假实现，不依赖真 MT5。
 * <p>这层单独拎出来是为了 B2-2 的同步服务不直接绑 HTTP：同步的比对、告警、合并都能在真 MySQL 上测。
 */
public interface MtDirectory {
  record Group(String name, String currency) {}

  /** contractSize：MT5 的 ContractSize（crm-proto-gap-2 H16）；读不到为空 */
  record Symbol(String symbol, String description, String path, Integer digits, java.math.BigDecimal contractSize) {
    public Symbol(String symbol, String description, String path, Integer digits) {
      this(symbol, description, path, digits, null);
    }
  }

  /** 账号快照。余额、信用是 MT5 口径（美元两位小数）；openedAt 是 MT5 注册时间（UTC，可能为空） */
  record Account(long login, String group, Integer leverage, BigDecimal balance, BigDecimal credit, LocalDateTime openedAt) {}

  List<Group> groups();

  List<Symbol> symbols();

  /** 全部账号（组掩码 *）。量大时按组分批由实现负责，调用方只看结果 */
  List<Account> accounts();
}
