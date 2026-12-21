package app.crm.recon.internal;

import app.crm.admin.api.AdminContext;
import app.crm.home.api.TodoItem;
import app.crm.home.api.TodoSource;
import java.util.List;
import java.util.Set;
import org.springframework.stereotype.Component;

/** 首页待办：对账差异停在"处理中·等调账审批"超过 3 天（N17 ④；第 6 批 B6-3）。有 ZJ-06 才给；链接到差异页 */
@Component
class ReconWaitTodoSource implements TodoSource {
  static final String SOURCE = "RECON_WAIT";
  private final ReconDiffService service;

  ReconWaitTodoSource(ReconDiffService service) {
    this.service = service;
  }

  @Override
  public String source() {
    return SOURCE;
  }

  @Override
  public Set<String> perms() {
    return Set.of("ZJ-06");
  }

  @Override
  public List<TodoItem> items(AdminContext ctx) {
    if (!ctx.has("ZJ-06")) return List.of();
    long n = service.waitingOver3d();
    if (n == 0) return List.of();
    return List.of(new TodoItem(SOURCE, n + " 条对账差异等调账审批超过 3 天", n + (n == 1 ? " reconciliation difference has" : " reconciliation differences have")
        + " waited over 3 days for adjustment approval", null, "/funds/recon", "去看对账差异", "View differences"));
  }
}
