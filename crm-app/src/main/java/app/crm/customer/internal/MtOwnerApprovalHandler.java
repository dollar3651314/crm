package app.crm.customer.internal;

import app.crm.approval.api.Approval;
import app.crm.approval.api.ApprovalTypeHandler;
import app.crm.approval.api.Reviewer;
import app.crm.common.error.BizException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/**
 * 账号归属变更审批（MT_OWN，IB-03 审）。锁顺序：审批中心先锁业务单 {@code ib_owner_request}，再锁审批单；
 * 通过后才写归属段（🔴F），驳回/撤回只改申请单状态，不碰现有段。
 * lockSubject 里：客户行 → 闸门行（{@link app.crm.ib.api.ReviewGate#enter}，crm-gap-insert-legacy#3，LockOrder 规则 19）→ 账号（FOR SHARE）。
 * 通过时改归属段（{@code UPDATE account_attr_log … WHERE login = ?} 走普通索引，锁这个账号的段和前后的间隙，再插新段）：不排队时和顶级 IB 申请通过
 * （锁客户全部账号的段、再各自插新段）在登录号交错时 1213 死锁（GateFirstDbTest ③ 改前实跑）。闸门是全局一行，归属变更和 IB 申请等一起串行——频率低，可以接受。
 */
@Component
public class MtOwnerApprovalHandler implements ApprovalTypeHandler {
  private final JdbcTemplate jdbc;
  private final IbPromoService service;
  private final app.crm.ib.api.ReviewGate gate;

  public MtOwnerApprovalHandler(JdbcTemplate jdbc, IbPromoService service, app.crm.ib.api.ReviewGate gate) {
    this.jdbc = jdbc;
    this.service = service;
    this.gate = gate;
  }

  @Override
  public String type() {
    return IbPromoService.OWNER_TYPE;
  }

  @Override
  public Object lockSubject(Approval a) {
    // 规则 15 #29（crm-rule15-legacy#1）：以前先普通读申请单、账号定了快照，锁上客户行后读的都是旧数据。现在只用审批单上不会变的东西：
    // 申请单号（ref）、payload 里的登录号、目标 IB、发起时账号的主人（customerId）。事务第一句就锁这位客户（客户行在审批单之前），
    // 再加锁读账号核对主人没变（账号层在客户行之后、审批单之前）；变了 409，请驳回后重新发起。申请单状态不在这里读：
    // 通过 / 驳回 / 撤回都按"还在待审"条件改（IbPromoService.applyOwner / finishRequest），改不到 = 已被处理
    // #194 审查 🟡1：核对不过只记下来、不在这里抛——lockSubject 领取、通过、驳回都调，在这里抛会让驳回 / 撤回也走不下去、单子卡死。
    // 只有通过（onApproved）才按记下的原因拒绝；驳回、撤回照常结束申请单
    var p = JSON.readTree(a.payloadJson() == null ? "{}" : a.payloadJson());
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("id", Long.parseLong(a.refId()));
    if (p.path("login").isMissingNode() || p.path("customerId").isMissingNode()) {
      m.put("refuse", new BizException(409, "STATE_CHANGED", "这张归属申请缺少发起时的账号信息，请驳回后重新发起"));
      return m;
    }
    long login = p.path("login").asLong();
    Long customerId = p.path("customerId").isNull() ? null : p.path("customerId").asLong();
    if (customerId != null) {
      List<String> st = jdbc.query("SELECT c.status FROM customer c WHERE c.id=? FOR UPDATE OF c", (rs, i) -> rs.getString(1), customerId);
      if (!st.isEmpty()) app.crm.customer.api.CustomerLocks.registerHeld(customerId, st.get(0));
    }
    // crm-gap-insert-legacy#3（规则 19）：通过时改归属段会锁间隙再插新段，先拿闸门行排队（驳回 / 撤回不碰归属段，也一起排，lockSubject 三种都调）
    gate.enter();
    List<Long[]> acct = jdbc.query("SELECT m.login, m.customer_id FROM mt_account m WHERE m.login=? FOR SHARE OF m",
        (rs, i) -> new Long[] {rs.getLong(1), rs.getObject(2, Long.class)}, login);
    m.put("login", login);
    m.put("ibId", p.path("ibId").asLong());
    if (acct.isEmpty()) {
      m.put("refuse", new BizException(404, "ACCOUNT_NOT_FOUND", "交易账号不存在"));
    } else if (!java.util.Objects.equals(acct.get(0)[1], customerId)) {
      m.put("refuse", new BizException(409, "STATE_CHANGED", "这个账号的主人在申请之后变了，请驳回后重新发起"));
    }
    return m;
  }

  private static final JsonMapper JSON = JsonMapper.builder().build();

  /** 涉及的客户 = 这个 MT5 账号的主人（customer_id，不是登录号；🔴F）。账号还没落快照（没有主人）时为空 */
  @Override
  public List<Long> involvedCustomers(Approval a) {
    // 发起时账号的主人（payload，建单写死）；审批时 lockSubject 加锁核对主人没变，变了 409，所以能审下去的单这就是当前主人。
    // 不再普通读申请单和账号（规则 15 #29）
    var c = JSON.readTree(a.payloadJson() == null ? "{}" : a.payloadJson()).path("customerId");
    return c.isMissingNode() || c.isNull() ? List.of() : List.of(c.asLong());
  }

  @Override
  public void onApproved(Approval a, Reviewer by, Object subject) {
    @SuppressWarnings("unchecked") Map<String, Object> r = (Map<String, Object>) subject;
    // 锁住时核对不过（缺 payload、账号没了、主人变了）：通过时才拒绝，单子留在审核中，可以驳回 / 撤回（#194 审查 🟡1）
    if (r.get("refuse") instanceof BizException e) throw e;
    // 申请单状态由 applyOwner 按"还在待审"条件改，改不到回 409 REQUEST_STATE
    service.applyOwner((Long) r.get("id"), (Long) r.get("login"), (Long) r.get("ibId"));
  }

  @Override
  public void onRejected(Approval a, Reviewer by, String reason, Object subject) {
    service.finishRequest(Long.parseLong(a.refId()), "REJECTED");
  }

  @Override
  public void onWithdrawn(Approval a) {
    service.finishRequest(Long.parseLong(a.refId()), "WITHDRAWN");
  }

  @Override
  public boolean notifiesOwnResult() {
    return false;
  }
}
