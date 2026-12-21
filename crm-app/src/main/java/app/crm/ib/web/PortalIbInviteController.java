package app.crm.ib.web;

import app.crm.common.web.Paging;
import app.crm.identity.api.PortalCustomerId;
import app.crm.ib.internal.IbInviteService;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * IB 门户"邀请下级 IB"（第 5 批 B5-6；R-07-01、R-07-05）：邀请链接的码 {@code GET /api/portal/ib/invite-link}；
 * 邀请记录 {@code GET /api/portal/ib/invites}（任务书写死；被邀请人打码，状态只有待审核 / 已成为下级 IB / 未通过，不给驳回原因）。不是 IB 回 404 NOT_IB。
 */
@RestController
@RequestMapping("/api/portal/ib")
public class PortalIbInviteController {
  private final IbInviteService invites;

  public PortalIbInviteController(IbInviteService invites) {
    this.invites = invites;
  }

  @GetMapping("/invite-link")
  public Map<String, Object> link() {
    return invites.link(PortalCustomerId.current());
  }

  @GetMapping("/invites")
  public Paging.Page<Map<String, Object>> invites(@RequestParam(required = false) Integer size, @RequestParam(required = false) String after) {
    return invites.invites(PortalCustomerId.current(), size, after);
  }
}
