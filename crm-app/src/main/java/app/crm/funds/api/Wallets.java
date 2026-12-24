package app.crm.funds.api;

import java.math.BigDecimal;

/**
 * 钱包（说明书 30 的 3.10；技术方案 5.3 的五个函数在第 4 批）。本批只做两件事：注册时建两个钱包（主、佣金）各 0.00，
 * 以及给门户显示余额。改余额只有 5.3 的五个函数能做，别的模块不直接 UPDATE（表上的检查约束也拦负数和冻结大于余额）。
 */
public interface Wallets {
  String MAIN = "MAIN";
  String COMMISSION = "COMMISSION";

  /** 注册时建主钱包、佣金钱包，各 0.00（AC-01-01）。重复调用不报错（幂等，AC-01-58 的并发注册只有一条路径会走到） */
  void createBoth(long customerId);

  /**
   * 入账事务之前（事务外）确保两个钱包都在：都在就什么都不做（不加锁、不写）；缺了才 {@link #createBoth}，每句单独提交。
   * 在事务里调直接抛错（crm-wallet-odku-deadlock#1：事务里 ODKU 撞已有钱包会在钱包主键 supremum 上留锁，两个事务的第二句 ODKU 互等 → 1213；
   * 都在时也不 ODKU，否则 ODKU 的外键检查要等客户行锁、和排队顺序搅在一起）
   */
  void ensureBoth(long customerId);

  /** 两个钱包的余额；没建返回 0.00 */
  BigDecimal balance(long customerId, String kind);
}
