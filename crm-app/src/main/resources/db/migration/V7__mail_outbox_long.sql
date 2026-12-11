-- 第 1 批 D3b（PR #19 测试审查 🔴1）：发件箱装不下长邮件。
-- 一封信 = 中文 + 英文，主题 = 中文主题 + " / " + 英文主题（变量展开后每种语言最多 1000 字，TemplateText.RENDERED_SUBJECT_MAX）→ 最多 2003 字，超过 subject VARCHAR(200)；
-- 正文每种语言最多 20000 字（TemplateText.RENDERED_BODY_MAX），按 utf8mb4 最坏 4 字节算会超过 body TEXT（65,535 字节）。超了整笔业务（重置 2FA、新建员工、邀请……）500。
-- 2026-12-11 Amos 同意（回复"都按默认"）：直接把两列放宽，不再另加 subject_long / body_long 两列。
--   check-migrations 为此开了一个窄口子：只许 mail_outbox 只放宽的 MODIFY（不缩小、不改能否为空、不改默认值和字符集）。
--   V7 还没合进 staging，这一版是原地改的：本机跑过本 PR 更早提交（有 subject_long / body_long 两列）的库要清库重建。
-- 两个 MODIFY 在同一条 ALTER 里：MySQL 8 的 DDL 是原子的，失败了两列都不变。
ALTER TABLE mail_outbox
  MODIFY COLUMN subject VARCHAR(2100) NOT NULL COMMENT '中文主题 / 英文主题（变量展开后每种语言最多 1000 字）',
  MODIFY COLUMN body MEDIUMTEXT NULL COMMENT '发出后清空（验证码不长期留在库里，MG-10）；最多约 1600 万字节';
