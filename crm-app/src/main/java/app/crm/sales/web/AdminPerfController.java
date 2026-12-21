package app.crm.sales.web;

import app.crm.admin.api.AdminContext;
import app.crm.admin.api.DataScoped;
import app.crm.admin.api.RequiresPermission;
import app.crm.sales.internal.PerfBoardService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 后台业绩看板（第 5 批 B5-9；XS-01；接口写死 {@code GET /api/admin/perf/board}，按数据范围） */
@RestController
public class AdminPerfController {
  private final PerfBoardService board;

  public AdminPerfController(PerfBoardService board) {
    this.board = board;
  }

  /** 某个服务器日的业绩（不传 = 今天截至此刻）：合计 + 每人一行 */
  @GetMapping("/api/admin/perf/board")
  @RequiresPermission("XS-01")
  @DataScoped
  public Map<String, Object> board(@RequestParam(required = false) String day, HttpServletRequest req) {
    return board.board(AdminContext.of(req), day);
  }
}
