package app.crm.restore.internal;

import app.crm.restore.api.RestoreGate;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.boot.health.contributor.Status;
import org.springframework.stereotype.Component;

/**
 * {@code /actuator/health} 的 {@code restore} 组件（Q9，Amos 2026-12-22 按推荐默认 A）：恢复数据待确认时显示 {@code RESTORE_PENDING}（待确认），HTTP 仍是 200；
 * 不报 DOWN：容器健康检查一 DOWN，web 起不来，财务就没法核对。容器健康检查用的 {@code /api/ping} 不看它（保持 200）。
 * 状态顺序和 HTTP 码写在 application.yml 的 {@code management.endpoint.health.status}。
 */
@Component("restore")
class RestoreHealth implements HealthIndicator {
  static final Status PENDING = new Status("RESTORE_PENDING", "恢复数据待确认");
  private final RestoreGate gate;

  RestoreHealth(RestoreGate gate) {
    this.gate = gate;
  }

  @Override
  public Health health() {
    return gate.pending() ? Health.status(PENDING).build() : Health.up().build();
  }
}
