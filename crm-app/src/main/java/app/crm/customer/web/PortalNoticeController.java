package app.crm.customer.web;

import app.crm.common.error.BizException;
import app.crm.customer.internal.CustomerNoticeService;
import app.crm.identity.api.PortalCustomerId;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 门户「消息」（crm-proto-gap#1 第 2 项，见 {@link CustomerNoticeService}）：
 * {@code GET /api/portal/notices} 列表 + 未读数；{@code GET /api/portal/notices/unread} 只回未读数（导航红点）；
 * {@code POST /api/portal/notices/read} 标已读，body {@code {upTo}}（列表里最新那条的 createdAt，UTC）——只标这之前的；不带 upTo 就是全部标已读。
 */
@RestController
@RequestMapping("/api/portal/notices")
public class PortalNoticeController {
  private final CustomerNoticeService service;

  public PortalNoticeController(CustomerNoticeService service) {
    this.service = service;
  }

  public record ReadRequest(String upTo) {}

  @GetMapping
  public Map<String, Object> list() {
    return service.list(PortalCustomerId.current());
  }

  @GetMapping("/unread")
  public Map<String, Object> unread() {
    return Map.of("unread", service.unread(PortalCustomerId.current()));
  }

  @PostMapping("/read")
  public Map<String, Object> read(@RequestBody(required = false) ReadRequest r) {
    LocalDateTime upTo = null;
    if (r != null && r.upTo() != null && !r.upTo().isBlank()) {
      try {
        upTo = LocalDateTime.parse(r.upTo().strip());
      } catch (DateTimeParseException e) {
        throw new BizException(400, "BAD_UP_TO", "upTo 格式不对");
      }
    }
    long me = PortalCustomerId.current();
    int n = service.markRead(me, upTo);
    return Map.of("marked", n, "unread", service.unread(me));
  }
}
