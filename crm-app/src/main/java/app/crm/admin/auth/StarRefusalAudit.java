package app.crm.admin.auth;

import app.crm.admin.api.AdminContext;
import app.crm.common.audit.Audit;
import app.crm.common.audit.Audit.Actor;
import app.crm.common.audit.Audit.Entry;
import app.crm.common.error.BizException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.core.Ordered;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerExceptionResolver;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.web.servlet.ModelAndView;

/**
 * 绕过页面发的 ★ 请求被拒时记一条"越权·★"审计（Amos 2026-12-11）。页面上这些操作本来就是灰的（★ 角色、★ 权限点、超管行只有超管能动），
 * 被拒说明有人直接调接口——记下是谁、哪个接口、要的是哪些 ★ 权限点、结果，<b>不发邮件</b>。
 *
 * <p>哪些算 ★ 被拒：{@link #STAR_CODES} 里的 403 错误码。生产代码里每个 403 错误码要么在这里、要么在 StarRefusalAuditTest 的"不算 ★"名单里，
 * ★ 码也只能用 403 抛（机器检查：用 JDK 自带的 Java 解析器读全部生产代码，新加的 403 不归类就红）。
 *
 * <p>不让它被用来刷审计：同一个人、同一个接口、同一个结果 {@link #WINDOW} 内只记一条，期间再被拒的只计数，并记下被拒的对象编号（去重，最多
 * {@link #MAX_TARGETS} 个）。按"人 + 接口 + 结果"分开算（PR #20 审查 🟡2）：先随便被拒一次，占不住别的接口、别的结果的名额。
 * 计下的次数不会丢：同一组下一次被拒时写进那一条；一直没再被拒的，由定时任务在窗口过后补记一条（{@link #flushExpired()}，默认每 30 秒看一次，所以补记在上一条之后一分钟到一分半出现），
 * 进程正常停下时把还没写的全部补记（{@link #flushAll()}）。计数只在这一个进程里（和 PerStaffGate 一样；crm-app 是单实例），进程被强杀时最多丢约一分半的计数。
 *
 * <p>被拒这条路上别的什么都不变：在 Spring 统一错误处理之前看一眼异常、记审计（另起事务，业务事务这时已经整个回滚），返回 null 交回原来的错误处理，
 * 响应（403 + 错误码 + 文案）和以前一字不差；记审计本身出错只记日志，不影响响应。
 */
@Component
class StarRefusalAudit implements HandlerExceptionResolver, Ordered, DisposableBean {
  private static final Logger log = LoggerFactory.getLogger(StarRefusalAudit.class);
  /** 算 ★ 被拒的 403 错误码：★ 角色只有超管能分给员工、★ 权限点只有超管能分给角色、★ 角色的数据范围只有超管能改、超管（拥有全部 ★）的事只有超管能做 */
  static final Set<String> STAR_CODES = Set.of(StaffService.HIGH_RISK_ROLE, "HIGH_RISK_PERM", "HIGH_RISK_SCOPE", "SUPER_ADMIN_ONLY");
  static final String ACTION = "越权·★";
  /** 同一个人、同一个接口、同一个结果多久最多记一条 */
  static final Duration WINDOW = Duration.ofMinutes(1);
  /** 一条里最多列几个"没单独记的那几次的对象编号" */
  static final int MAX_TARGETS = 10;

  /** 限额按这三样分开算 */
  record Key(long staffId, String api, String result) {}

  /** 一组的状态：这一窗口从什么时候开始、之后没单独记的次数和对象编号；补记时用最后一次的经办人和 IP */
  static final class Pending {
    final long since;
    long count;
    final Set<String> targets = new LinkedHashSet<>();
    Actor actor;
    String ip;

    Pending(long since, Actor actor, String ip) {
      this.since = since;
      this.actor = actor;
      this.ip = ip;
    }
  }

  private final Audit audit;
  private final Clock clock;
  private final Map<Key, Pending> last = new ConcurrentHashMap<>();

  StarRefusalAudit(Audit audit, Clock clock) {
    this.audit = audit;
    this.clock = clock;
  }

  @Override
  public int getOrder() {
    return Ordered.HIGHEST_PRECEDENCE;
  }

  @Override
  public ModelAndView resolveException(HttpServletRequest req, HttpServletResponse res, Object handler, Exception ex) {
    if (ex instanceof BizException b && b.status() == 403 && STAR_CODES.contains(b.code()) && req.getAttribute(AdminContext.ATTR) instanceof AdminContext ctx) {
      try {
        record(ctx, req, b);
      } catch (RuntimeException e) {
        log.warn("记\"越权·★\"审计失败：{}", e.getClass().getName());
      }
    }
    return null;
  }

  private void record(AdminContext ctx, HttpServletRequest req, BizException b) {
    long now = clock.millis();
    String api = AdminInterceptor.api(req);
    Object vars = req.getAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE);
    String objectId = vars instanceof Map<?, ?> m && m.get("id") != null ? String.valueOf(m.get("id")) : null;
    Actor actor = ctx.testAdmin() ? new Actor(Audit.ActorType.TEST_ADMIN, null, TestAdmin.NAME) : Actor.staff(ctx.staffId(), ctx.name());
    Key key = new Key(ctx.staffId(), api, b.code());
    Pending[] before = {null};
    boolean[] write = {false};
    last.compute(key, (k, v) -> {
      if (v != null && now - v.since < WINDOW.toMillis()) {
        v.count++;
        if (objectId != null && objectId.length() <= 20 && v.targets.size() < MAX_TARGETS) v.targets.add(objectId);
        v.actor = actor;
        v.ip = ctx.ip();
        return v;
      }
      before[0] = v;
      write[0] = true;
      return new Pending(now, actor, ctx.ip());
    });
    if (!write[0]) return;
    Map<String, Object> extra = new LinkedHashMap<>();
    extra.put("api", api);
    // 结果写错误码（不叫 code：Audit.SENSITIVE 里有 code，会被打码成"已改"）；页面按 auditLabels.json 的 *.result 翻成"已拒绝：★ 角色只有超管能分"这类话
    extra.put("result", b.code());
    Object perms = b.extra().get("perms");
    if (perms != null) extra.put("perms", perms);
    addSkipped(extra, before[0]);
    String objectType = objectId == null ? null : api.contains("/api/admin/roles/") ? "role" : api.contains("/api/admin/staff/") ? "staff" : null;
    audit.writeAlone(new Entry(actor, AdminAuthService.CATEGORY, objectType, objectId, ACTION, null, null, extra, ctx.ip(), null, true));
  }

  private static void addSkipped(Map<String, Object> extra, Pending p) {
    if (p == null || p.count == 0) return;
    extra.put("notRecordedBefore", p.count);
    if (!p.targets.isEmpty()) extra.put("notRecordedTargets", List.copyOf(p.targets));
  }

  /** 定时补记：窗口已过、还有没写的次数的组补记一条（写完这组就清掉）；窗口已过、没有没写的次数的组直接清掉 */
  @Scheduled(fixedDelayString = "${crm.admin.star-audit-flush-ms:30000}", initialDelayString = "${crm.admin.star-audit-flush-ms:30000}")
  void flushExpired() {
    flush(false);
  }

  /** 进程正常停下时：还没写的次数全部补记 */
  void flushAll() {
    flush(true);
  }

  @Override
  public void destroy() {
    flushAll();
  }

  private void flush(boolean all) {
    long now = clock.millis();
    List<Map.Entry<Key, Pending>> due = new ArrayList<>();
    for (Key k : List.copyOf(last.keySet())) {
      last.computeIfPresent(k, (kk, v) -> {
        if (!all && now - v.since < WINDOW.toMillis()) return v;
        if (v.count > 0) due.add(Map.entry(kk, v));
        return null;
      });
    }
    for (Map.Entry<Key, Pending> e : due) {
      try {
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("api", e.getKey().api());
        extra.put("result", e.getKey().result());
        addSkipped(extra, e.getValue());
        audit.writeAlone(new Entry(e.getValue().actor, AdminAuthService.CATEGORY, null, null, ACTION, null, null, extra, e.getValue().ip, null, true));
      } catch (RuntimeException ex) {
        log.warn("补记\"越权·★\"审计失败：{}", ex.getClass().getName());
      }
    }
  }
}
