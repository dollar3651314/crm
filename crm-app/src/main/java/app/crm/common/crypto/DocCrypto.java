package app.crm.common.crypto;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 证件加密（技术方案 11.2；说明书 36 的 MG-1～MG-3；开发计划 07 第 1 节）。
 *
 * <p><b>算法</b>：AES-256-GCM，每次加密 12 字节随机 nonce；密文第一字节是密钥版本号，后面是 nonce、密文和认证标签。
 * <b>客户 id（数字主键，不是对外的客户号）放进附加认证数据（AAD）</b>：把 A 客户的密文挪到 B 客户名下，解密直接失败（11.2 原文）。
 * 换客户号格式（第 2 批 B0）不影响已加密的证件；V9 表注释里写的"AAD = 客户号"是旧说法，已发布的迁移不改。
 *
 * <p><b>密钥</b>：只从 {@code CRM_DOC_KEYS} 读，格式 {@code v1:<base64>,v2:<base64>}；{@code CRM_DOC_CURRENT_KEY} 指当前写入用哪个版本，不填就用版本号最大的。
 * 旧版本不能删——旧备份里的证件要用它解（11.2）。仓库、镜像、备份里都不放真密钥；下面两个 {@code TEST_*} 是测试环境的已知假值，
 * 生产配置里出现就由 {@link app.crm.common.guard.ProductionGuard} 拒绝启动（开发计划 07 第 1 节）。
 *
 * <p><b>盲索引</b>：{@code CRM_DOC_HMAC_KEY} 做 HMAC-SHA256，查"同一份证件开了多个客户"（3.8）。索引值先规范化：去空格、连字符，转大写。
 * HMAC 密钥丢了只能用证件密钥解开再重算（开发计划 07）。
 *
 * <p>本类不含业务判断：谁能看、看一次记什么审计，由 KYC 模块和权限点管。
 */
@Component
public class DocCrypto {
  /** 测试环境用的已知假值：32 字节 0x01 的 Base64（生产出现就拒绝启动）。 */
  public static final String TEST_KEY_V1 = "AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=";
  /** 测试环境用的第二个版本（验证"旧版本还能解"）。 */
  public static final String TEST_KEY_V2 = "AgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgI=";
  /** 测试环境用的 HMAC 假密钥。 */
  public static final String TEST_HMAC_KEY = "AwMDAwMDAwMDAwMDAwMDAwMDAwMDAwMDAwMDAwMDAwM=";
  public static final List<String> KNOWN_TEST_VALUES = List.of(TEST_KEY_V1, TEST_KEY_V2, TEST_HMAC_KEY);

  private static final int NONCE = 12;
  private static final int TAG_BITS = 128;
  private static final SecureRandom RANDOM = new SecureRandom();
  private static final HexFormat HEX = HexFormat.of();

  private final Map<Integer, byte[]> keys;
  private final int current;
  private final byte[] hmacKey;

  @org.springframework.beans.factory.annotation.Autowired
  public DocCrypto(@Value("${crm.doc.keys:}") String keysSpec, @Value("${crm.doc.current-key:0}") int currentKey,
      @Value("${crm.doc.hmac-key:}") String hmac) {
    this.keys = parse(keysSpec);
    if (this.keys.isEmpty()) throw new IllegalStateException("缺变量 CRM_DOC_KEYS（证件加密密钥，格式 v1:base64,v2:base64）");
    this.current = currentKey > 0 ? currentKey : this.keys.keySet().stream().max(Integer::compareTo).orElseThrow();
    if (!this.keys.containsKey(this.current)) throw new IllegalStateException("CRM_DOC_CURRENT_KEY 指的版本 " + this.current + " 不在 CRM_DOC_KEYS 里");
    this.hmacKey = decode(hmac, "CRM_DOC_HMAC_KEY");
    if (hmacKey.length != 32) throw new IllegalStateException("CRM_DOC_HMAC_KEY 要是 32 字节的 Base64（openssl rand -base64 32）");
    // 生产检查统一在 ProductionGuard.problems（把 DocCrypto.problems 接进去），这里不再自查（PR-③ 返工 🔴3）：
    // 以前拿整串 keysSpec 和单个 Base64 比，永远不命中，生产带测试密钥照常启动。
  }

  /**
   * 生产启动检查（开发计划 07 第 1 节）：密钥齐、能解析、当前版本在、HMAC 32 字节，而且不是仓库里的已知假值。空列表 = 没问题。
   * 只写变量名，不把值写进日志（底线 1）。
   */
  public static List<String> problems(String keysSpec, int currentKey, String hmac) {
    List<String> out = new java.util.ArrayList<>();
    if (keysSpec == null || keysSpec.isBlank()) {
      out.add("缺变量 CRM_DOC_KEYS（证件加密密钥）");
    } else {
      Map<Integer, byte[]> parsed;
      try {
        parsed = parse(keysSpec);
      } catch (IllegalStateException e) {
        out.add("CRM_DOC_KEYS 不合法：" + e.getMessage());
        parsed = Map.of();
      }
      int cur = currentKey > 0 ? currentKey : (parsed.isEmpty() ? 0 : parsed.keySet().stream().max(Integer::compareTo).orElse(0));
      if (!parsed.isEmpty() && !parsed.containsKey(cur)) out.add("CRM_DOC_CURRENT_KEY 指的版本不在 CRM_DOC_KEYS 里");
      // 按解码后的字节比（第 2 轮 🟡4）：以前按字符串比，去掉末尾的 =、换个版本号前缀就绕过去了；全 0、同一个字节重复这类低熵密钥也拒
      for (var e : parsed.entrySet()) {
        if (isTestKey(e.getValue())) out.add("CRM_DOC_KEYS 用了仓库里的测试假密钥（版本 " + e.getKey() + "；生产必须重新生成）");
        else if (lowEntropy(e.getValue())) out.add("CRM_DOC_KEYS 太简单（版本 " + e.getKey() + "：字节重复太多，不像随机生成的；用 openssl rand -base64 32）");
      }
    }
    if (hmac == null || hmac.isBlank()) {
      out.add("缺变量 CRM_DOC_HMAC_KEY（证件号盲索引的 HMAC 密钥）");
    } else {
      try {
        byte[] h = java.util.Base64.getDecoder().decode(hmac.strip());
        if (isTestKey(h)) out.add("CRM_DOC_HMAC_KEY 用了仓库里的测试假密钥（生产必须重新生成）");
        else if (h.length != 32) out.add("CRM_DOC_HMAC_KEY 要是 32 字节的 Base64（openssl rand -base64 32）");
        else if (lowEntropy(h)) out.add("CRM_DOC_HMAC_KEY 太简单（字节重复太多，不像随机生成的；用 openssl rand -base64 32）");
      } catch (IllegalArgumentException e) {
        out.add("CRM_DOC_HMAC_KEY 不是合法的 Base64");
      }
    }
    return out;
  }

  /** 解码后和仓库里任何一个测试假值的字节相同（不管写法：去掉 =、换版本号、换行） */
  static boolean isTestKey(byte[] key) {
    for (String t : KNOWN_TEST_VALUES) if (MessageDigest.isEqual(java.util.Base64.getDecoder().decode(t), key)) return true;
    return false;
  }

  /**
   * 低熵：32 字节里不同的字节值少于 16 个。openssl rand 出来的 32 字节平均约 30 个不同值，少于 16 个的概率小到可以忽略；
   * 全 0、同一个字节重复、两三个字节来回重复这类"手敲的"密钥都会被拦下。
   */
  static boolean lowEntropy(byte[] key) {
    java.util.Set<Byte> distinct = new java.util.HashSet<>();
    for (byte b : key) distinct.add(b);
    return distinct.size() < 16;
  }

  /** 测试用：直接用现成的密钥字节。 */
  DocCrypto(Map<Integer, byte[]> keys, int current, byte[] hmacKey) {
    this.keys = Map.copyOf(keys);
    this.current = current;
    this.hmacKey = hmacKey.clone();
  }

  static Map<Integer, byte[]> parse(String spec) {
    Map<Integer, byte[]> out = new LinkedHashMap<>();
    for (String part : spec.split("[,;\\s]+")) {
      if (part.isBlank()) continue;
      int colon = part.indexOf(':');
      if (colon <= 0) throw new IllegalStateException("CRM_DOC_KEYS 的每一项要是 v<版本>:<base64>，这里是\"" + part + "\"");
      int v;
      try {
        v = Integer.parseInt(part.substring(1, colon));
      } catch (NumberFormatException e) {
        throw new IllegalStateException("CRM_DOC_KEYS 的密钥版本要是数字：" + part.substring(0, colon));
      }
      if (!part.startsWith("v")) throw new IllegalStateException("CRM_DOC_KEYS 的每一项要以 v 开头（例如 v1:...）");
      // 密文第一个字节存版本号，只能 1～255（0 留给"没写版本"的旧数据，>255 存不进一个字节）
      if (v < 1 || v > 255) throw new IllegalStateException("CRM_DOC_KEYS 的版本号要在 1～255 之间，这里是 " + v);
      byte[] key = decode(part.substring(colon + 1), "CRM_DOC_KEYS 的版本 " + v);
      if (key.length != 32) throw new IllegalStateException("CRM_DOC_KEYS 的版本 " + v + " 要是 32 字节的 Base64（AES-256）");
      if (out.put(v, key) != null) throw new IllegalStateException("CRM_DOC_KEYS 里版本 " + v + " 重复");
    }
    return out;
  }

  private static byte[] decode(String v, String what) {
    if (v == null || v.isBlank()) throw new IllegalStateException("缺变量 " + what);
    try {
      return java.util.Base64.getDecoder().decode(v.strip());
    } catch (IllegalArgumentException e) {
      throw new IllegalStateException(what + " 不是合法的 Base64");
    }
  }

  /** 当前写入用的版本号 */
  public int currentVersion() {
    return current;
  }

  /** 某个版本在不在（读旧数据、重加密时用） */
  public boolean hasVersion(int version) {
    return keys.containsKey(version);
  }

  /** 加密一段文本（证件号）。 */
  public byte[] encrypt(long customerId, String plain) {
    byte[] key = keys.get(current);
    byte[] nonce = new byte[NONCE];
    RANDOM.nextBytes(nonce);
    try {
      Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
      c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(TAG_BITS, nonce));
      c.updateAAD(aad("kyc-doc-no", customerId));
      byte[] ct = c.doFinal(plain.getBytes(java.nio.charset.StandardCharsets.UTF_8));
      ByteBuffer out = ByteBuffer.allocate(1 + NONCE + ct.length);
      out.put((byte) current).put(nonce).put(ct);
      return out.array();
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException("证件号加密失败", e);
    }
  }

  /** 解密。客户号对不上、密钥版本不认识都抛 {@link IllegalStateException}（不回落成明文）。 */
  public String decrypt(long customerId, byte[] stored) {
    if (stored == null || stored.length < 1 + NONCE + 16) throw new IllegalStateException("证件号密文不完整");
    int version = stored[0] & 0xff;
    byte[] key = keys.get(version);
    if (key == null) throw new IllegalStateException("没有密钥版本 v" + version + "（旧版本不能删，见 11.2）");
    try {
      Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
      c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(TAG_BITS, stored, 1, NONCE));
      c.updateAAD(aad("kyc-doc-no", customerId));
      return new String(c.doFinal(stored, 1 + NONCE, stored.length - 1 - NONCE), java.nio.charset.StandardCharsets.UTF_8);
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException("证件号解密失败（客户号对不上或密文被改过）", e);
    }
  }

  /** 盲索引：同一份证件得到同一个值；value 为空抛异常（证件号必填）。 */
  public String blindIndex(String docNo) {
    String normalized = normalize(docNo);
    if (normalized.isEmpty()) throw new IllegalArgumentException("证件号不能为空");
    try {
      Mac mac = Mac.getInstance("HmacSHA256");
      mac.init(new SecretKeySpec(hmacKey, "HmacSHA256"));
      return HEX.formatHex(mac.doFinal(normalized.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException("盲索引计算失败", e);
    }
  }

  /** 规范化和盲索引同一套：NFKC（全角转半角、兼容字符归一）、去空格、连字符，转大写。 */
  public static String normalize(String docNo) {
    if (docNo == null) return "";
    return java.text.Normalizer.normalize(docNo, java.text.Normalizer.Form.NFKC).replaceAll("[\\s\\-]", "").toUpperCase(Locale.ROOT);
  }

  /** 后 4 位（不足 4 位就全给）：显示和人工核对用。 */
  public static String last4(String docNo) {
    String n = normalize(docNo);
    return n.length() <= 4 ? n : n.substring(n.length() - 4);
  }

  /** 附加认证数据：绑客户号，再绑用途（证件号 / 证件文件），一张证件号密文挪去当文件密文也解不开（PR-③ 返工 🟢） */
  private static byte[] aad(String purpose, long customerId) {
    return (purpose + ":customer:" + customerId).getBytes(java.nio.charset.StandardCharsets.UTF_8);
  }

  /**
   * 加密一个文件到 {@code dir}，返回随机键（{@code 32 位十六进制.enc}）。明文不落盘；先写临时文件再改名，不会留下半个文件。
   * 大文件按流式加密（10 MB 上限，一次读完也不会占多少内存，但走流式更稳）。
   */
  public String encryptFile(long customerId, Path dir, InputStream in) {
    String name = HEX.formatHex(randomBytes(16)) + ".enc";
    Path target = dir.resolve(name);
    byte[] key = keys.get(current);
    byte[] nonce = new byte[NONCE];
    RANDOM.nextBytes(nonce);
    Path tmp = dir.resolve(name + ".tmp");
    try {
      Files.createDirectories(dir);
      Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
      c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(TAG_BITS, nonce));
      c.updateAAD(aad("kyc-doc-file", customerId));
      // 文件权限 600（第 2 轮 🟢7）：建文件时就带上，不看进程的 umask；属组是进程的主组（镜像里 crm 用户的 crm 组，Dockerfile）
      try {
        Files.createFile(tmp, java.nio.file.attribute.PosixFilePermissions.asFileAttribute(java.nio.file.attribute.PosixFilePermissions.fromString("rw-------")));
      } catch (UnsupportedOperationException e) {
        Files.createFile(tmp); // 非 POSIX 文件系统（开发机 Windows）
      }
      try (OutputStream out = Files.newOutputStream(tmp, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
        out.write(current);
        out.write(nonce);
        try (var cipherOut = new javax.crypto.CipherOutputStream(out, c)) {
          in.transferTo(cipherOut);
        }
      }
      Files.move(tmp, target, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
      return name;
    } catch (GeneralSecurityException | IOException e) {
      try {
        Files.deleteIfExists(tmp);
      } catch (IOException ignore) {
        // 清理失败不影响主错误
      }
      throw new UncheckedIOException(new IOException("证件文件加密失败", e));
    }
  }

  /** 解密一个文件（审核人看图时用；调用方负责权限和审计）。 */
  public void decryptFile(long customerId, Path file, OutputStream out) {
    try (InputStream in = Files.newInputStream(file)) {
      byte[] head = in.readNBytes(1 + NONCE);
      if (head.length < 1 + NONCE) throw new IllegalStateException("证件文件不完整");
      int version = head[0] & 0xff;
      byte[] key = keys.get(version);
      if (key == null) throw new IllegalStateException("没有密钥版本 v" + version);
      Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
      c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(TAG_BITS, head, 1, NONCE));
      c.updateAAD(aad("kyc-doc-file", customerId));
      try (var cipherIn = new javax.crypto.CipherInputStream(in, c)) {
        cipherIn.transferTo(out);
      }
    } catch (GeneralSecurityException | IOException e) {
      throw new IllegalStateException("证件文件解密失败", e);
    }
  }

  // ---- 第 7 批 B7-6：密钥版本的"已知答案"校验样本（技术方案 13.6；doc_key_check 表）----

  /** 校验样本的明文：固定、不含任何客户信息（每个版本带上版本号，样本挪到别的版本名下也对不上） */
  static String checkSamplePlain(int version) {
    return "crm-doc-key-check:v" + version;
  }

  /** 配置里有的全部密钥版本（从小到大） */
  public java.util.SortedSet<Integer> versions() {
    return new java.util.TreeSet<>(keys.keySet());
  }

  /** 用指定版本加密校验样本（格式同证件号密文：版本字节 + nonce + 密文和标签；附加认证数据绑"校验样本 + 版本"） */
  public byte[] encryptCheckSample(int version) {
    byte[] key = keys.get(version);
    if (key == null) throw new IllegalStateException("没有密钥版本 v" + version);
    byte[] nonce = randomBytes(NONCE);
    try {
      Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
      c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(TAG_BITS, nonce));
      c.updateAAD(checkAad(version));
      byte[] ct = c.doFinal(checkSamplePlain(version).getBytes(java.nio.charset.StandardCharsets.UTF_8));
      return ByteBuffer.allocate(1 + NONCE + ct.length).put((byte) version).put(nonce).put(ct).array();
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException("校验样本加密失败", e);
    }
  }

  /** 校验样本的 HMAC（十六进制）：用 CRM_DOC_HMAC_KEY 算样本明文，和盲索引同一把密钥 */
  public String checkSampleHmac(int version) {
    try {
      Mac mac = Mac.getInstance("HmacSHA256");
      mac.init(new SecretKeySpec(hmacKey, "HmacSHA256"));
      return HEX.formatHex(mac.doFinal(checkSamplePlain(version).getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException("校验样本 HMAC 计算失败", e);
    }
  }

  /** 一个版本的校验结果（只有结论，不带任何密钥、明文） */
  public enum KeyCheck {
    /** 解开了、明文对、HMAC 对 */
    PASS,
    /** 配置里没有这个版本的密钥 */
    NO_KEY,
    /** 解不开（密钥不对或样本被改过） */
    DECRYPT_FAILED,
    /** 解开了，但用现在的 CRM_DOC_HMAC_KEY 算出的 HMAC 和存的不一样（HMAC 密钥不对） */
    HMAC_MISMATCH
  }

  /** 校验一条样本：解开、比明文、比 HMAC（定长比较）。不抛异常、不打印任何值 */
  public KeyCheck checkSample(int version, byte[] sampleEnc, String sampleHmac) {
    byte[] key = keys.get(version);
    if (key == null) return KeyCheck.NO_KEY;
    if (sampleEnc == null || sampleEnc.length < 1 + NONCE + 16 || (sampleEnc[0] & 0xff) != version) return KeyCheck.DECRYPT_FAILED;
    byte[] plain;
    try {
      Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
      c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(TAG_BITS, sampleEnc, 1, NONCE));
      c.updateAAD(checkAad(version));
      plain = c.doFinal(sampleEnc, 1 + NONCE, sampleEnc.length - 1 - NONCE);
    } catch (GeneralSecurityException e) {
      return KeyCheck.DECRYPT_FAILED;
    }
    if (!MessageDigest.isEqual(plain, checkSamplePlain(version).getBytes(java.nio.charset.StandardCharsets.UTF_8))) return KeyCheck.DECRYPT_FAILED;
    byte[] expected = checkSampleHmac(version).getBytes(java.nio.charset.StandardCharsets.US_ASCII);
    byte[] stored = sampleHmac == null ? new byte[0] : sampleHmac.strip().toLowerCase(Locale.ROOT).getBytes(java.nio.charset.StandardCharsets.US_ASCII);
    return MessageDigest.isEqual(expected, stored) ? KeyCheck.PASS : KeyCheck.HMAC_MISMATCH;
  }

  private static byte[] checkAad(int version) {
    return ("doc-key-check:v" + version).getBytes(java.nio.charset.StandardCharsets.UTF_8);
  }

  /** 盲索引以外的摘要（日志里标"已改"时用，不落值）。 */
  public static String sha256(byte[] data) {
    try {
      return HEX.formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException(e);
    }
  }

  private static byte[] randomBytes(int n) {
    byte[] b = new byte[n];
    RANDOM.nextBytes(b);
    return b;
  }
}
