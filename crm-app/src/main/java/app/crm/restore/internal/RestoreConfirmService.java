package app.crm.restore.internal;

import app.crm.common.audit.Audit;
import app.crm.common.error.BizException;
import app.crm.common.outbound.OutboundGate;
import app.crm.common.time.ClockConfig;
import app.crm.restore.api.RestoreConfirmOps;
import app.crm.restore.api.RestoreResume;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/**
 * {@code crm restore-confirm} 的预览和确认（第 7 批 B7-4；R-43-04，技术方案 8.7 续"确认前的清单"）。
 * <ul>
 *   <li>挡确认：各组 {@link RestoreResume#blockers}（出金还在待财务确认、核对页没核完；孤儿差异没满足放行条件——B7-5；互转待发本版不自动发）→ 拒绝并列单号；</li>
 *   <li>清单：各组按 {@link RestoreResume#order} 列笔数、总金额、全部单号，最后合计；摘要 = 清单的 SHA-256（预览给出，确认时带回来比，清单变了要重新预览）；</li>
 *   <li>确认：输入笔数对上 → 同一事务里条件更新清 pending（{@code WHERE pending = 1}，两个终端同时确认只一个成功）、写 confirmed_at、审计（高危）、记一行；
 *       对不上 → 什么都不改，只记一行。确认后由 {@link RestoreResumeJob} 每分钟按顺序执行。</li>
 * </ul>
 */
@Service
class RestoreConfirmService implements RestoreConfirmOps {
  static final JsonMapper JSON = JsonMapper.builder().build();
  private final RestoreStateRepo repo;
  private final TransactionTemplate tx;
  private final Clock clock;
  private final Audit audit;
  private final List<RestoreResume> groups;
  private final RestoreResumeJob job;
  private final OutboundGate outbound;
  private final org.springframework.beans.factory.ObjectProvider<app.crm.restore.api.RestoreOrphans> orphans;

  RestoreConfirmService(RestoreStateRepo repo, TransactionTemplate tx, Clock clock, Audit audit, List<RestoreResume> groups, RestoreResumeJob job,
      org.springframework.beans.factory.ObjectProvider<OutboundGate> outbound,
      org.springframework.beans.factory.ObjectProvider<app.crm.restore.api.RestoreOrphans> orphans) {
    this.orphans = orphans;
    // 平时没有 OutboundGate 这个 Bean（照常发 = SEND），只有 verify profile 注册只记录的那个
    this.outbound = outbound.getIfAvailable(() -> OutboundGate.SEND);
    this.repo = repo;
    this.tx = tx;
    this.clock = clock;
    this.audit = audit;
    this.groups = groups.stream().sorted(Comparator.comparingInt(RestoreResume::order)).toList();
    this.job = job;
  }

  /** 一份清单：各组 + 合计 + 摘要 */
  record Listing(List<Map<String, Object>> groups, int total, BigDecimal amount, String digest) {
    Map<String, Object> view() {
      Map<String, Object> out = new LinkedHashMap<>();
      out.put("groups", groups);
      out.put("totalCount", total);
      out.put("totalAmount", amount.setScale(2).toPlainString());
      out.put("digest", digest);
      return out;
    }
  }

  /** 挡确认的单号（各组的 blockers 合起来） */
  List<String> blockers() {
    List<String> out = new ArrayList<>();
    for (RestoreResume g : groups) out.addAll(g.blockers());
    return out;
  }

  /** 按执行顺序列清单（只读） */
  Listing listing() {
    List<Map<String, Object>> out = new ArrayList<>();
    int total = 0;
    BigDecimal sum = BigDecimal.ZERO;
    for (RestoreResume g : groups) {
      List<RestoreResume.Item> items = g.waiting();
      BigDecimal amount = items.stream().map(RestoreResume.Item::amount).reduce(BigDecimal.ZERO, BigDecimal::add);
      Map<String, Object> m = new LinkedHashMap<>();
      m.put("group", g.group());
      m.put("label", g.label());
      m.put("count", items.size());
      m.put("amount", amount.setScale(2).toPlainString());
      m.put("nos", items.stream().map(RestoreResume.Item::no).toList());
      // #159 审查 🟡3：暂时不执行的（挂起中的再发出金）单列，不计入合计；也进摘要（挂起状态变了要重新预览）
      List<RestoreResume.Item> held = g.held();
      m.put("heldCount", held.size());
      m.put("heldAmount", held.stream().map(RestoreResume.Item::amount).reduce(BigDecimal.ZERO, BigDecimal::add).setScale(2).toPlainString());
      m.put("heldNos", held.stream().map(RestoreResume.Item::no).toList());
      out.add(m);
      total += items.size();
      sum = sum.add(amount);
    }
    return new Listing(out, total, sum, sha256(JSON.writeValueAsString(out)));
  }

  @Override
  public Map<String, Object> preview(String operator, String actorName, Map<String, String> identity) {
    requireNotVerifyOnly("PREVIEW", operator, actorName, identity, null);
    requirePending("PREVIEW", operator, actorName, identity, null);
    requireNoBlockers("PREVIEW", operator, actorName, identity, null);
    Listing l = listing();
    Map<String, Object> view = l.view();
    // B7-5 接线：清单第一行"孤儿差异：共 x 条、已了结 x 条、挂等执行调账 x 条"（只给人看，不进摘要：孤儿调账那一组的单号已经在摘要里）
    app.crm.restore.api.RestoreOrphans o = orphans.getIfAvailable();
    if (o != null) {
      app.crm.restore.api.RestoreOrphans.Summary sm = o.summary();
      view.put("orphans", Map.of("total", sm.total(), "done", sm.done(), "waitingAdjustment", sm.waitingAdjustment(), "unsettled", sm.unsettled()));
    }
    log("PREVIEW", "LISTED", view, l.digest(), null, l.total(), operator, actorName, identity);
    return view;
  }

  @Override
  public Map<String, Object> confirm(String operator, String actorName, Map<String, String> identity, String digest, Integer inputCount) {
    requireNotVerifyOnly("CONFIRM", operator, actorName, identity, inputCount);
    requirePending("CONFIRM", operator, actorName, identity, inputCount);
    requireNoBlockers("CONFIRM", operator, actorName, identity, inputCount);
    Listing l = listing();
    if (digest == null || !digest.equals(l.digest())) {
      log("CONFIRM", "LIST_CHANGED", l.view(), l.digest(), inputCount, l.total(), operator, actorName, identity);
      throw new BizException(409, "RESTORE_LIST_CHANGED", "清单和预览时不一样了（有单子刚变），什么都没执行；请重新执行 crm restore-confirm 看新清单");
    }
    if (inputCount == null || inputCount != l.total()) {
      log("CONFIRM", "COUNT_MISMATCH", l.view(), l.digest(), inputCount, l.total(), operator, actorName, identity);
      throw new BizException(409, "RESTORE_COUNT_MISMATCH", "输入的笔数和清单总笔数对不上，什么都没执行；restore.pending 仍为真");
    }
    LocalDateTime now = ClockConfig.utc(clock);
    Boolean ok = tx.execute(s -> {
      // 事务第一句就是条件更新：两个终端同时确认，只有一个改得到这一行
      if (!repo.confirm(now)) return false;
      log("CONFIRM", "CONFIRMED", l.view(), l.digest(), inputCount, l.total(), operator, actorName, identity);
      Map<String, Object> after = new LinkedHashMap<>(l.view());
      after.put("pending", false);
      after.put("inputCount", inputCount);
      Map<String, Object> extra = new LinkedHashMap<>(identity);
      extra.put("command", "restore-confirm");
      audit.write(new Audit.Entry(new Audit.Actor(Audit.ActorType.SERVER_CMD, null, actorName), "系统", "restore_state", "1", "恢复数据确认",
          Map.of("pending", true), after, extra, null, "输入总笔数 " + inputCount, true));
      return true;
    });
    if (!Boolean.TRUE.equals(ok)) {
      log("CONFIRM", "NOT_PENDING", null, l.digest(), inputCount, l.total(), operator, actorName, identity);
      throw new BizException(409, "RESTORE_NOT_PENDING", "已经确认过了（或不在恢复数据待确认状态），这次什么都没执行");
    }
    Map<String, Object> out = l.view();
    out.put("confirmedAt", now.toString());
    return out;
  }

  @Override
  public Map<String, Map<RestoreResume.Result, Integer>> resumeRound() {
    return job.runOnce();
  }

  private void requirePending(String kind, String operator, String actorName, Map<String, String> identity, Integer input) {
    boolean pending = repo.read().map(app.crm.restore.api.RestoreGate.State::pending).orElse(false);
    if (pending) return;
    log(kind, "NOT_PENDING", null, null, input, null, operator, actorName, identity);
    throw new BizException(409, "RESTORE_NOT_PENDING", "现在不在恢复数据待确认状态（没恢复过，或已经确认过了）");
  }

  /**
   * #159 审查 🟡2：演练模式（verify profile，{@code crm restore --verify-only} 起的 crm-app）只校验、不外发，不许确认。
   * 宿主机脚本已按 {@code .verify-only} 拒一次，这里是 Java 侧第二道（不信宿主机那一道一定在）。
   */
  private void requireNotVerifyOnly(String kind, String operator, String actorName, Map<String, String> identity, Integer input) {
    if (!outbound.recordOnly()) return;
    log(kind, "VERIFY_ONLY", null, null, input, null, operator, actorName, identity);
    throw new BizException(409, "RESTORE_VERIFY_ONLY", "演练模式（只校验、不外发）不能确认恢复数据；restore.pending 仍为真");
  }

  private void requireNoBlockers(String kind, String operator, String actorName, Map<String, String> identity, Integer input) {
    List<String> b = blockers();
    if (b.isEmpty()) return;
    log(kind, "BLOCKED", Map.of("blockers", b), null, input, null, operator, actorName, identity);
    throw new BizException(409, "RESTORE_BLOCKED", "还有 " + b.size() + " 张单没核完（或不能自动处理），不能确认：" + String.join("、", b),
        Map.<String, Object>of("blockers", b));
  }

  private void log(String kind, String result, Map<String, ?> summary, String digest, Integer input, Integer total, String operator, String actorName,
      Map<String, String> identity) {
    repo.insertConfirmLog(kind, result, summary == null ? null : JSON.writeValueAsString(summary), digest, input, total, operator, actorName,
        identity == null ? null : JSON.writeValueAsString(identity), ClockConfig.utc(clock));
  }

  static String sha256(String s) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }
}
