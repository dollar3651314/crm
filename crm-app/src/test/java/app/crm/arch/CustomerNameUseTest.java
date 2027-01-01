package app.crm.arch;

import static org.assertj.core.api.Assertions.assertThat;

import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 机器检查（crm-sysparam-fix#1 第 3 项，回归 R4）：客户姓名 {@code Customers.Customer#name()} 可能是空的（门户注册不收姓名），
 * 直接拼进审批摘要、通知、审计名会变成 "null · +10.00"、"客户 undefined"。拼文字一律用 {@code auditName()}（姓名空时客户号）。
 * <p>现在还在用 {@code name()} 的地方逐个按调用点登记在 {@link #SITES}（调用方完整签名 → 目标），并写明为什么可以：
 * 原样回给前端的字段（前端按"姓名 || 客户号"显示）、交给 {@code MaskedName.of}（自己处理空）、已经判过空。
 * 新代码要拼文字就用 {@code auditName()}，不往 {@link #SITES} 里加；登记的地方代码改掉了，这里会报"一处都没匹配到"，把那一行删掉。
 * <p>看得到：直接调用、方法引用（{@code Customer::name}）、lambda 和内部类里的调用（按调用方签名区分）。看不到：反射、先拷进别的变量 / 记录再拼。
 */
class CustomerNameUseTest {
  static final String CUSTOMER = "app.crm.customer.api.Customers$Customer";

  /** 登记的调用点 → 为什么可以用原始姓名 */
  static final Map<String, String> SITES = sites();

  private static Map<String, String> sites() {
    Map<String, String> m = new TreeMap<>();
    m.put("app.crm.identity.internal.PortalAuthService.profile(long) -> app.crm.customer.api.Customers$Customer.name()",
        "门户「我的资料」原样回姓名字段；推荐人走 MaskedName.of（空时用邮箱打码）");
    m.put("app.crm.payment.deposit.TopUpCallbackService.customerRow(long) -> app.crm.customer.api.Customers$Customer.name()",
        "原样抄进 CustomerRow 记录（字段，不拼文字）");
    m.put("app.crm.funds.withdraw.WithdrawalPayoutService.payload(app.crm.customer.api.Customers$Customer, java.lang.String, java.lang.String, java.math.BigDecimal) -> app.crm.customer.api.Customers$Customer.name()",
        "审批单附带 JSON 的 customerName 字段（前端按「客户号 · 姓名」、姓名空不显示）");
    m.put("app.crm.funds.adjustment.AdjustmentService.detail(long, app.crm.admin.api.AdminContext) -> app.crm.customer.api.Customers$Customer.name()",
        "调账详情接口的 customerName 字段（前端同上）");
    m.put("app.crm.rebate.internal.CommissionWithdrawalService.payload(app.crm.customer.api.Customers$Customer, long, java.math.BigDecimal, java.time.LocalDateTime) -> app.crm.customer.api.Customers$Customer.name()",
        "提佣审批单附带 JSON 的 customerName 字段");
    m.put("app.crm.ib.internal.IbApplyService.detail(app.crm.admin.api.AdminContext, java.lang.String) -> app.crm.customer.api.Customers$Customer.name()",
        "IB 申请详情的 name 字段，已判空（空时回空串）");
    m.put("app.crm.ib.internal.IbApplyService.preview(app.crm.admin.api.AdminContext, long, java.lang.String, java.lang.Long) -> app.crm.customer.api.Customers$Customer.name()",
        "升级预览的 name 字段，已判空（空时回空串）");
    m.put("app.crm.ib.internal.IbApplyService.summary(app.crm.customer.api.Customers$Customer) -> app.crm.customer.api.Customers$Customer.name()",
        "审批摘要「客户 KH-… 姓名 升级为 IB」：已判空，姓名空时只写客户号");
    m.put("app.crm.ib.internal.IbMoveNotices.on(app.crm.ib.internal.IbMoveNotices$Effective) -> app.crm.customer.api.Customers$Customer.name()",
        "交给 MaskedName.of（姓名空时用邮箱打码）");
    m.put("app.crm.ib.internal.IbApplyNotices.approvedInTx(app.crm.customer.api.Customers$Customer, java.lang.Long, app.crm.ib.internal.IbApplyNotices$Approved) -> app.crm.customer.api.Customers$Customer.name()",
        "交给 MaskedName.of");
    m.put("app.crm.kyc.internal.KycService.markApproved(app.crm.kyc.internal.KycService$ReviewLock, long, java.lang.String, boolean) -> app.crm.customer.api.Customers$Customer.name()",
        "交给 MaskedName.of");
    m.put("app.crm.tradeacct.internal.TradeNotices.notifyIb(long) -> app.crm.customer.api.Customers$Customer.name()",
        "交给 MaskedName.of");
    return m;
  }

  static List<String> problems(Iterable<JavaClass> classes, Map<String, String> sites) {
    List<String> out = new ArrayList<>();
    Map<String, Integer> hits = new TreeMap<>();
    for (String s : sites.keySet()) hits.put(s, 0);
    for (JavaClass c : classes) {
      if (c.getName().startsWith(CUSTOMER)) continue; // 记录自己（auditName 里读字段）
      for (CallSites.Access a : CallSites.accesses(c)) {
        if (!a.owner().getName().equals(CUSTOMER) || !a.name().equals("name")) continue;
        if (hits.containsKey(a.site())) {
          hits.merge(a.site(), 1, Integer::sum);
          continue;
        }
        out.add(CallSites.top(c) + "：" + a.form() + " Customer.name()（在 " + a.origin().getFullName() + "）——姓名可能是空的，拼文字用 auditName()（姓名空时客户号）");
      }
    }
    hits.forEach((s, n) -> {
      if (n == 0) out.add("登记的调用点 " + s + " 一处都没匹配到（代码改了就把这一行删掉）");
    });
    return out;
  }

  @Test
  @DisplayName("生产代码里 Customer.name() 只在登记过的调用点用（原样回前端、MaskedName、判过空）；拼审批摘要 / 通知 / 审计名用 auditName()")
  void 生产代码() {
    var prod = new ClassFileImporter().importPackages("app.crm").stream()
        .filter(c -> c.getSource().map(s -> s.getUri().toString().contains("/target/classes/")).orElse(false)).toList();
    assertThat(problems(prod, SITES)).isEmpty();
  }

  @Test
  @DisplayName("反例：拼文字的直接调用、方法引用 Customer::name 都红；用 auditName() 的不报；登记了却没匹配到的调用点也红")
  void 反例() {
    var fx = new ClassFileImporter().importPackages("archfixture.customername");
    List<String> p = problems(fx, Map.of());
    assertThat(p).hasSize(2);
    assertThat(p).anySatisfy(x -> assertThat(x).startsWith("archfixture.customername.BadConcat：调用 Customer.name()"));
    assertThat(p).anySatisfy(x -> assertThat(x).startsWith("archfixture.customername.BadMethodRef：方法引用 Customer.name()"));
    assertThat(p).noneMatch(x -> x.contains("GoodAuditName"));
    List<String> stale = problems(fx, Map.of("archfixture.customername.GoodAuditName.summary(app.crm.customer.api.Customers$Customer) -> x", "试试"));
    assertThat(stale).anySatisfy(x -> assertThat(x).contains("一处都没匹配到"));
  }
}
