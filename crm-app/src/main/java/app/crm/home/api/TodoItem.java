package app.crm.home.api;

import java.time.LocalDateTime;

/**
 * 首页的一条待办（第 1 批 D4-b）。中英两行文案由后端给，前端不拼业务句子。
 *
 * @param source 来源编号（{@link TodoSource#source()}），用例和前端按它认
 * @param titleZh 中文一行（含要办几件事）
 * @param titleEn 英文一行
 * @param dueUtc 截止时刻（UTC；没有截止是 null）。首页按它升序，过了就是"超时"标红（服务器判，见 HomeTodoService）
 * @param link 去处理的页面（后台前端的路由，不带 /admin 前缀）
 * @param actionZh 去处理的按钮上写什么（中文，原型 todos() 每条的第 3 项，例如"去审批中心领取"）；null = 前端写通用的"去处理"
 * @param actionEn 同上，英文
 */
public record TodoItem(String source, String titleZh, String titleEn, LocalDateTime dueUtc, String link, String actionZh, String actionEn) {
  /** 没有专门按钮文字的待办（前端写"去处理"） */
  public TodoItem(String source, String titleZh, String titleEn, LocalDateTime dueUtc, String link) {
    this(source, titleZh, titleEn, dueUtc, link, null, null);
  }
}
