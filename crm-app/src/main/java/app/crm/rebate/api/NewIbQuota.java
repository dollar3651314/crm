package app.crm.rebate.api;

import app.crm.common.time.EffectiveTime.Stamp;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

/**
 * 新 IB 的方案和链路额度 v1（第 5 批 B5-6 IB 申请；说明书 R-07-09～R-07-11、7.7；技术方案 3.11、6.6a）。
 * IB 申请（ib 模块）只经这里读方案上限、链的现值，和在"通过"的同一事务里写新 IB 的方案绑定段、以新 IB 为链底的链路额度 v1。
 *
 * <p>额度的形状：一行一个格子，{@code values} 按层（顶级 → 新 IB）每人一个；整行都是 null = 这一格没填（同 B5-1"整行留空 = 没填"）。
 *
 * <p>锁：{@link #lock} 是「版本」层的加锁读（方案行 → 方案版本 → 方案绑定段，层内同 B5-1 的 ReviewRepo），在审批处理器的 lockSubject 里、
 * 锁过客户行和 IB 节点之后调；{@link #activate} 只写、不再加锁读，只用 {@link Locked} 里的东西（LockOrder 规则 8）。
 */
public interface NewIbQuota {
  /** 一个格子：用户组 × 产品组，或 用户组 × 单个产品（另一个是空串） */
  record Cell(String group, String symbolGroup, String symbol) {
    public Cell {
      group = group == null ? "" : group.strip();
      symbolGroup = symbolGroup == null ? "" : symbolGroup.strip();
      symbol = symbol == null ? "" : symbol.strip();
    }

    /** 页面、JSON 里的键：用户组|产品组|产品 */
    public String key() {
      return group + "|" + symbolGroup + "|" + symbol;
    }

    public String label() {
      return group + " × " + (symbol.isEmpty() ? symbolGroup : symbol);
    }
  }

  /** 一行：格子、上限（读的时候填；交给 {@link #check} 时可以是 null）、每层一个额度（顶级 → 新 IB；整行 null = 没填） */
  record Row(Cell cell, BigDecimal cap, List<BigDecimal> values) {}

  /** 预填：方案、链上已有的人（顶级 → 所选上级，不含新 IB）、每格一行（上面的人 = 所选上级那条链的现值，新 IB = 0.00） */
  record Draft(long planId, String planName, List<Long> members, List<Row> rows) {}

  /** 能选的方案（有生效版本的） */
  record PlanOption(long id, String name) {}

  /** 预填（普通读）：有上级 → 用上级生效中的方案绑定段的方案、上级那条链的现值；没有上级（成为顶级）→ 用 planId。上级没有方案 → 400 PARENT_NO_PLAN */
  Draft prefill(Long parentIbId, Long planId, List<Long> members);

  /** 有生效版本的方案（成为顶级时选） */
  List<PlanOption> activePlans();

  /** 这个 IB 生效中的方案绑定段的方案；没有返回 null（普通读） */
  Long planOf(long ibId);

  /** 方案名；没有返回 null */
  String planName(long planId);

  /**
   * 校验一份额度（发起、审核人保存时；普通读上限）：格子只能是方案里有的、每行 layers 个值、要么整行都填要么整行不填、两位小数、每格合计 ≤ 上限。
   * 不过 → 400（超额 OVER_CAP，extra 带 cell、sum、cap）。返回规范化后的行（按方案格子的顺序，没给的格子补成整行 null）。
   */
  List<Row> check(long planId, int layers, List<Row> rows);

  /** 审批事务里锁住时读到的：方案、上级生效中的方案（成为顶级时为 null）、方案生效版本的上限（没有生效版本为空） */
  record Locked(long planId, Long parentPlanId, Map<Cell, BigDecimal> caps) {}

  /** 「版本」层加锁读（lockSubject 里调）：方案行 → 方案生效版本 → 上级生效中的方案绑定段 */
  Locked lock(long planId, Long parentIbId);

  /**
   * 通过时（同一事务、同一生效时刻 e）：按锁住时的上限再校验一次（超了 / 格子不在方案里 → 409 CAP_CHANGED"上限已变，请重填"），
   * 写新 IB 的方案绑定段（自 e 起）和以新 IB 为链底的链路额度 v1（人员快照 members = 顶级 → 新 IB）。
   */
  void activate(Locked l, long newIbId, List<Long> members, List<Row> rows, String source, long by, Stamp e);
}
