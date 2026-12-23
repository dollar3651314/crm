package app.crm.restore.internal;

import app.crm.restore.api.RestoreGate;
import java.util.Optional;
import org.springframework.stereotype.Service;

/** {@link RestoreGate} 的实现：每次都读库（不缓存：服务器命令改完、应用重启前后都要立刻看到） */
@Service
class RestoreGateImpl implements RestoreGate {
  private final RestoreStateRepo repo;

  RestoreGateImpl(RestoreStateRepo repo) {
    this.repo = repo;
  }

  @Override
  public boolean pending() {
    return repo.read().map(State::pending).orElse(false);
  }

  @Override
  public boolean pendingLocked() {
    return repo.pendingLocked();
  }

  @Override
  public Optional<State> state() {
    return repo.read();
  }
}
