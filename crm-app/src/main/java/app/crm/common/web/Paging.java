package app.crm.common.web;

import app.crm.common.error.BizException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 列表分页（说明书 35 的 LB-4、LB-5）：<b>游标翻页</b>（PR #18 测试审查 🟡2 改）。
 * <ul>
 *   <li>每页 10 / 20 / 50，默认 10。</li>
 *   <li>按（时间, id）排序，同一时刻按 id（LB-4"同值时按编号倒序"）。下一页从上一页最后一行之后接着取（{@code after} 游标），
 *       不用 OFFSET，也不用"快照号"。</li>
 *   <li>为什么不用快照号（原来的 asOf = 这一刻最大 id）：自增 id 插入时分配、提交时才看得见，晚提交的小 id 会让第 2 页重复一条、
 *       漏一条（测试审查实际复现）。游标翻页不会重复：每一页只取排在上一页最后一行之后的行；翻页途中新写进来、排在游标前面的行
 *       留到回第 1 页时再看（和"新来的不插进已经翻过的页"同一个意思）。快照号还会把全表最大 id 给只看资金类的人（运维安全审查 🟢2），一起去掉。</li>
 *   <li>只能一页一页往后翻（前端记住每页的游标，往回翻用记住的）；"共 N 条""第 x / y 页"照常显示。</li>
 * </ul>
 * 后台的列表接口都返回 {@link Page}（机器检查 {@code PagingEndpointsTest}：要有 size、after 参数，不许有 page、offset）。
 */
public record Paging(int size, Cursor after) {
  public static final Set<Integer> SIZES = Set.of(10, 20, 50);
  public static final int DEFAULT_SIZE = 10;

  /** 游标：上一页最后一行的时间（UTC，毫秒）和 id；写成 "毫秒_编号" 给前端原样带回 */
  public record Cursor(LocalDateTime at, long id) {
    private static final Pattern P = Pattern.compile("(\\d{1,15})_(\\d{1,18})");

    public String encode() {
      return at.toInstant(ZoneOffset.UTC).toEpochMilli() + "_" + id;
    }

    static Cursor parse(String s) {
      Matcher m = P.matcher(s);
      if (!m.matches()) throw new BizException(400, "BAD_PAGE", "翻页位置不合法");
      return new Cursor(LocalDateTime.ofInstant(Instant.ofEpochMilli(Long.parseLong(m.group(1))), ZoneOffset.UTC), Long.parseLong(m.group(2)));
    }
  }

  /** 从请求参数读；不合法 400 BAD_PAGE（不悄悄改成默认值，前端传错要看得到） */
  public static Paging of(Integer size, String after) {
    int s = size == null ? DEFAULT_SIZE : size;
    if (!SIZES.contains(s)) throw new BizException(400, "BAD_PAGE", "每页只能是 10、20、50 条");
    return new Paging(s, after == null || after.isBlank() ? null : Cursor.parse(after.strip()));
  }

  /**
   * 游标翻页用的表和列（调用方写成 static final 常量，不来自请求）。游标精确到毫秒，所以时间列必须是 DATETIME(3)：
   * 换成 DATETIME(6) 同一毫秒里的行会被跳过，换成 DATETIME 同一秒里的会重复——`arch/CursorColumnsTest` 查库核对每个常量（PR #18 复审 🟢5）。
   */
  public record CursorCols(String table, String alias, String atCol, String idCol) {
    String at() {
      return alias + "." + atCol;
    }

    String id() {
      return alias + "." + idCol;
    }
  }

  /**
   * 游标条件（拼在 WHERE 后面）：倒序取"排在游标后面"的 = 时间更早，或同一时刻 id 更小；正序反过来。没有游标返回空串。
   * 参数按顺序加进 args。
   */
  public String keyset(CursorCols c, boolean asc, List<Object> args) {
    if (after == null) return "";
    String atCol = c.at();
    String idCol = c.id();
    String op = asc ? ">" : "<";
    args.add(java.sql.Timestamp.valueOf(after.at()));
    args.add(java.sql.Timestamp.valueOf(after.at()));
    args.add(after.id());
    return " AND (" + atCol + " " + op + " ? OR (" + atCol + " = ? AND " + idCol + " " + op + " ?))";
  }

  /** 多取一行：有第 size + 1 行说明还有下一页 */
  public int fetch() {
    return size + 1;
  }

  /**
   * 一页结果：items 这一页的行；total 筛选后全部条数；next 下一页的游标（没有下一页是 null，前端原样带到 after）；
   * stats 统计卡（按筛选后全部结果算，LB-3）。total、stats 都按数据范围算，不含看不到的行。
   */
  public record Page<T>(List<T> items, long total, int size, String next, Map<String, Object> stats) {}
}
