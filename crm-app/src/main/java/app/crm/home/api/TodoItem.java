package app.crm.home.api;

/**
 * 首页的一条待办（任务书 D4-b）。中英两行文案由后端给，前端不拼业务句子。
 *
 * @param source 来源编号，如 {@code APPROVAL}
 * @param titleZh 中文一行（含要办几件事）
 * @param titleEn 英文一行
 * @param dueAt 截止时间（墙钟字符串，没有截止就是 null）；首页按它升序，超过它是"超时"标红
 * @param link 点进去的路径（前端只认自己路由表里有的）
 * @param level 严重程度：{@code INFO}/{@code WARN}（WARN 用红点，只给"必须今天处理"的）
 */
public record TodoItem(String source, String titleZh, String titleEn, String dueAt, String link, String level) {
  public static final String INFO = "INFO";
  public static final String WARN = "WARN";

  public static TodoItem of(String source, String titleZh, String titleEn, String dueAt, String link) {
    return new TodoItem(source, titleZh, titleEn, dueAt, link, INFO);
  }
}
