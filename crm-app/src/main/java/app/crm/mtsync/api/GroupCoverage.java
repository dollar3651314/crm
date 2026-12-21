package app.crm.mtsync.api;

/**
 * 某个 MT5 组配没配返佣（第 5 批 B5-5：新增用户组、客户被移进的组、开户的组没配 → 提醒"未配返佣"，R-08-13、AC-03-07、AC-08-52）。
 * 由返佣模块实现（方案在 rebate），同步、开户只经这里问，不读方案表。
 */
public interface GroupCoverage {
  /** 现在生效的方案版本里有没有这个组的格子（任一方案有就算配了；格子里额度没填另由算佣按"链 × 格子"提醒） */
  boolean configured(String group);
}
