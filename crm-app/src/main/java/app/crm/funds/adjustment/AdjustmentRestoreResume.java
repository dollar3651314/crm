package app.crm.funds.adjustment;

import app.crm.funds.api.FundTx;
import app.crm.funds.api.FundTxService;
import app.crm.restore.api.RestoreOrphans;
import app.crm.restore.api.RestoreResume;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;

/**
 * 恢复确认后执行的两组调账（第 7 批 B7-4；R-43-05 ①②）：{@link Orphan} 了结孤儿差异的（B7-5 的 {@link RestoreOrphans#adjustmentsToRun} 给 id，order 10）、
 * {@link Others} 其他"已通过·等执行"的（按审批通过时间，order 20）。执行都走 {@link AdjustmentService#executeWaiting}。
 */
final class AdjustmentRestoreResume {
  private AdjustmentRestoreResume() {}

  static RestoreResume.Result result(AdjustmentService.Executed e) {
    return switch (e) {
      case DONE -> RestoreResume.Result.DONE;
      case FAILED_AVAILABLE -> RestoreResume.Result.FAILED;
      case SKIPPED -> RestoreResume.Result.SKIPPED;
    };
  }

  static List<RestoreResume.Item> items(FundTxService funds, List<Long> ids) {
    List<RestoreResume.Item> out = new ArrayList<>();
    for (Long id : ids) {
      FundTx f = funds.byId(id);
      if (f != null && f.status() == app.crm.funds.api.FundTxStatus.APPROVED_WAITING) out.add(new RestoreResume.Item(id, f.txNo(), f.amount()));
    }
    return out;
  }

  /** ① 了结孤儿差异的调账（单独一组、最先执行） */
  @Component
  static class Orphan implements RestoreResume {
    private final AdjustmentService adjustments;
    private final FundTxService funds;
    private final RestoreOrphans orphans;

    Orphan(@Lazy AdjustmentService adjustments, FundTxService funds, RestoreOrphans orphans) {
      this.adjustments = adjustments;
      this.funds = funds;
      this.orphans = orphans;
    }

    @Override
    public int order() {
      return 10;
    }

    @Override
    public String group() {
      return ORPHAN_ADJUST;
    }

    @Override
    public String label() {
      return "了结孤儿差异的调账";
    }

    @Override
    public List<Item> waiting() {
      return items(funds, orphans.adjustmentsToRun());
    }

    @Override
    public Result run(long id) {
      return result(adjustments.executeWaiting(id));
    }

    @Override
    public List<String> blockers() {
      // B7-5 接线：unsettled() 是差异 id（既没了结、也没挂"已通过·等执行"调账的）；到恢复核对页"恢复后孤儿差异"块或对账差异页处理
      return orphans.unsettled().stream().map(n -> "孤儿差异 #" + n + "（没了结、也没挂已通过·等执行的调账）").toList();
    }
  }

  /** ② 其他"已通过·等执行"的调账，按审批通过时间 */
  @Component
  static class Others implements RestoreResume {
    private final AdjustmentService adjustments;
    private final FundTxService funds;
    private final RestoreOrphans orphans;

    Others(@Lazy AdjustmentService adjustments, FundTxService funds, RestoreOrphans orphans) {
      this.adjustments = adjustments;
      this.funds = funds;
      this.orphans = orphans;
    }

    @Override
    public int order() {
      return 20;
    }

    @Override
    public String group() {
      return ADJUST;
    }

    @Override
    public String label() {
      return "其他已通过·等执行的调账";
    }

    @Override
    public List<Item> waiting() {
      return items(funds, adjustments.waitingForRestore(new HashSet<>(orphans.adjustmentsToRun())));
    }

    @Override
    public Result run(long id) {
      return result(adjustments.executeWaiting(id));
    }
  }
}
