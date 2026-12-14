package app.crm.common.docno;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.regex.Pattern;

/**
 * 单号（技术方案 3.6）：{@code 类型码-服务器日-序号}，序号至少 6 位、不够补零，超过 999,999 自动变 7 位（不设上限、不因单号拒单）。
 * 写进 MT5 备注是 {@code CRM#单号}，6 位序号时 21 个字符、7 位时 22 个，都在 31 以内（31 的上限是【推断】，上线前实测）。
 * 取号见 {@link DocNoAllocator}（{@code doc_seq} 表行锁）。
 * <p>客户号不再用这套（第 2 批 B0，C162）：日期 + 序号能推出注册量，改成随机的 {@link app.crm.customer.api.CustomerNo}；库里旧的 KH 计数行留着不用。
 * 其他单号（出入金等）会被客户看到的，第一个资金 PR 开工前另定（PR-③ 方案 6.3.6）。
 */
public final class DocNo {
  /** 类型码。 */
  public enum Type { DEP, WDR, W2M, M2W, TRF, ADJ, MTA, COM, CWD, OPN, LEV, APR }

  public static final String COMMENT_PREFIX = "CRM#";
  private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyMMdd");
  private static final Pattern FORMAT = Pattern.compile("(DEP|WDR|W2M|M2W|TRF|ADJ|MTA|COM|CWD|OPN|LEV|APR)-\\d{6}-\\d{6,}");

  private DocNo() {}

  public static String format(Type type, LocalDate serverDay, long seq) {
    if (seq < 1) throw new IllegalArgumentException("序号从 1 起");
    return type + "-" + serverDay.format(DAY) + "-" + String.format("%06d", seq);
  }

  public static boolean valid(String no) {
    return no != null && FORMAT.matcher(no).matches();
  }

  /** MT5 备注：CRM#单号。 */
  public static String mt5Comment(String no) {
    if (!valid(no)) throw new IllegalArgumentException("单号格式不对：" + no);
    return COMMENT_PREFIX + no;
  }

  /** 从 MT5 备注里认出 crm 单号；不是 crm 写的返回 null。 */
  public static String fromMt5Comment(String comment) {
    if (comment == null || !comment.startsWith(COMMENT_PREFIX)) return null;
    String no = comment.substring(COMMENT_PREFIX.length());
    return valid(no) ? no : null;
  }
}
