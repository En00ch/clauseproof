-- V006：issue 补 reason
-- 结论的"为什么这么判"此前没地方存：页面只能显示引文，看不到解释。
BEGIN;
ALTER TABLE issue ADD COLUMN IF NOT EXISTS reason text;
COMMIT;