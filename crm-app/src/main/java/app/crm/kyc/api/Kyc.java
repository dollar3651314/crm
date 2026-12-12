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
  /**
   * 提交时的一个文件。≤1 MB 的在内存里；更大的不读进堆，加密时边读边写（🔴E）——3 个客户同时传也不会把 crm-app 顶到 cgroup 上限被杀。
   * 大文件有两种来源：门户控制器直接给 multipart 那一份的输入流（{@link Source}，Tomcat 已经按 {@code file-size-threshold: 0} 写在它的临时目录里，
   * 不再另拷一份明文，PR #23 联合审查 🟢）；或者一个临时文件（{@code Path}，调用方建、{@link #deleteTemp} 删）。
   */
  final class Upload {
    /** 每次调用都从头给一个新的输入流（判类型读开头 8 字节一次、加密再读一次） */
    @FunctionalInterface
    public interface Source {
      java.io.InputStream open() throws java.io.IOException;
    }

    private final String kind;
    private final String contentType;
    private final byte[] bytes;
    private final java.nio.file.Path temp;
    private final Source source;
    private final long size;

    public Upload(String kind, String contentType, byte[] bytes) {
      this.kind = kind;
      this.contentType = contentType;
      this.bytes = bytes;
      this.temp = null;
      this.source = null;
      this.size = bytes == null ? 0 : bytes.length;
    }

    /** 走临时文件：调用方建好（owner only, 600），提交结束后 deleteTemp() 删掉 */
    public Upload(String kind, String contentType, java.nio.file.Path temp, long size) {
      this.kind = kind;
      this.contentType = contentType;
      this.bytes = null;
      this.temp = temp;
      this.source = null;
      this.size = size;
    }

    /** 走输入流（门户控制器给 multipart 的那一份）：不落第二份明文，也没有要删的临时文件 */
    public Upload(String kind, String contentType, Source source, long size) {
      this.kind = kind;
      this.contentType = contentType;
      this.bytes = null;
      this.temp = null;
      this.source = source;
      this.size = size;
    }

    public String kind() {
      return kind;
    }

    public String contentType() {
      return contentType;
    }

    public long size() {
      return size;
    }

    /** 只在内存里时非 null；走临时文件的返回 null */
    public byte[] bytes() {
      return bytes;
    }

    public java.io.InputStream open() throws java.io.IOException {
      if (bytes != null) return new java.io.ByteArrayInputStream(bytes);
      return source != null ? source.open() : java.nio.file.Files.newInputStream(temp);
    }

    /** 只读开头 n 个字节判魔数，不把整份读进来 */
    public byte[] head(int n) throws java.io.IOException {
      if (bytes != null) return java.util.Arrays.copyOf(bytes, Math.min(n, bytes.length));
      try (java.io.InputStream in = open()) {
        return in.readNBytes(n);
      }
    }

    public Upload withType(String type) {
      if (bytes != null) return new Upload(kind, type, bytes);
      return source != null ? new Upload(kind, type, source, size) : new Upload(kind, type, temp, size);
    }

    public void deleteTemp() {
      if (temp == null) return;
      try {
        java.nio.file.Files.deleteIfExists(temp);
      } catch (java.io.IOException ignore) {
        // 临时文件删不掉不影响提交结果，操作系统也会清
      }
    }
  }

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

  /** 审核前按全局顺序锁住业务单：客户行 → 这张认证单（要在调用方的事务里调；审批单在它之后锁） */
  void lockForReview(long applicationId);

  /**
   * 孤儿证件文件核对的结果（{@code crm kyc-orphans}，第 2 轮 🟡10）：只列文件名（随机键），不删除、不解密。
   * @param noRow 磁盘上有、库里没有记录的 {@code .enc}（进程在落盘和提交之间被杀）
   * @param temp 加密写到一半留下的 {@code .enc.tmp}
   * @param recent 最近 10 分钟内写的、库里还没有的（可能正在提交，先别动）
   * @param missing 库里有记录、磁盘上没有的文件
   */
  record OrphanReport(String dir, int filesOnDisk, int rowsInDb, List<String> noRow, List<String> temp, List<String> recent, List<String> missing) {}

  /** 核对证件目录和 kyc_doc：只列出，不删除 */
  OrphanReport orphans();

  /** 读取证件图（KH-03）：每次写审计；返回明文字节，调用方直接写响应，不缓存 */
  byte[] openDoc(long applicationId, long docId, long staffId, String staffName, String ip);
}
