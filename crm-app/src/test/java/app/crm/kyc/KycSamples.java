package app.crm.kyc;

import app.crm.kyc.api.Kyc;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 用例造 KYC 提交（B2 起一版资料要有姓名、地址、手机、协议版本、自拍、地址证明）。{@link #of} 照旧接 B2 之前那 7 个参数，补上 B2 新加的必填项：
 * 没给自拍、地址证明就各补一张小 JPEG（专门测"缺这一项"的用例自己 new {@link Kyc.Submit}）。
 */
public final class KycSamples {
  private KycSamples() {}

  public static final String NAME = "测试客户";
  public static final String ADDRESS = "1 Test Road, Bangkok";
  public static final String PHONE = "+66812345678";

  /** 合法的小 JPEG 头（FF D8 FF E0）+ 填充 */
  public static byte[] jpeg(int size) {
    byte[] b = new byte[Math.max(size, 8)];
    b[0] = (byte) 0xFF;
    b[1] = (byte) 0xD8;
    b[2] = (byte) 0xFF;
    b[3] = (byte) 0xE0;
    return b;
  }

  public static Kyc.Upload upload(String kind) {
    return new Kyc.Upload(kind, "image/jpeg", jpeg(64));
  }

  public static Map<String, Kyc.Upload> files(String... kinds) {
    Map<String, Kyc.Upload> m = new LinkedHashMap<>();
    for (String k : kinds) m.put(k, upload(k));
    return m;
  }

  public static Kyc.Submit of(String docType, String docNo, String expiry, String birth, String residence, String nationality,
      Map<String, Kyc.Upload> files) {
    Map<String, Kyc.Upload> m = new LinkedHashMap<>(files == null ? Map.of() : files);
    m.putIfAbsent("SELFIE", upload("SELFIE"));
    m.putIfAbsent("ADDRESS_PROOF", upload("ADDRESS_PROOF"));
    return new Kyc.Submit(docType, docNo, expiry, birth, residence, nationality, NAME, ADDRESS, PHONE, Kyc.AGREEMENTS.get("TERMS"), Kyc.AGREEMENTS.get("RISK"),
        m);
  }

  /** 补件：只给这几项文件，个人资料、协议都不带 */
  public static Kyc.Submit resubmitFiles(Map<String, Kyc.Upload> files) {
    return new Kyc.Submit(null, null, null, null, null, null, null, null, null, null, null, files);
  }
}
