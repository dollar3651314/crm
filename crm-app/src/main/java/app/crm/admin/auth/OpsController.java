package app.crm.admin.auth;

import app.crm.common.audit.Audit;
import app.crm.common.error.BizException;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * 服务器命令进容器的入口（技术方案 13.4：宿主机的 {@code crm} 脚本核对执行人，再把结果传进容器，容器里看不到真实登录身份）。
 * 两道关，缺一不可：
 * <ol>
 *   <li>请求必须来自容器自己（127.0.0.1 / ::1）：宿主机脚本用 {@code docker exec} 在 crm-app 容器里发请求；Nginx 只转发 {@code /api/}，
 *       外面到不了 {@code /internal/}。</li>
 *   <li>请求头 {@code X-Crm-Ops} 要等于启动时生成、写在容器里 {@code crm.ops.token-file}（权限 600）的随机令牌——只有能 {@code docker exec} 的人（宿主机 root）读得到。</li>
 * </ol>
 */
@RestController
class OpsController {
  record Reset2faReq(String staff, String operator, String reason, Map<String, String> identity) {}

  record RefusedReq(String command, String operator, String why, Map<String, String> identity) {}

  record BootstrapReq(String email, String name, String operator, Map<String, String> identity) {}

  record NightlyReq(Map<String, String> identity) {}

  private final Reset2faService reset;
  private final StaffService staff;
  private final Audit audit;
  private final byte[] token;

  OpsController(Reset2faService reset, StaffService staff, Audit audit, @Value("${crm.ops.token-file:/tmp/crm-ops-token}") String tokenFile) throws IOException {
    this.reset = reset;
    this.staff = staff;
    this.audit = audit;
    String t = Tokens.newToken();
    Path p = Path.of(tokenFile);
    Files.deleteIfExists(p);
    try {
      Files.createFile(p, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
    } catch (UnsupportedOperationException e) {
      Files.createFile(p);
    }
    Files.writeString(p, t);
    this.token = t.getBytes(StandardCharsets.US_ASCII);
  }

  private void check(HttpServletRequest req) {
    boolean local;
    try {
      local = InetAddress.getByName(req.getRemoteAddr()).isLoopbackAddress();
    } catch (IOException e) {
      local = false;
    }
    String h = req.getHeader("X-Crm-Ops");
    if (!local || h == null || !MessageDigest.isEqual(h.strip().getBytes(StandardCharsets.US_ASCII), token)) {
      throw new BizException(404, "HTTP_404", "没有这个接口");
    }
  }

  private static Map<String, String> identity(Map<String, String> m) {
    Map<String, String> out = new LinkedHashMap<>();
    if (m != null) for (String k : new String[] {"path", "loginUser", "loginUid", "sudoUser", "tty", "sshKeyFingerprint", "invocationId"}) if (m.containsKey(k)) out.put(k, m.get(k));
    return out;
  }

  @PostMapping("/internal/ops/reset-2fa")
  Map<String, Object> reset2fa(@RequestBody Reset2faReq r, HttpServletRequest req) {
    check(req);
    long id = reset.byServerCommand(r.staff(), r.operator(), r.reason(), identity(r.identity()));
    return Map.of("ok", true, "staffId", id);
  }

  @PostMapping("/internal/ops/refused")
  Map<String, Object> refused(@RequestBody RefusedReq r, HttpServletRequest req) {
    check(req);
    reset.serverRefused(r.command(), r.operator(), r.why(), identity(r.identity()));
    return Map.of("ok", true);
  }

  /** 首位超管（{@code crm admin-init}）：返回邀请链接，由宿主机脚本打印在 Amos 的终端上 */
  @PostMapping("/internal/ops/bootstrap-admin")
  Map<String, Object> bootstrap(@RequestBody BootstrapReq r, HttpServletRequest req) {
    check(req);
    return staff.bootstrap(r.email(), r.name(), r.operator(), identity(r.identity()));
  }

  /**
   * 夜间任务链（{@code crm nightly --from-timer}，技术方案 13.4）：宿主机脚本已核对是 crm-nightly.service 拉起的。
   * 第 1 批还没有任务（日结、对账、业绩、提醒从第 5 批起加进来），只记一条"系统·定时器"的审计，证明定时器和入口是通的。
   */
  @PostMapping("/internal/ops/nightly")
  Map<String, Object> nightly(@RequestBody NightlyReq r, HttpServletRequest req) {
    check(req);
    audit.write(new Audit.Entry(new Audit.Actor(Audit.ActorType.SYSTEM, null, "系统·定时器"), "系统", null, null, "夜间任务链", null, Map.of("tasks", 0),
        identity(r.identity()), null, null, false));
    return Map.of("ok", true, "tasks", java.util.List.of());
  }
}
