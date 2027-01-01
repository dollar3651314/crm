package app.crm.notify.api;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 通知模板目录（第 1 批 D3b；D3 方案 Q1：代码里原来写死的 10 段邮件正文，STAFF_NEW 拆成两个键）。目录写在代码里、不进表：
 * 每个模板键的发件箱类型（{@code mail_outbox.kind}，STAFF_NEW_INIT 仍记 STAFF_NEW，和以前一样）、收件人、名字、必须的变量、可选的变量。
 * 必须的变量中英两份都要有，删了不让保存（TZ-3"变量不能删"、AC-32-05）；可选的可以删；别的变量一律不让保存。
 * 库里的种子（V6）和这里对得上由 TemplateSeedTest（机器检查 M3）核对。
 */
public enum TemplateKey {
  STAFF_INVITE("STAFF_INVITE", Audience.STAFF, "邀请新员工", "Staff invitation", List.of("deadline", "link"), List.of("name", "role")),
  STAFF_CODE("STAFF_CODE", Audience.STAFF, "重新绑定 2FA 的邮箱验证码", "2FA re-bind verification code", List.of("code"), List.of()),
  E49_REBOUND("E49_REBOUND", Audience.STAFF, "2FA 已重新绑定（给本人）", "2FA re-bound (to the staff member)", List.of(), List.of()),
  E49_RESET("E49_RESET", Audience.STAFF, "2FA 已被重置（给本人）", "2FA reset (to the staff member)", List.of(), List.of()),
  E49_ALERT("E49_ALERT", Audience.SECURITY, "安全提醒：员工 2FA 被重置", "Security alert: staff 2FA reset", List.of("operator", "staffId", "reason"), List.of("email")),
  STAFF_NEW("STAFF_NEW", Audience.SECURITY, "安全提醒：新建后台员工", "Security alert: new staff account", List.of("operator", "staffId", "role", "reason"),
      List.of("email")),
  STAFF_NEW_INIT("STAFF_NEW", Audience.SECURITY, "安全提醒：服务器命令建首位超管", "Security alert: first super admin created", List.of("operator", "staffId"),
      List.of("email")),
  STAFF_ROLE("STAFF_ROLE", Audience.SECURITY, "安全提醒：员工改了角色", "Security alert: staff role changed",
      List.of("operator", "staffId", "fromRole", "toRole", "reason"), List.of()),
  ROLE_PERMS("ROLE_PERMS", Audience.SECURITY, "安全提醒：角色加了权限点", "Security alert: role permissions added", List.of("operator", "role", "perms", "reason"),
      List.of()),
  CERT_EXPIRY("CERT_EXPIRY", Audience.SECURITY, "安全提醒：证书快到期", "Security alert: TLS certificate expiring", List.of("domain", "notAfter"), List.of()),
  // 客户邮件（第 2 批 PR-③；Amos 2026-12-11 裁决：进模板表，后台可改，安全类保持只读）。
  // 客户的语言未知，一封中英双语（和员工邮件同一写法）。种子里只有占位变量，正文由后台维护。
  CUST_CODE("CUST_CODE", Audience.CUSTOMER, "客户：门户验证码", "Customer: portal verification code", List.of("code", "minutes"), List.of()),
  CUST_REGISTERED("CUST_REGISTERED", Audience.CUSTOMER, "客户：注册成功", "Customer: registration complete", List.of("customerNo"), List.of()),
  // B1 起不再发送（C162：通知里不带新客户的客户号）；种子在 V9 改不了，键留着，后台照常能看
  CUST_IB_NEW_CUSTOMER("CUST_IB_NEW_CUSTOMER", Audience.CUSTOMER, "客户：IB 有新客户（旧，已停发）", "Customer: new customer for IB (old, no longer sent)",
      List.of("customerNo", "promoCode"), List.of()),
  CUST_IB_NEW_REFERRAL("CUST_IB_NEW_REFERRAL", Audience.CUSTOMER, "客户：IB 有新客户", "Customer: new referral for IB", List.of("maskedName", "promoCode"),
      List.of()),
  CUST_KYC_APPROVED("CUST_KYC_APPROVED", Audience.CUSTOMER, "客户：认证通过", "Customer: verification approved", List.of("customerNo"), List.of()),
  CUST_KYC_REJECTED("CUST_KYC_REJECTED", Audience.CUSTOMER, "客户：认证未通过", "Customer: verification not approved", List.of("customerNo", "reason"),
      List.of()),
  // 开户成功（说明书 32 的 E-08、03 的 3.6 / R-03-13：只写登录号和服务器，不写密码；第 2 批开户缺口，V21 种子）
  CUST_MT_OPENED("CUST_MT_OPENED", Audience.CUSTOMER, "客户：MT5 账号已开通", "Customer: MT5 account opened", List.of("login", "server"), List.of()),
  // 第 4 批 B4-1：出金提交 / 未通过 / 完成（W⑤-1：邮件 + 站内信；V28 种子，文案见《出金邮件文案-v1》）
  CUST_WITHDRAW_SUBMITTED("CUST_WITHDRAW_SUBMITTED", Audience.CUSTOMER, "客户：出金申请已提交", "Customer: withdrawal submitted", List.of("amount"), List.of()),
  CUST_WITHDRAW_REJECTED("CUST_WITHDRAW_REJECTED", Audience.CUSTOMER, "客户：出金已驳回", "Customer: withdrawal rejected", List.of("amount", "reason"), List.of()),
  CUST_WITHDRAW_COMPLETED("CUST_WITHDRAW_COMPLETED", Audience.CUSTOMER, "客户：出金完成", "Customer: withdrawal completed", List.of("amount", "chain", "addressMasked"), List.of()),
  // 第 5 批 B5-3：日结完成（说明书 32 的 E-28：站内信 + 邮件；0.00 日结单、已冻结不发，S-Q36；V39 种子）
  CUST_COMMISSION_SETTLED("CUST_COMMISSION_SETTLED", Audience.CUSTOMER, "客户：日结完成", "Customer: daily commission settled", List.of("amount", "day"), List.of()),
  // 第 5 批 B5-4：提佣驳回（说明书 32 的 E-29：驳回站内信 + 邮件写原因；提交、到账只发站内信；V40 种子）
  CUST_CWD_REJECTED("CUST_CWD_REJECTED", Audience.CUSTOMER, "客户：提佣已驳回", "Customer: commission withdrawal rejected",
      List.of("amount", "reason"), List.of()),
  // 第 5 批 B5-6：IB 申请通过（说明书 32 的 E-22：客户邮件 + 站内信"你已成为 IB"；V42 种子）
  CUST_IB_APPROVED("CUST_IB_APPROVED", Audience.CUSTOMER, "客户：你已成为 IB", "Customer: you are now an IB", List.of("promoCode"), List.of()),
  // 第 6 批 B6-6：标失败的钱包 → MT5 单日对账后解冻（说明书 32 的 E-44：只发客户站内信"x 已退回可用"，不发邮件；收件人 CUSTOMER_NOTICE）。
  // 主题 = 站内信标题、正文 = 站内信正文，由 {@link Templates#renderNotice} 渲染；后台可改；站内信不加邮件的固定结尾。V49 种子
  CUST_TRANSFER_RETURNED("CUST_TRANSFER_RETURNED", Audience.CUSTOMER, "客户站内信：划转金额已退回可用", "Customer notice: transfer amount returned",
      List.of("amount", "login"), List.of()),
  // 第 6 批 B6-11b：出金地址被停用（说明书 32 的 E-51：站内信 + 邮件；不带停用原因；V54 种子）。邮件和别的客户邮件一样加固定结尾"这不是你本人的操作？请马上联系客服。"，
  // 所以邮件正文不再写说明书原文的最后一句"如果不是你要求的，请联系客服。"（意思相同，免得一封信说两遍）；站内信照说明书原文
  CUST_WITHDRAW_ADDRESS_DISABLED("CUST_WITHDRAW_ADDRESS_DISABLED", Audience.CUSTOMER, "客户：出金地址已停用", "Customer: withdrawal address disabled",
      List.of("chain", "addressMasked"), List.of()),
  // crm-proto-gap#1 第 2 项：入金到账（说明书 32 的 E-11"客户：邮件 + 站内信（写实付金额）"；以前只有站内信；V65 种子）
  CUST_DEPOSIT_RECEIVED("CUST_DEPOSIT_RECEIVED", Audience.CUSTOMER, "客户：入金到账", "Customer: deposit received", List.of("amount"), List.of()),
  // crm-pwd-notify#1：门户改登录密码（找回密码和"我的 › 安全"都算）成功后发安全通知；只写时间和 IP 大致范围，不带任何链接（V68 种子）
  CUST_PASSWORD_CHANGED("CUST_PASSWORD_CHANGED", Audience.CUSTOMER, "客户：登录密码已修改", "Customer: login password changed", List.of("time", "ipArea"),
      List.of()),
  // crm-a-batch#1#12：财务手工"付款状态不明退回钱包"（ZJ-05）给客户发邮件；标题沿用"未通过"口径、金额 USDT（V77 种子）。
  // 自动退回（TopUP 审核拒绝）和驳回照旧用 CUST_WITHDRAW_REJECTED（上线清单 G1 手改成 USDT）
  CUST_WITHDRAW_REFUNDED("CUST_WITHDRAW_REFUNDED", Audience.CUSTOMER, "客户：出金已退回钱包（财务退回）", "Customer: withdrawal refunded by finance",
      List.of("amount", "reason"), List.of()),
  LIMITER_DOWN("LIMITER_DOWN", Audience.SECURITY, "告警：出金限流服务不可用", "Alert: withdrawal rate limiter unavailable",
      List.of("service"), List.of()),
  // crm-batch-b#1（遗留 资金 B7，AC-01-64 告警那一半）：验证码路径（门户发码 / 核码、员工邮箱验证码）限流服务不可用。LIMITER_DOWN 的种子正文写死"出金"，V6 之后只能插新键（V79）
  CODE_LIMITER_DOWN("CODE_LIMITER_DOWN", Audience.SECURITY, "告警：验证码限流服务不可用", "Alert: verification-code rate limiter unavailable",
      List.of("service"), List.of()),
  ALERT_TEST("ALERT_TEST", Audience.SECURITY, "已加入 crm 提醒", "You are now on a crm alert list", List.of("category"), List.of()),
  ALERT_CHANGED("ALERT_CHANGED", Audience.SECURITY, "安全提醒：提醒收件人被改", "Security alert: alert recipients changed",
      List.of("operator", "action", "category", "email"), List.of()),
  // crm-proto-gap#1 第 4 项 #225 审查 🟡1：后台"系统参数"里钱和风控相关的三项（N13 单笔大额门槛、当天累计每档、不接受的国家）被改，
  // 像"提醒收件人被改"一样发安全提醒：SECURITY_ALERT_EMAILS + 全部在职超管（{@link TemplateMailer#alertAlso}）；只读，V67 种子
  PARAM_CHANGED("PARAM_CHANGED", Audience.SECURITY, "安全提醒：系统参数被改", "Security alert: system parameter changed",
      List.of("operator", "param", "before", "after", "reason"), List.of()),
  // B147（说明书 32 的 E-40"时钟偏差异常、暂停算佣 → 提醒邮箱：高级，立即发"；技术方案 10.5 末段）：发给"设置 › 提醒邮箱"里"MT5 异常"那一类（{@link TemplateMailer#alertList}）。
  // 只读（audience 归 SECURITY 只为不能改，真实收件人见 recipients()）；V36 种子
  CLOCK_ALERT("CLOCK_ALERT", Audience.SECURITY, "提醒：MT5 时钟异常", "Alert: MT5 clock problem", List.of("level", "what", "detail"), List.of()),
  // 第 5 批 B5-5（R-08-05、6.4 第 7 步、R-11-19）：未配返佣、新增用户组、客户被移进没配返佣的组、数据不完整等返佣提醒，发给"设置 › 提醒邮箱"里
  // "未配返佣的成交"那一类（{@link TemplateMailer#alertList}）；高级立即发，中级同一类 1 小时一封。只读（同 CLOCK_ALERT），V41 种子
  REBATE_ALERT("REBATE_ALERT", Audience.SECURITY, "提醒：返佣", "Alert: rebate", List.of("level", "what", "detail"), List.of()),
  // 第 6 批 B6-1（说明书 32 的 E-40"日结、对账任务失败 → 提醒邮箱：高级，立即发"；技术方案 7.2、13.9）：夜间任务链某一步失败、01:00 还没做完，
  // 发给"设置 › 提醒邮箱"里"MT5 异常"那一类（{@link TemplateMailer#alertList}）。只读（同 CLOCK_ALERT），V46 种子
  NIGHTLY_ALERT("NIGHTLY_ALERT", Audience.SECURITY, "提醒：夜间任务链", "Alert: nightly chain", List.of("what", "detail", "day", "step"), List.of()),
  // 第 6 批 B6-2（R-13-04"有差异 → 邮件发到提醒邮箱里『对账差异』这一类"；说明书 32 的 E-17）：对账批次有差异时一封，重跑不重复发。
  // 发给"设置 › 提醒邮箱"里"对账差异"那一类（{@link TemplateMailer#alertList}）。只读（同 CLOCK_ALERT），V47 种子
  RECON_DIFF("RECON_DIFF", Audience.SECURITY, "提醒：对账差异", "Alert: reconciliation differences", List.of("day", "party", "match", "diff", "detail"), List.of()),
  // 第 6 批 B6-7（技术方案 13.7、4.9 运行监控）：网关断开、成交同步落后、出金付款积压、验签失败、磁盘、邮件连续失败、限流、外部心跳、
  // MT5 后台改余额、钱包核对 / 重算对比不一致。收件人按 13.7"发给谁"列：提醒邮箱某几类 + / 或 SECURITY_ALERT_EMAILS（{@link TemplateMailer#alertList}，
  // 调用方合并去重后传进来）。只读（同 CLOCK_ALERT），V50 种子
  MONITOR_ALERT("MONITOR_ALERT", Audience.SECURITY, "提醒：运行监控", "Alert: system monitoring", List.of("level", "what", "detail"), List.of()),
  // 第 6 批 B6-10（说明书 32 的 E-43、06 的 R-06-06 / AC-06-60：划转按单号在 MT5 找到但金额不一致 → 转待人工 + 高级提醒）：发给"设置 › 提醒邮箱"里
  // "资金单状态不明"那一类（{@link TemplateMailer#alertList}）。只读（同 CLOCK_ALERT），V53 种子
  FUND_ALERT("FUND_ALERT", Audience.SECURITY, "提醒：资金单待人工", "Alert: funding order needs a manual check", List.of("level", "what", "detail"), List.of()),
  // 第 6 批 B6-10（技术方案 98 的 N13；说明书 32 的 E-46 大额审批通过、E-47 审批人当天累计跨 20,000 档、E-48 风控解除限制 / 解冻佣金）：
  // 安全类提醒，只发 SECURITY_ALERT_EMAILS（{@link TemplateMailer#alert}）；只提醒、不拦。只读，V53 种子
  N13_ALERT("N13_ALERT", Audience.SECURITY, "安全提醒：大额审批与风控解除", "Security alert: large approvals and risk releases", List.of("what", "detail"),
      List.of()),
  // crm-batch-b#1（遗留部署运维第 1 条，Amos 01-01 定）：恢复数据后、确认前每小时一封的提醒，以前借用 MONITOR_ALERT，单独一个键，标题"数据已恢复，等待确认"。
  // 收件人同运行监控"恢复数据待确认"那一项（SECURITY_ALERT_EMAILS，{@link TemplateMailer#alertList}）。只读（同 CLOCK_ALERT），V78 种子
  RESTORE_PENDING("RESTORE_PENDING", Audience.SECURITY, "提醒：数据已恢复，等待确认", "Alert: data restored, awaiting confirmation", List.of("level", "what", "detail"),
      List.of());

  /** 发给谁：员工本人、客户本人，或 SECURITY_ALERT_EMAILS 里的安全提醒收件人（只从环境变量读，后台改不了） */
  public enum Audience { STAFF, CUSTOMER, SECURITY }

  /**
   * 发给员工本人的模板正文后面固定加的一句（中文、英文），每个模板一句（PR #19 运维安全审查 🟡2、复审 🟡4；Amos 2026-12-11 定文字，回复"都按默认"）：
   * 后台改不掉、删不掉，发信（TemplateMailer）和预览（Templates.preview）都经过 {@link TemplateText#withTail}。发给安全提醒邮箱的模板整份不能改，不加。
   */
  public static final List<String> TAIL_NOT_YOU = List.of("不是你本人操作请马上联系超管。", "If this was not you, contact a super admin immediately.");
  public static final List<String> TAIL_RESET = List.of("不是你申请的重置请马上联系超管。", "If you did not request this reset, contact a super admin immediately.");
  /** 客户验证码的固定结尾（客户邮件也进模板表、后台可改，所以也必须有一句固定的安全提示） */
  public static final List<String> TAIL_CUSTOMER_CODE = List.of("不是你本人操作请忽略这封信，也不要把验证码给别人。",
      "If this was not you, ignore this email and never share the code.");
  /** 客户其它邮件的固定结尾 */
  public static final List<String> TAIL_CUSTOMER = List.of("这不是你本人的操作？请马上联系客服。", "Not you? Contact customer support immediately.");
  public static final List<String> TAIL_INVITE = List.of("没想加入或不认识邀请你的人，不要打开链接，删掉这封信即可。",
      "Not expecting this invitation? Do not open the link; just delete this email.");

  /**
   * 后台能不能改：发给安全提醒邮箱（SECURITY）的不能改（运维安全审查 🟡2，Amos 12-11 定）；
   * 发给员工本人和客户的都能改（Amos 2026-12-11 裁决：客户邮件进模板表，可编辑；安全类只读）。
   */
  public boolean editable() {
    return audience != Audience.SECURITY;
  }

  /**
   * 页面上"发给谁"写什么（第 1 批 D4-3，D4-1 研发自查：ALERT_TEST、ALERT_CHANGED 为了只读归在 SECURITY，通知模板页就把它们写成"安全提醒邮箱"，
   * 实际收件人不是这样）。和 {@link #audience} 分开：audience 管能不能改、走哪个发信入口；这里只管说清楚真实收件人（需求 32 的 E-32、技术方案 4.9）：
   * <ul>
   *   <li>{@code ALERT_NEW}：刚加进"设置 › 提醒邮箱"的那个地址（测试邮件"已加入 crm 提醒"，{@link TemplateMailer#sendTracked}）；</li>
   *   <li>{@code ALERT_LIST}：提醒邮箱里某一类现在的收件人（时钟告警发"MT5 异常"那一类，{@link TemplateMailer#alertList}）；</li>
   *   <li>{@code SECURITY_AND_ALERT}：安全提醒邮箱 + 这一类改之前的收件人（"提醒收件人被改"，{@link TemplateMailer#alertAlso}）；</li>
   *   <li>{@code SECURITY_AND_SA}：安全提醒邮箱 + 全部在职超管（"系统参数被改"，#225 审查 🟡1）；</li>
   *   <li>{@code MONITOR_ROUTE}：运行监控，按提醒项发给提醒邮箱对应那一类，部分提醒项再加安全提醒邮箱（crm-batch-b#1）；</li>
   *   <li>{@code CUSTOMER_NOTICE}：客户本人的站内信，不发邮件（B6-6 的 E-44，{@link Templates#renderNotice}）；</li>
   *   <li>其余就是 audience 本身（STAFF / CUSTOMER / SECURITY）。</li>
   * </ul>
   */
  public String recipients() {
    return switch (this) {
      case ALERT_TEST -> "ALERT_NEW";
      case ALERT_CHANGED -> "SECURITY_AND_ALERT";
      case PARAM_CHANGED -> "SECURITY_AND_SA";
      case CLOCK_ALERT, REBATE_ALERT, NIGHTLY_ALERT, RECON_DIFF, FUND_ALERT -> "ALERT_LIST";
      case CUST_TRANSFER_RETURNED -> "CUSTOMER_NOTICE";
      // crm-batch-b#1（遗留 通知 B2）：运行监控按提醒项发给提醒邮箱对应那一类（MT5 异常 / 出金付款异常 / 验签失败……），部分提醒项再加安全提醒邮箱（MtAlerts.raiseMonitor）
      case MONITOR_ALERT -> "MONITOR_ROUTE";
      default -> audience.name();
    };
  }

  /** 正文后面固定加的一句；不加的返回 null。lang 是 zh / en */
  public String fixedTail(String lang) {
    List<String> t = switch (this) {
      case STAFF_CODE, E49_REBOUND -> TAIL_NOT_YOU;
      case E49_RESET -> TAIL_RESET;
      case STAFF_INVITE -> TAIL_INVITE;
      case CUST_CODE -> TAIL_CUSTOMER_CODE;
      case CUST_REGISTERED, CUST_IB_NEW_CUSTOMER, CUST_IB_NEW_REFERRAL, CUST_KYC_APPROVED, CUST_KYC_REJECTED, CUST_MT_OPENED,
          CUST_WITHDRAW_SUBMITTED, CUST_WITHDRAW_REJECTED, CUST_WITHDRAW_COMPLETED, CUST_COMMISSION_SETTLED, CUST_CWD_REJECTED, CUST_IB_APPROVED,
          CUST_WITHDRAW_ADDRESS_DISABLED, CUST_DEPOSIT_RECEIVED, CUST_PASSWORD_CHANGED, CUST_WITHDRAW_REFUNDED -> TAIL_CUSTOMER;
      default -> null;
    };
    return t == null ? null : t.get("en".equals(lang) ? 1 : 0);
  }

  /** 变量值拼进邮件前按字截到多少（先转义再截，不把转义截成半截）；没列的按 {@link #VAR_MAX_DEFAULT} */
  public static final Map<String, Integer> VAR_MAX = Map.ofEntries(Map.entry("reason", 500), Map.entry("perms", 2000), Map.entry("link", 1000),
      Map.entry("notAfter", 80), Map.entry("operator", 128), Map.entry("customerNo", 16), Map.entry("promoCode", 24), Map.entry("minutes", 8), Map.entry("maskedName", 8),
      Map.entry("login", 20), Map.entry("server", 64), Map.entry("time", 40), Map.entry("ipArea", 64),
      Map.entry("detail", 500));
  public static final int VAR_MAX_DEFAULT = 200;

  /** 预览用的样例值（中文、英文） */
  public static final Map<String, List<String>> SAMPLE = Map.ofEntries(
      Map.entry("name", List.of("张三", "Zhang San")),
      Map.entry("role", List.of("客服", "Support")),
      Map.entry("deadline", List.of("2026-12-13 10:00", "2026-12-13 10:00")),
      Map.entry("link", List.of("https://crm.example.test/invite#示例", "https://crm.example.test/invite#sample")),
      Map.entry("code", List.of("123456", "123456")),
      Map.entry("operator", List.of("李四", "Li Si")),
      Map.entry("staffId", List.of("42", "42")),
      Map.entry("email", List.of("z***@example.test", "z***@example.test")),
      Map.entry("category", List.of("MT5 异常", "MT5 anomaly")),
      Map.entry("service", List.of("Redis 固定窗口", "Redis fixed window")),
      Map.entry("level", List.of("高级", "High")),
      Map.entry("what", List.of("MT5 时钟偏差超过 60 秒，算佣已暂停", "MT5 clock skew over 60 s, commission paused")),
      Map.entry("detail", List.of("MT5 时钟和 crm 时钟相差 61000 毫秒（超过 60 秒）。", "MT5 clock differs from crm by 61000 ms (over 60 s).")),
      Map.entry("action", List.of("添加", "added")),
      Map.entry("reason", List.of("新同事入职", "New hire")),
      Map.entry("fromRole", List.of("客服", "Support")),
      Map.entry("toRole", List.of("财务", "Finance")),
      Map.entry("perms", List.of("ZJ-03、ZJ-04", "ZJ-03, ZJ-04")),
      Map.entry("domain", List.of("crm.example.test", "crm.example.test")),
      Map.entry("notAfter", List.of("2026-12-20 00:00 UTC", "2026-12-20 00:00 UTC")),
      Map.entry("minutes", List.of("5", "5")),
      Map.entry("customerNo", List.of("C8M3 QZ7K D2X6", "C8M3 QZ7K D2X6")),
      Map.entry("promoCode", List.of("IB3F7A9C21", "IB3F7A9C21")),
      Map.entry("maskedName", List.of("张**", "Z**")),
      Map.entry("login", List.of("8000123", "8000123")),
      Map.entry("server", List.of("Broker-Live", "Broker-Live")),
      Map.entry("amount", List.of("300.00", "300.00")),
      Map.entry("day", List.of("2026-12-08", "2026-12-08")),
      Map.entry("step", List.of("3", "3")),
      Map.entry("party", List.of("MT5", "MT5")),
      Map.entry("match", List.of("120", "120")),
      Map.entry("diff", List.of("2", "2")),
      Map.entry("chain", List.of("TRC20", "TRC20")),
      Map.entry("addressMasked", List.of("Tvd9ER…eSZv", "Tvd9ER…eSZv")),
      Map.entry("param", List.of("单笔大额门槛", "Single large-amount threshold")),
      Map.entry("before", List.of("5000.00", "5000.00")),
      Map.entry("after", List.of("8000.00", "8000.00")),
      Map.entry("time", List.of("2026-12-29 10:05", "2026-12-29 10:05")),
      Map.entry("ipArea", List.of("203.0.113.0/24", "203.0.113.0/24")));

  public final String kind;
  public final Audience audience;
  public final String nameZh;
  public final String nameEn;
  public final List<String> required;
  public final List<String> optional;

  TemplateKey(String kind, Audience audience, String nameZh, String nameEn, List<String> required, List<String> optional) {
    this.kind = kind;
    this.audience = audience;
    this.nameZh = nameZh;
    this.nameEn = nameEn;
    this.required = required;
    this.optional = optional;
  }

  /** 这个模板能用的全部变量（必须的在前） */
  public Set<String> vars() {
    Set<String> s = new LinkedHashSet<>(required);
    s.addAll(optional);
    return s;
  }

  /** 按名字找；没有返回 null（不抛 IllegalArgumentException，接口按 404 处理） */
  public static TemplateKey of(String name) {
    if (name == null) return null;
    for (TemplateKey k : values()) if (k.name().equals(name)) return k;
    return null;
  }
}
