-- crm-async-dispatch#1（#273 审查 🟡1，主会话 12-30 定 a）：出金发 TopUP 改成提交后交给发送线程，进程重启 / 队列满丢了的由定时扫描补发。
-- 发之前用条件更新"抢"这一单（UPDATE … SET dispatch_at_utc = 现在 WHERE … AND (dispatch_at_utc IS NULL OR dispatch_at_utc < 现在 - 2 分钟)），
-- 抢到才发；发完（不管结果）清回 NULL。发送线程和扫描同时到也只有一个发 HTTP；发到一半进程挂了，2 分钟后扫描再抢。
-- 迁移号：staging 最大号 + 1（scripts/check-migration-order.mjs 不许缺号）；开着的 #271 也用 V73，后合的那个改名（Flyway 没开 outOfOrder，先合先占）。
ALTER TABLE fund_tx ADD COLUMN dispatch_at_utc DATETIME(3) NULL COMMENT '出金发 TopUP 的发送抢占时刻（UTC）：发送中非空，发完清回 NULL（crm-async-dispatch#1）' AFTER sent_at_utc;
