package app.crm.restore.internal;

import app.crm.restore.api.RestoreOrphans;
import java.util.List;
import org.springframework.stereotype.Component;

/** B7-5 合入前的空实现：没有孤儿差异、没有要先执行的调账。B7-5 换成真实现时删掉这个类 */
@Component
class NoRestoreOrphans implements RestoreOrphans {
  @Override
  public List<String> unsettled() {
    return List.of();
  }

  @Override
  public List<Long> adjustmentsToRun() {
    return List.of();
  }
}
