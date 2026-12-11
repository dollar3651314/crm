package app.crm.kyc.api;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * KYC 认证（说明书 02、37；技术方案 3.8、11.2；AC-02-01～07、37-01～05）。门户提交、后台审核两步：
 * <ol>
 *   <li>门户：校验（18 岁、证件有效期、文件大小和类型、居住国家）→ 加密存证件号和文件 → 建 KYC 单 → 建审批单（类型 KYC）。</li>
 *   <li>后台：审批中心领取（30 分钟）、通过 / 逐项驳回（每项都要原因）、撤销认证、重置驳回次数。</li>
 * </ol>
 * 证件图在磁盘上加密（{@code DocCrypto}），库里只有随机文件键；能看的权限点是 KH-03，每次看写审计（3.8）。
 */
public interface Kyc {
  /** 提交时的一个文件（控制器从 multipart 读出来，明文只在内存里） */
  record Upload(String kind, String contentType, byte[] bytes) {}

  /** 一次提交：证件信息、出生日期（只用来判 18 岁，不存）、居住国家、国籍、文件 */
  record Submit(String docType, String docNo, String expiry, String birthDate, String residenceCountry, String nationality, Map<String, Upload> files) {}

  /** 门户看到的申请：状态、可以补传的项、驳回原因、是否被锁 */
  record View(long id, int version, String status, List<RejectItem> rejectItems, boolean locked, String docType, String last4) {}

  record RejectItem(String item, String reasonCode, String reasonText) {}

  /** 审核页要看的（不含完整证件号；完整证件号要走 KH-03 单独取的接口并记审计） */
  record Review(long applicationId, long customerId, String customerNo, String customerName, int version, String status, String docType, String last4,
      LocalDate expiry, String residenceCountry, String nationality, List<RejectItem> rejectItems, boolean duplicateSuspected, String duplicateCustomerNo,
      String nationalityExcluded, String approvalNo, String claimedByName) {}

  /** 提交；返回 KYC 单号（application id）。校验不过抛 400，同时不会留下半张单和文件 */
  long submit(long customerId, Submit s, String ip);

  /** 最近一次申请；没有返回空 */
  Optional<View> latest(long customerId);

  /** 审核页 */
  Review review(long applicationId);

  /** 撤销认证（KH-13）：单子改已撤销、客户回到已注册、清 kyc_verified_at，发站内信 */
  void revoke(long customerId, String reason, long staffId, String staffName, String ip);

  /** 重置驳回次数（KH-04，AC-02-07）：清 kyc_locked、把累计驳回次数记 0，并记一条审计 */
  void resetRejectCount(long customerId, long staffId, String staffName, String ip);

  /** 读取证件图（KH-03）：每次写审计；返回明文字节，调用方直接写响应，不缓存 */
  byte[] openDoc(long applicationId, long docId, long staffId, String staffName, String ip);
}
