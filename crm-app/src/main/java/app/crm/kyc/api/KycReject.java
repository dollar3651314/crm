package app.crm.kyc.api;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * KYC 驳回项和原因码的唯一清单（PR-③ 方案第 4 版 3.8"驳回框"、6.2"驳回清单"，B2）。后台驳回只认这里的码，门户、邮件按码翻译；
 * 前端 {@code config/kycReject.ts}（F3 建）要和这里完全一致，由前端用例读本文件核对——所以两张表的写法固定成一行一个 {@code item("码", "中文", "英文")}。
 * <p>总原因（审批单的驳回原因、给客户的站内信和邮件）由 {@link #summary} 按中英分别生成，前端不拼。
 */
public final class KycReject {
  private KycReject() {}

  public record Label(String code, String zh, String en) {}

  /** 驳回项（按显示顺序）：前 3 个是证件图，按证件类型只列有的（{@link #itemsFor}） */
  public static final List<Label> ITEMS = List.of(
      item("ID_FRONT", "证件正面", "ID front"),
      item("ID_BACK", "证件反面", "ID back"),
      item("PASSPORT", "护照页", "Passport page"),
      item("SELFIE", "自拍", "Selfie"),
      item("ADDRESS_PROOF", "地址证明", "Proof of address"),
      item("PROFILE", "个人资料", "Personal details"));

  /** 原因码（必填）；选 {@link #OTHER} 时补充说明必填 */
  public static final List<Label> REASONS = List.of(
      item("UNREADABLE", "看不清", "Unreadable"),
      item("EXPIRED", "过期", "Expired"),
      item("MISMATCH", "与资料不符", "Doesn't match"),
      item("MISSING", "缺页", "Missing page"),
      item("COUNTRY_EXCLUDED", "不接受的国家", "Excluded country"),
      item("OTHER", "其他", "Other"));

  public static final String PROFILE = "PROFILE";
  public static final String OTHER = "OTHER";
  /** 证件类型对应的证件图项 */
  public static final Set<String> ID_CARD_IMAGES = Set.of("ID_FRONT", "ID_BACK");
  public static final Set<String> PASSPORT_IMAGES = Set.of("PASSPORT");
  /** 不管证件类型都要传的两项 */
  public static final List<String> ALWAYS_FILES = List.of("SELFIE", "ADDRESS_PROOF");

  private static Label item(String code, String zh, String en) {
    return new Label(code, zh, en);
  }

  private static final Map<String, Label> ITEM_BY_CODE = index(ITEMS);
  private static final Map<String, Label> REASON_BY_CODE = index(REASONS);

  private static Map<String, Label> index(List<Label> l) {
    Map<String, Label> m = new LinkedHashMap<>();
    for (Label x : l) m.put(x.code(), x);
    return Map.copyOf(m);
  }

  /** 这种证件要传的证件图项 */
  public static Set<String> imagesFor(String docType) {
    return "PASSPORT".equals(docType) ? PASSPORT_IMAGES : ID_CARD_IMAGES;
  }

  /** 这种证件能驳回的项（证件图只列这种证件有的） */
  public static List<String> itemsFor(String docType) {
    Set<String> other = "PASSPORT".equals(docType) ? ID_CARD_IMAGES : PASSPORT_IMAGES;
    List<String> out = new ArrayList<>();
    for (Label l : ITEMS) if (!other.contains(l.code())) out.add(l.code());
    return out;
  }

  /** 这种证件一版资料要有的全部文件项（证件图 + 自拍 + 地址证明） */
  public static List<String> filesFor(String docType) {
    List<String> out = new ArrayList<>();
    for (String k : itemsFor(docType)) if (!PROFILE.equals(k)) out.add(k);
    return out;
  }

  public static boolean isItem(String code) {
    return ITEM_BY_CODE.containsKey(code);
  }

  public static boolean isReason(String code) {
    return REASON_BY_CODE.containsKey(code);
  }

  /** 一项驳回（码 + 补充说明），给 {@link #summary} 用 */
  public record Entry(String item, String reasonCode, String reasonText) {}

  /**
   * 总原因：按驳回项的清单顺序，"项：原因（补充说明）"，中文用"；"、英文用"; "连。{@code withText} 为 false 时不带补充说明（审批单的驳回原因，
   * 补充说明在 {@code kyc_reject_item} 里，审批单只记码的翻译，长度可控）。不认识的码原样写（旧数据）。
   */
  public static String summary(List<Entry> entries, String lang, boolean withText) {
    boolean zh = !"en".equals(lang);
    List<Entry> sorted = new ArrayList<>(entries);
    List<String> order = ITEMS.stream().map(Label::code).toList();
    sorted.sort((a, b) -> Integer.compare(rank(order, a.item()), rank(order, b.item())));
    StringBuilder sb = new StringBuilder();
    for (Entry e : sorted) {
      if (!sb.isEmpty()) sb.append(zh ? "；" : "; ");
      sb.append(label(ITEM_BY_CODE, e.item(), zh)).append(zh ? "：" : ": ").append(label(REASON_BY_CODE, e.reasonCode(), zh));
      if (withText && e.reasonText() != null && !e.reasonText().isBlank()) sb.append(zh ? "（" : " (").append(e.reasonText().strip()).append(zh ? "）" : ")");
    }
    return sb.toString();
  }

  private static int rank(List<String> order, String code) {
    int i = order.indexOf(code);
    return i < 0 ? order.size() : i;
  }

  private static String label(Map<String, Label> m, String code, boolean zh) {
    Label l = code == null ? null : m.get(code);
    if (l == null) return code == null ? "" : code;
    return zh ? l.zh() : l.en();
  }
}
