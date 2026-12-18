package app.crm.kyc.web;

import app.crm.common.error.BizException;
import app.crm.common.web.ClientIp;
import app.crm.identity.api.PortalCustomerId;
import app.crm.kyc.api.Kyc;
import app.crm.kyc.api.KycReject;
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
 * 门户认证页（说明书 02）。提交走 multipart：字段 + 文件（身份证正反 / 护照资料页 / 自拍 / 地址证明）。
 * 认证页打开时先查 {@code GET}：待审就显示"审核中，资料不可改"（AC-02-53），驳回就只给被驳回的那几项补传（AC-02-01）。
 */
@RestController
@RequestMapping("/api/portal/kyc")
public class PortalKycController {
  /**
   * 全局同时最多 2 个 KYC 提交（🔴E）。multipart 在进控制器之前已由 Tomcat 解析完：{@code spring.servlet.multipart.file-size-threshold: 0}
   * 时每个文件一边收一边写进临时目录（不进堆），这里只限"读 multipart 那一份、加密写盘、写库"这一段同时进行的个数（大文件不再另拷临时文件，PR #23 联合审查 🟢）。
   */
  static final int MAX_IN_FLIGHT = 2;
  private final java.util.concurrent.Semaphore inFlight = new java.util.concurrent.Semaphore(MAX_IN_FLIGHT);
  private static final long IN_MEMORY_LIMIT = 1024 * 1024;

  private final Kyc kyc;

  public PortalKycController(Kyc kyc) {
    this.kyc = kyc;
  }

  /** 只给用例用：占住闸门，验证"满了立刻 503、不排队" */
  public java.util.concurrent.Semaphore inFlightForTests() {
    return inFlight;
  }

  @GetMapping
  public Map<String, Object> view() {
    var latest = kyc.latest(PortalCustomerId.current());
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("agreementVersions", Kyc.AGREEMENTS);
    if (latest.isEmpty()) {
      m.put("status", "NONE");
      m.put("canEdit", true);
      m.put("agreementsNeeded", true);
      m.put("requiredSlots", KycReject.filesFor("ID_CARD"));
      m.put("openItems", KycReject.itemsFor("ID_CARD"));
      return m;
    }
    var v = latest.get();
    m.put("version", v.version());
    m.put("status", v.status());
    m.put("docType", v.docType());
    m.put("last4", v.last4());
    m.put("locked", v.locked());
    // 已撤销可以重新提交（G10，后端本来就允许）；被驳回、没锁可以补件
    m.put("canEdit", ("REJECTED".equals(v.status()) && !v.locked()) || "REVOKED".equals(v.status()));
    m.put("agreementsNeeded", v.agreementsNeeded());
    m.put("rejectItems", v.rejectItems());
    m.put("openItems", v.openItems());
    m.put("requiredSlots", KycReject.filesFor(v.docType()));
    m.put("submittedAtUtc", v.submittedAt());
    m.put("decidedAtUtc", v.decidedAt());
    return m;
  }

  /**
   * 提交。补件（上一版被驳回）时只给被驳回的项：个人资料没被驳回就不带那些字段，没被驳回的文件不传（G5）；所以字段一律可选，必填由 KycService 按情况判。
   * 回应不带认证单号（C162：内部编号不出门户，PENDING 里归 B2 的那一行）。
   */
  @PostMapping
  public Map<String, Object> submit(@RequestParam(required = false) String docType, @RequestParam(required = false) String docNo,
      @RequestParam(required = false) String expiry, @RequestParam(required = false) String birthDate, @RequestParam(required = false) String country,
      @RequestParam(required = false) String nationality, @RequestParam(required = false) String fullName, @RequestParam(required = false) String address,
      @RequestParam(required = false) String phone, @RequestParam(required = false) String terms, @RequestParam(required = false) String risk,
      @RequestParam(required = false) MultipartFile front, @RequestParam(required = false) MultipartFile back,
      @RequestParam(required = false) MultipartFile passport, @RequestParam(required = false) MultipartFile selfie,
      @RequestParam(required = false) MultipartFile addressProof, HttpServletRequest req) {
    // 拿不到就立刻 503，不排队（第 3 轮 🔴F 核对）：以前 tryAcquire(30 秒)，排队的请求各占一个 Tomcat 线程，
    // 十几个同时提交就把 SERVER_TOMCAT_THREADS_MAX（20）个线程全占住，登录、心跳都进不来
    if (!inFlight.tryAcquire()) throw new BizException(503, "BUSY", "提交的人太多，请稍后再试");
    Map<String, Kyc.Upload> files = new LinkedHashMap<>();
    try {
      put(files, "ID_FRONT", front);
      put(files, "ID_BACK", back);
      put(files, "PASSPORT", passport);
      put(files, "SELFIE", selfie);
      put(files, "ADDRESS_PROOF", addressProof);
      kyc.submit(PortalCustomerId.current(),
          new Kyc.Submit(docType, docNo, expiry, birthDate, country, nationality, fullName, address, phone, terms, risk, files), ClientIp.of(req));
      return Map.of("status", "SUBMITTED");
    } finally {
      for (Kyc.Upload u : files.values()) u.deleteTemp();
      inFlight.release();
    }
  }

  private static void put(Map<String, Kyc.Upload> out, String kind, MultipartFile f) {
    if (f == null || f.isEmpty()) return;
    if (f.getSize() <= IN_MEMORY_LIMIT) {
      try {
        out.put(kind, new Kyc.Upload(kind, f.getContentType(), f.getBytes()));
      } catch (IOException e) {
        throw new BizException(400, "UPLOAD_FAILED", "文件读不出来，请重试");
      }
      return;
    }
    // 大文件：直接用 multipart 那一份的输入流，判类型、加密时边读边写（PR #23 联合审查 🟢）。file-size-threshold 是 0，
    // Tomcat 收的时候已经写在它自己的临时目录（请求结束它删）；以前这里再拷一份明文到 /tmp，多一份要删的明文、多写一遍磁盘
    out.put(kind, new Kyc.Upload(kind, f.getContentType(), f::getInputStream, f.getSize()));
  }
}
