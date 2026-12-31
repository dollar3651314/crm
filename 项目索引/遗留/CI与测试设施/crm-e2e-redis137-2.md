<!-- 遗留（项目索引第 9 节）：crm-e2e-redis137#2 留下的。一个派工一个文件；审查留下的写进被审那个任务的文件 -->
<!-- split-index：这一行以下是原文 -->
### crm-e2e-redis137#2 留下的
| 来源 | 内容 | 现在 |
|---|---|---|
| crm-e2e-redis137#2 | 【D 未修】`scripts/loadtest/run.mjs` 开头清 `rl:*` 仍是 `docker exec <redis> sh -c "redis-cli --scan … \| xargs -r redis-cli del"`，和 e2e 那次 137 同一个风险（压测时 redis 更满，更容易碰上限）；派工只让改 e2e 用到的 | 待定：要不要也改成同网络一次性容器 |
| #241 审查 🟡3（crm-e2e-redis137-review#1） | 【D 不改】redis 容器的健康检查 `redis-cli ping`（compose 里每 5 秒一次）也是在容器里起进程、算在 10 MB 上限里；和 exec 清理同一个风险，只是进程小、时间短 | 不改（主会话定），记着：redis 再出 OOMKilled 时先看是不是健康检查那一刻 |
