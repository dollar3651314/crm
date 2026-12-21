package app.crm.payment.api;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

/**
 * 第 6 批 B6-4：crm ↔ TopUP 入金对账要用的"TopUP 那边 D 日到了什么、crm 入没入账"（recon 模块只依赖 payment 的 api 包）。
 * 实现在 {@code app.crm.payment.deposit.TopUpArrivalsService}。
 *
 * <p>TG-2 没上线，TopUP 只能按客户查（技术方案 5.8 方案 B、AC-13-03）：逐个有入金地址的客户查到账列表，留下到账时刻落在 D 日的；
 * 某个客户查失败（TopUP 不通、回 5xx）就跳过、不判，记进 {@link Day#failedCustomers}，覆盖 = 查成功的客户数 / 全部客户数。
 * TopUP 没配地址 / 密钥（测试环境、staging 现在这样）时每个客户都算查失败，覆盖 0 / N，不出差异。
 *
 * <p>"crm 入没入账"按（链、交易哈希）找已接受的入金回调（含补单那一行），不按事件号：到账回调的事件号由 TopUP 生成，和到账编号无关
 * （和补漏扫描 {@code TopUpReconScan} 同一个口径）。只读，不加锁、不写。
 */
public interface TopUpArrivals {
  /**
   * TopUP 的一笔到账。
   *
   * @param depositId TopUP 到账编号（差异的关联号，和补漏扫描同一个唯一键）
   * @param amountRaw TopUP 实付原文（不取舍）
   * @param fundTxId crm 入这笔的入金单（没入为 null）
   * @param bookedAmount crm 入账金额（到分；没入为 null）
   */
  record Arrival(long customerId, String depositId, String chain, String txid, String amountRaw, Instant at, Long fundTxId, BigDecimal bookedAmount) {}

  /** D 日的到账：查成功的客户数、全部客户数（有入金地址的）、查失败的客户 */
  record Day(List<Arrival> arrivals, int customersOk, int customersTotal, List<Long> failedCustomers) {}

  Day arrivals(LocalDate serverDay);
}
