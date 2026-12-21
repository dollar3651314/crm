package app.crm.alert.api;

import java.util.List;

/** 提醒邮箱某一类现在的收件人（别的模块发提醒邮件用，B147 时钟告警起；只读，普通读） */
public interface AlertRecipients {
  /** 这一类的收件地址（小写，按添加先后）；一个都没有返回空列表 */
  List<String> emailsOf(AlertCategory category);
}
