<!-- 遗留（项目索引第 9 节）：crm-compose-gate#6 留下的（主流程通了以后再补，C166；crm-fixlist#1 汇总写入，2027-01-01）。一个派工一个文件；审查留下的写进被审那个任务的文件 -->
<!-- split-index：这一行以下是原文 -->
### crm-compose-gate#6 留下的（#305 审查 crm-review#39 与 12-31 测试服现场）
| 来源 | 内容 | 现在 |
|---|---|---|
| #305 审查 crm-review#39 🟡 | 【B 已修】工具版本号该升时没有机器检查，可能漏升。**已做（crm-batch-b#1，"安全相关"范围主会话 01-01 定）**：`scripts/paste-block.test.mjs` ⑩ 按函数 / 顶格变量比目标分支：下载、校验、update-compose、备份和恢复、safe_text、sudo 和权限这些改了而 TOOL_SERIAL 没升就红（已修：#333）。`TOOL_SERIAL` 靠人记。`scripts/paste-block.test.mjs` 只保证它正好一行、不比目标分支小；安全相关的改动（门禁、校验、tool-verify 本身）要不要加 1 靠人记。两个 PR 用同一个序号的窗口期里，新修的漏洞和旧版同号，tool-verify 挡不住换回同号的旧工具 | 待排期：候选做法是改了 `deploy/crm` 里门禁 / 校验 / tool-verify 相关函数而 `TOOL_SERIAL` 没变就报（要先定"安全相关"怎么机器判断） |
| 12-31 测试服现场 | 【C 未修】测试服上 `sudo crm` 报找不到命令，要写全路径 `sudo /opt/crm/crm`。原因推断是 `/opt/crm` 不在 sudo 的 `secure_path` 里（未核实）；项目地图、运维手册、工具打印的提示里有写成 `sudo crm …` 的地方，要写明全路径 | 待排期：文档和工具提示统一写 `sudo /opt/crm/crm …`（或安装时放一个 `/usr/local/sbin/crm` 链接，要另定） |
| #305（crm-compose-gate#5 后续） | 【C 未修】第一次 `update-compose` 时没有安装记录（`.compose.sha256` 是这个功能之后才写的），一律按"不知道装的是哪一版"处理，必须加 `--overwrite-local`。首次过渡的步骤（先 `--diff` 看差别、确认本机没手工改过、再 `--overwrite-local --confirm`）没写进文档 | 待排期：写进项目地图"更新编排文件"一节和运维手册 |
| #305 审查 crm-review#39 🟡2 | 【B 已修】第一次换工具没有安全的过渡步骤。**已做（crm-batch-b#1）**：运维手册"发布和回滚"一节加"第一次换成带 tool-verify 的工具"五步（自己电脑上定提交号（含没有仓库时怎么 clone）、按同一提交的项目地图核校验值和版本号、服务器上下载核对、备份替换、用新工具 tool-verify 再核一遍），项目地图"更新工具"指过去（已修：#330）。测试服上现装的旧工具没有 `tool-verify` 子命令，第一次只能照旧提示里的 curl 做，而那条 curl 用的是镜像标签里的值（不可信）；项目地图、运维手册都没写第一次过渡的步骤。和"第一次 update-compose 要加 --overwrite-local"不是同一件事 | 待排期：写第一次过渡的步骤（例如按项目地图里记的校验值人工下载核对新工具，不照标签里的值） |
| #305 审查 crm-review#39 🟢1 | 【C 未修】离线人工核对第 ① 步默认自己电脑上已有仓库的 clone，没写 clone 怎么来 | 待排期：补一句 clone 的做法 |
| #333 审查 crm-review#54 🟡4 | 【C 未修】升 TOOL_SERIAL 的检查（paste-block ⑩）比之前先去掉所有以 # 开头的行，heredoc 里有意义的 # 行（例如写进 sudoers、systemd 单元里的内容）改了查不出来。**#333 复审 crm-review#62 起**：名单里的函数另按 bash 的 `declare -f` 比，heredoc 正文（含 # 行）在里面，这部分已能查出；文字比对那一层仍去掉 # 行 | 区分"bash 注释"和"heredoc 正文"要解析 heredoc 边界；待排期 |
| #333 审查 crm-review#54 🟢3 | 【C 未修】`crm loadtest run --out=路径`（带等号的写法）不走新的路径核对和拷贝逻辑 | 参数解析统一支持 `--opt=值`，或明确拒绝带等号的写法；待排期 |
| #333 复审 crm-review#62 | 【C 未修】升 TOOL_SERIAL 的检查仍拦不了的几类：① 名单里的函数调用的名单外小函数（say、run、crm_dc、json_obj、env_value…）改了不要求升；② 名单外函数在运行时给名单函数要用的全局变量赋值——只拦了"原来只在顶格赋值的常量"，RESTORE_*、LOADTEST_OUT 这类本来就在函数里赋值的运行时变量不拦；③ 名单外函数里的 python / 容器里跑的 bash 文字；④ 调用时才拼出来的命令名（"$cmd" …） | ① 可以按调用关系把被名单函数调用的函数也列进名单（名单会大很多，要改 TOOL_SERIAL 的次数也多）；待排期、要主会话定范围 |
