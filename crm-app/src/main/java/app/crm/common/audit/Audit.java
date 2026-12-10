package app.crm.common.audit;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/**
 * 审计（技术方案 8.6；说明书 33 的 SJ-1～SJ-6）。只有写入，没有改、删（表上另有触发器拦改删）。
 * <ul>
 *   <li>{@link #write}：和业务同一事务（调用方的事务），不会"做了没记"。</li>
 *   <li>{@link #writeAlone}：单独一个事务（越权访问、登录失败这类业务本身要回滚、审计要留下的）。</li>
 *   <li>改前、改后、附带信息（extra）里的敏感字段（{@link #SENSITIVE}）只写"已改"（SJ-3、MG-10），不写值；嵌套的对象、列表里的也一样
 *       （PR #18 运维安全审查 🟢4：extra 原来不打码，审计页会把它返回给前端）。</li>
 * </ul>
 */
@Component
public class Audit {
  /** 敏感字段：改前改后只写"已改" */
  public static final Set<String> SENSITIVE = Set.of("password", "passwordHash", "totp", "totpSecret", "2fa", "token", "code", "emailCode", "idNumber");
  public static final String CHANGED = "已改";

  /** 经办人类型（SJ-1、SJ-4） */
  public enum ActorType { STAFF, SYSTEM, SERVER_CMD, TEST_ADMIN, CUSTOMER }

  /** 经办人：类型、编号（系统、服务器命令为空）、显示名 */
  public record Actor(ActorType type, Long id, String name) {
    public static Actor staff(long id, String name) {
      return new Actor(ActorType.STAFF, id, name);
    }

    public static Actor system() {
      return new Actor(ActorType.SYSTEM, null, "系统");
    }
  }

  /** 一条审计。category 用说明书 33 的类别名（"账号与权限"……）；action 是动作名 */
  public record Entry(Actor actor, String category, String objectType, String objectId, String action, Map<String, ?> before,
      Map<String, ?> after, Map<String, ?> extra, String ip, String reason, boolean highRisk) {}

  private final JdbcTemplate jdbc;
  private final Clock clock;
  private final JsonMapper json = JsonMapper.builder().build();
  private final TransactionTemplate alone;

  public Audit(JdbcTemplate jdbc, Clock clock, PlatformTransactionManager txm) {
    this.jdbc = jdbc;
    this.clock = clock;
    this.alone = new TransactionTemplate(txm);
    this.alone.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
  }

  /** 在当前事务里写 */
  public void write(Entry e) {
    jdbc.update("INSERT INTO audit_log (actor_type, actor_id, actor_name, at_utc, category, object_type, object_id, action, before_json, after_json,"
        + " extra_json, ip, reason, high_risk) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
        e.actor().type().name(), e.actor().id(), e.actor().name(), LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC), e.category(),
        e.objectType(), e.objectId(), e.action(), toJson(masked(e.before())), toJson(masked(e.after())), toJson(masked(e.extra())), e.ip(),
        e.reason(), e.highRisk());
  }

  /** 单独一个事务写：调用方回滚也留着 */
  public void writeAlone(Entry e) {
    alone.executeWithoutResult(st -> write(e));
  }

  static Map<String, Object> masked(Map<String, ?> m) {
    if (m == null) return null;
    Map<String, Object> out = new LinkedHashMap<>();
    m.forEach((k, v) -> out.put(k, SENSITIVE.contains(k) ? CHANGED : maskedValue(v)));
    return out;
  }

  /** 值里嵌套的对象、列表也打码 */
  private static Object maskedValue(Object v) {
    if (v instanceof Map<?, ?> m) {
      Map<String, Object> out = new LinkedHashMap<>();
      m.forEach((k, x) -> out.put(String.valueOf(k), SENSITIVE.contains(String.valueOf(k)) ? CHANGED : maskedValue(x)));
      return out;
    }
    if (v instanceof java.util.Collection<?> c) return c.stream().map(Audit::maskedValue).toList();
    return v;
  }

  private String toJson(Map<String, ?> m) {
    if (m == null) return null;
    return json.writeValueAsString(m);
  }
}
