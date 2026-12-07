-- V004：issue 区分"问题类别"与"判定强度"
-- 原设计 type 只允许 MISSING/THRESHOLD/CONFLICT（问题类别），
-- 但缺失检查产的是三档判定 MISSING/SUSPECT/PRESENT。
-- 把三档放进 verdict，type 仍然表示类别。
BEGIN;
ALTER TABLE issue ADD COLUMN IF NOT EXISTS verdict text;
ALTER TABLE issue DROP CONSTRAINT IF EXISTS issue_verdict_check;
ALTER TABLE issue ADD CONSTRAINT issue_verdict_check
    CHECK (verdict IS NULL OR verdict IN ('MISSING', 'SUSPECT', 'PRESENT'));
COMMIT;