package app.crm.restore.web;

import app.crm.admin.api.LoginOnly;
import app.crm.admin.api.NoDataScope;
import app.crm.common.time.ServerTime;
import app.crm.restore.api.RestoreGate;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 后台顶部红条"恢复数据待确认"（第 7 批 B7-1，技术方案 8.7 续第 2 条；原型截图 后台-恢复期开关全关）：登录即可看，只读。
 * 恢复期间任何员工都要知道"现在不发款、开关全关"，所以不按权限点挡；只回是否待确认和两个时刻（服务器时间），不回执行人、登录身份。
 */
@RestController
class RestoreStatusController {
  private final RestoreGate gate;

  RestoreStatusController(RestoreGate gate) {
    this.gate = gate;
  }

  @LoginOnly
  @NoDataScope("只回恢复数据是否待确认和恢复时刻、恢复点，不列客户")
  @GetMapping("/api/admin/restore/status")
  Map<String, Object> status() {
    Map<String, Object> out = new LinkedHashMap<>();
    var s = gate.state().filter(RestoreGate.State::pending);
    out.put("pending", s.isPresent());
    // 时刻按服务器时间显示（同后台别的页面：MT5 服务器时区，冬令时 GMT+2）
    out.put("restoredAt", s.map(RestoreGate.State::restoredAtUtc).map(RestoreStatusController::wall).orElse(null));
    out.put("restorePoint", s.map(RestoreGate.State::restorePointUtc).map(RestoreStatusController::wall).orElse(null));
    return out;
  }

  private static java.time.LocalDateTime wall(java.time.LocalDateTime utc) {
    return ServerTime.toWall(utc.toInstant(java.time.ZoneOffset.UTC));
  }
}
