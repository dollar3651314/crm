package app.crm.common.trace;

import org.springframework.boot.task.ThreadPoolTaskSchedulerCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 所有 {@code @Scheduled} 任务都在调度器线程上跑：给调度器加任务装饰，跑的期间 {@link CallOrigin#current()} = {@link CallOrigin#JOB}。
 * <p>调度器有 4 个线程（{@code spring.task.scheduling.pool.size}，crm-batch-b#1，crm-sync-stale-1 第 6 条），不同任务会同时跑；同一个任务是
 * fixedDelay，上一轮没完不会再起一轮。逐个核对过，没有任务靠"单线程不会同时跑"防并发——这些代码本来就要和请求线程、回调、
 * 别的实例同时跑：
 * <ul>
 *   <li>MT5 账号同步：{@code MtSyncService} 的 AtomicBoolean 互斥（和后台"立即同步"同一把），撞上就跳过这一轮；</li>
 *   <li>开户、改杠杆的补发 / 超时：条件更新认领 + 锁客户行（和"提交后发送"本来就会同时跑）；</li>
 *   <li>出金付款三个任务、划转两个任务、恢复确认后执行：按单行锁 / 条件更新（契约 C、D：回调和查询并发只结算一次），恢复确认后执行另有租约；</li>
 *   <li>算佣：{@code job_lease} 租约；夜间链：按天的租约（{@code NightlyChainService#kick} 另起的一轮也一样）；日结只预建日闸（INSERT … ON DUPLICATE KEY）；
 *       业绩日表"两轮同时跑结果一样"；</li>
 *   <li>提醒、汇总信、再提醒、对账差异释放 / 提醒、审批超时释放：条件更新 / 行锁（多实例设计）；发信：条件更新认领；</li>
 *   <li>运行监控计数、拒绝审计攒批：ConcurrentHashMap（请求线程本来就在写），两处同时 flush 也不丢；时钟样本在库里。</li>
 * </ul>
 * 新加定时任务时同样不能假设"同一时间只有我在跑"。
 */
@Configuration
class JobOriginConfig {
  @Bean
  ThreadPoolTaskSchedulerCustomizer jobOriginDecorator() {
    return scheduler -> scheduler.setTaskDecorator(CallOrigin::asJob);
  }
}
