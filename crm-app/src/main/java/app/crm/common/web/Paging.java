package app.crm.common.web;

import app.crm.common.error.BizException;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 列表分页（说明书 35 的 LB-4、LB-5；第 1 批 D3a 起新列表一开始就分页，审批列表的分页另开一批）。
 * <ul>
 *   <li>每页 10 / 20 / 50，默认 10；页码从 1 开始，最多翻到第 {@link #MAX_PAGE} 页（再往后先加筛选）。</li>
 *   <li>快照号 {@code asOf}：第一页时由服务端取"这一刻最大的 id"返回，后面翻页带上它，只查 id ≤ asOf 的行。
 *       边翻边有新行写进来时，后面几页不会因为前面多了行而重复、漏掉（LB-4"翻页不重复不漏"）。</li>
 *   <li>同一时刻按 id 倒序（LB-4"同值时按编号倒序"）。</li>
 * </ul>
 * 后台的列表接口都返回 {@link Page}（机器检查 {@code PagingEndpointsTest}）。
 */
public record Paging(int page, int size, Long asOf) {
  public static final Set<Integer> SIZES = Set.of(10, 20, 50);
  public static final int DEFAULT_SIZE = 10;
  public static final int MAX_PAGE = 10_000;

  /** 从请求参数读；不合法 400 BAD_PAGE（不悄悄改成默认值，前端传错要看得到） */
  public static Paging of(Integer page, Integer size, Long asOf) {
    int p = page == null ? 1 : page;
    int s = size == null ? DEFAULT_SIZE : size;
    if (p < 1 || p > MAX_PAGE) throw new BizException(400, "BAD_PAGE", "页码只能是 1～" + MAX_PAGE);
    if (!SIZES.contains(s)) throw new BizException(400, "BAD_PAGE", "每页只能是 10、20、50 条");
    if (asOf != null && asOf < 0) throw new BizException(400, "BAD_PAGE", "快照号不合法");
    return new Paging(p, s, asOf);
  }

  public int offset() {
    return (page - 1) * size;
  }

  /** 一页结果：items 这一页的行，total 筛选后全部条数，asOf 快照号（后面翻页原样带上），stats 统计卡（按筛选后全部结果算，LB-3） */
  public record Page<T>(List<T> items, long total, int page, int size, long asOf, Map<String, Object> stats) {}
}
