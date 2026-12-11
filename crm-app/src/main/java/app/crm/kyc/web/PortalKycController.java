package app.crm.kyc.web;

import app.crm.common.error.BizException;
import app.crm.common.web.ClientIp;
import app.crm.identity.web.PortalCustomerId;
import app.crm.kyc.api.Kyc;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

/**
 * 门户认证页（说明书 02）。提交走 multipart：字段 + 文件（身份证正反 / 护照资料页 / 地址证明）。
 * 认证页打开时先查 {@code GET}：待审就显示"审核中，资料不可改"（AC-02-53），驳回就只给被驳回的那几项补传（AC-02-01）。
 */
@RestController
@RequestMapping("/api/portal/kyc")
public class PortalKycController {
  private final Kyc kyc;

  public PortalKycController(Kyc kyc) {
    this.kyc = kyc;
  }

  @GetMapping
  public Map<String, Object> view() {
    var latest = kyc.latest(PortalCustomerId.current());
    Map<String, Object> m = new LinkedHashMap<>();
    if (latest.isEmpty()) {
      m.put("status", "NONE");
      m.put("canEdit", true);
      m.put("requiredSlots", java.util.List.of("ID_FRONT", "ID_BACK"));
      return m;
    }
    var v = latest.get();
    m.put("version", v.version());
    m.put("status", v.status());
    m.put("docType", v.docType());
    m.put("last4", v.last4());
    m.put("locked", v.locked());
    m.put("canEdit", "REJECTED".equals(v.status()) && !v.locked());
    m.put("rejectItems", v.rejectItems());
    m.put("requiredSlots", "ID_CARD".equals(v.docType()) ? java.util.List.of("ID_FRONT", "ID_BACK") : java.util.List.of("PASSPORT"));
    return m;
  }

  @PostMapping
  public Map<String, Object> submit(@RequestParam String docType, @RequestParam String docNo, @RequestParam(required = false) String expiry,
      @RequestParam String birthDate, @RequestParam String country, @RequestParam String nationality, @RequestParam(required = false) MultipartFile front,
      @RequestParam(required = false) MultipartFile back, @RequestParam(required = false) MultipartFile passport,
      @RequestParam(required = false) MultipartFile addressProof, HttpServletRequest req) {
    Map<String, Kyc.Upload> files = new LinkedHashMap<>();
    put(files, "ID_FRONT", front);
    put(files, "ID_BACK", back);
    put(files, "PASSPORT", passport);
    put(files, "ADDRESS_PROOF", addressProof);
    long id = kyc.submit(PortalCustomerId.current(), new Kyc.Submit(docType, docNo, expiry, birthDate, country, nationality, files), ClientIp.of(req));
    return Map.of("applicationId", id, "status", "SUBMITTED");
  }

  private static void put(Map<String, Kyc.Upload> out, String kind, MultipartFile f) {
    if (f == null || f.isEmpty()) return;
    try {
      out.put(kind, new Kyc.Upload(kind, f.getContentType(), f.getBytes()));
    } catch (IOException e) {
      throw new BizException(400, "UPLOAD_FAILED", "文件读不出来，请重试");
    }
  }
}
