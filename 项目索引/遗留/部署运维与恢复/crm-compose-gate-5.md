<!-- 遗留（项目索引第 9 节）：crm-compose-gate#5 留下的（主流程通了以后再补，C166）。一个派工一个文件；审查留下的写进被审那个任务的文件 -->
<!-- split-index：这一行以下是原文 -->
### crm-compose-gate#5 留下的（#305 方案第 4 轮 B，主流程通了以后再补，C166）
| # | 事项 | 说明 |
|---|---|---|
| 1 | 【C 未修】容器回的文字原样打到 Amos 的终端 | 本 PR 只给 `update-compose` 的差别输出加了控制字符过滤（`safe_text`）。同类入口还有：crm-app 接口回的 `msg`（reset-2fa、admin-init、nightly、admin-ip、demo-seed 等的"✗ 没有…（原因）"）、mt5-sim 回的状态。镜像被攻破时能往终端写 ESC / OSC 52（改剪贴板、藏字）。做法：`say` 打容器回的文字前统一过 `safe_text`，加一条机器检查（打印接口回的变量必须过滤）。不在本次主流程上，按 C166 先记 |
| 2 | 【D 未修】限量解压的 `max_length` 变异测不出 | `compose_label_decode` 去掉 `decompress(raw, omax + 1)` 的上限后，结果一样（解完整个炸弹再按长度拒），只是慢、占内存；现有用例测的是结果，测不出。可以加一条"10 MB 炸弹在 N 秒内被拒"的用例，但 CI 机器快慢不一，容易偶发红，先记 |
| 3 | 【C 未修】容器回的文字原样打到终端，加机器检查（#305 审查 crm-review#37 🟡2） | 第 1 条的后续：审查建议加机器检查，凡是把容器 / 接口回的文字打到终端的地方都要经 `safe_text`。本轮（crm-compose-gate#6）只让 tool-verify 打 GitHub 回的 status 时过了 `safe_text`（🟢3），机器检查不在这轮。重申（#305 review#37 同一来源再列，crm-fixlist#1 汇总时重写了一遍；不算出现次数，仍未修） |
| 4 | 【D 未修】用 `ulimit -v` 确定性地测限量解压的 `max_length`（#305 审查 crm-review#37 🟢2） | 第 2 条的做法：给解码那一步限内存，去掉上限的变异解 10 MB 炸弹时超限失败，就能测出来。本轮不做。重申（#305 review#37 同一来源再列，crm-fixlist#1 汇总时重写了一遍；不算出现次数，仍未修） |
