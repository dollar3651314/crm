package app.crm.testsupport;

import java.security.SecureRandom;

/**
 * 测试造的唯一名字（角色代码 / 名称等有唯一键、用例结束不删的行）。以前写 {@code System.nanoTime() % 100000}，只有 10 万种，
 * 同一个测试库连跑几轮就会撞唯一键（#223 本机连跑撞 alert_keeper_…；crm-lock-index-check#1 修）。
 * 这里给 12 位 base36 随机串（约 62 位），撞的概率可以忽略；role.code 是 varchar(32)，前缀不要超过 19 个字。
 */
public final class TestNames {
  private static final SecureRandom RANDOM = new SecureRandom();
  private static final String DIGITS = "0123456789abcdefghijklmnopqrstuvwxyz";

  private TestNames() {}

  /** 12 位小写字母和数字 */
  public static String suffix() {
    StringBuilder b = new StringBuilder(12);
    for (int i = 0; i < 12; i++) b.append(DIGITS.charAt(RANDOM.nextInt(DIGITS.length())));
    return b.toString();
  }
}
