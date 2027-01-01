<!-- 遗留（项目索引第 9 节）：crm-e2e-redis137#2 留下的。一个派工一个文件；审查留下的写进被审那个任务的文件 -->
<!-- split-index：这一行以下是原文 -->
### crm-e2e-redis137#2 留下的
| 来源 | 内容 | 现在 |
|---|---|---|
| crm-e2e-redis137#2 | 【B 已修】压测开头清登录限次仍 exec 进 redis 容器。`scripts/loadtest/run.mjs` 开头清 `rl:*` 仍是 `docker exec <redis> sh -c "redis-cli --scan … \| xargs -r redis-cli del"`，和 e2e 那次 137 同一个风险（压测时 redis 更满，更容易碰上限）；派工只让改 e2e 用到的 | **已修（#338，crm-batch-b#1；#327 的 prod-mainflow 真的碰上一次，主会话 01-01 升 B 档）**：改成 `clearRateLimits`——在 redis 所在网络上起一次性容器（redis 自己的镜像 ID、不拉取）跑 `EVAL` 清 `rl:*`，回的不是整数就抛错；`scripts/loadtest.test.mjs` 断言不再 exec。**真的碰上了（第 1 次，证实）**：#327 合 staging 后那次 CI 的 prod-mainflow（job 结尾 `crm-redis-1 OOMKilled=true`）在"压到一半按 Ctrl-C"这一步，`run.mjs` 清 `rl:*` 报 `Command failed`、k6 没起来就退出，主流程判失败；同一份 staging 合进 #331 那次是绿的（crm-batch-b#1 记） |
| #241 审查 🟡3（crm-e2e-redis137-review#1） | 【D 不改】redis 容器的健康检查 `redis-cli ping`（compose 里每 5 秒一次）也是在容器里起进程、算在 10 MB 上限里；和 exec 清理同一个风险，只是进程小、时间短 | 不改（主会话定），记着：redis 再出 OOMKilled 时先看是不是健康检查那一刻 |
