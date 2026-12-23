package app.crm.funds.transfer;

import app.crm.common.audit.Audit;
import app.crm.common.error.BizException;
import app.crm.common.param.SysParams;
import app.crm.restore.api.RestoreGate;
import app.crm.restore.api.RestoreOrphans;
import java.util.Map;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 划转 / 互转开关（R-06-03；第 7 批 B7-2 待办 ③，第七批验收插队 crm-transfer-switch）：后台 设置 › 应急开关 的"划转 / 互转"一行，和出金开关同一套写法
 * （{@link app.crm.funds.withdraw.WithdrawSettings}）：XT-05、要写原因、写高危审计、改完立即生效（{@link TransferService#requireSubmitOpen} 每次提交现读）。
 * <p>值存在 {@code sys_param} 的 {@link TransferService#KEY_ENABLED}：'0' = 关，别的 / 没有这一行按开（和提交时的读法一致）。
 * <p>打开前的拦截（只拦"关 → 开"；关掉、开着再写一次不拦）：恢复数据待确认（{@code restore.pending}）→ 409 RESTORE_PENDING；
 * 还有没了结的恢复后孤儿差异（{@link RestoreOrphans#notDone}，和出金开关同一个口径）→ 409 RESTORE_ORPHANS_OPEN。被拒什么都不写。
 */
@Service
public class TransferSettings {
  private final SysParams params;
  private final Audit audit;
  private final RestoreGate restore;
  private final ObjectProvider<RestoreOrphans> orphans;

  public TransferSettings(SysParams params, Audit audit, RestoreGate restore, ObjectProvider<RestoreOrphans> orphans) {
    this.params = params;
    this.audit = audit;
    this.restore = restore;
    this.orphans = orphans;
  }

  public record Snapshot(boolean enabled) {}

  public Snapshot snapshot() {
    return new Snapshot(!"0".equals(params.get(TransferService.KEY_ENABLED).orElse("1")));
  }

  @Transactional
  public Snapshot update(boolean enabled, String reason, long staffId, String staffName, String ip) {
    String why = reason == null ? "" : reason.strip();
    if (why.isEmpty()) throw new BizException(400, "REASON_REQUIRED", "请填写修改原因");
    if (why.length() > SysParams.MAX_LEN) throw new BizException(400, "REASON_TOO_LONG", "原因最多 " + SysParams.MAX_LEN + " 个字");
    Snapshot before = snapshot();
    if (enabled && !before.enabled()) {
      if (restore.pending()) {
        throw new BizException(409, RestoreGate.CODE, "恢复数据待确认，划转开关打不开：财务核对完、Amos 在服务器上确认后再打开");
      }
      RestoreOrphans o = orphans.getIfAvailable();
      int open = o == null ? 0 : o.notDone().size();
      if (open > 0) {
        throw new BizException(409, "RESTORE_ORPHANS_OPEN", "还有 " + open + " 条恢复后孤儿差异未处理，划转开关打不开",
            Map.of("count", open, "reason", "TRANSFER")); // reason：后台按开关取文案（err.RESTORE_ORPHANS_OPEN_TRANSFER，#167 复审 🟡1）
      }
    }
    params.set(TransferService.KEY_ENABLED, enabled ? "1" : "0", staffId);
    audit.write(new Audit.Entry(Audit.Actor.staff(staffId, staffName), "系统", "sys_param", TransferService.KEY_ENABLED,
        enabled ? "打开划转" : "关闭划转", Map.of("enabled", before.enabled()), Map.of("enabled", enabled), Map.of("reason", why), ip, why, true));
    return new Snapshot(enabled);
  }
}
