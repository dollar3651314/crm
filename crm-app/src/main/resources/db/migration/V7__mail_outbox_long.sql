-- 第 1 批 D3b（PR #19 测试审查 🔴1）：发件箱装不下长邮件。
-- 一封信 = 中文 + 英文，主题 = 中文主题 + " / " + 英文主题（各最多 200 字）+ 变量展开，会超过 subject VARCHAR(200)；
-- 正文两种语言各最多 4000 字 + 变量展开（保存时按"每个变量都取最长的值"限制在每种语言 20000 字以内，TemplateText.RENDERED_*_MAX），
-- 按 utf8mb4 最坏 4 字节算会超过 body TEXT（65,535 字节）。超了整笔业务（重置 2FA、新建员工、邀请……）500。
-- 迁移检查只许"加"不许"改列"（MODIFY 不在白名单），所以加两列 MEDIUMTEXT（最多约 1600 万字节）：
--   装得下原来的列就照旧写 subject / body（原来的读法、测试都不变）；装不下的写进 subject_long / body_long，subject 里放截短的前 200 字（列表、排查用），body 留空。
--   发送任务读 COALESCE(subject_long, subject)、COALESCE(body_long, body)；发出后两个正文列都清空（验证码不长期留在库里，MG-10）。
ALTER TABLE mail_outbox
  ADD COLUMN subject_long MEDIUMTEXT NULL COMMENT '主题超过 200 字时的全文（subject 里是截短的前 200 字）',
  ADD COLUMN body_long MEDIUMTEXT NULL COMMENT '正文超过 TEXT（65,535 字节）时的全文（body 为空）；发出后清空';
