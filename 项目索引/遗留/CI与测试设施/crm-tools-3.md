<!-- 遗留（项目索引第 9 节）：crm-tools#3 留下的（#354 审查 crm-review#89 的 🟢，下次碰 scripts/check-log-scan.mjs 时顺手改）。一个派工一个文件；审查留下的写进被审那个任务的文件 -->
<!-- split-index：这一行以下是原文 -->
### crm-tools#3 留下的（#354 审查 crm-review#89 🟢，原文照录）
| # | 事项 | 说明 |
|---|---|---|
| 1 | 【C 未修】`check-log-scan` 认不全"清空"和"存下"：cp /dev/null、mv 不算清空；只追加 stderr、只存 --tail 也当存全了 | 审查原文："存下后用 cp /dev/null <文件> 清空，或用 mv 挪走，不算清空；只追加了 stderr（docker logs X 2>> 文件）……其实没存下；只存了 --tail 5，也当成存全了" |
| 2 | 【C 未修】`check-log-scan` 提示文字里的命令会误拦；文件开头"拦不了"写错了两项 | 审查原文："提示文字里出现命令，比如 echo \"…docker compose -p crm up -d crm-app 重起\"……会误拦"；"文件开头把 sh -c '…' 和 here-doc 列为'拦不了'，实测其实都拦住了……说明写错了" |
| 3 | 【C 未修】`check-log-scan` 先读后清空也会被报：最后判定用的是"最终有没有被清空" | 审查原文："先读后清空也会被报……最后判定用的是'最终有没有被清空'，不是'读的时候有没有被清空'" |
