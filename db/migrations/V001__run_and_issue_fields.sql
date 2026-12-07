-- V001：在既有 schema 上补齐"跑批/结论/复核"所需字段
--
-- 背景：库里已有 doc / page / task / task_step / issue / review 六张表，
-- 设计比后来临时提的方案更完整（task_step.idem_key 就是幂等键，page 已存页文本）。
-- 所以这里只做增量，不重建。
--
-- 设计原则：
--   1. 全部用 ADD COLUMN ... DEFAULT，对已有行安全（当前表为空，但迁移要能重复执行）
--   2. 幂等键放在 task 上：同一份文档 + 同一流水线版本只跑一次

BEGIN;

-- ── task：跑批的元信息 ─────────────────────────────────────────────
ALTER TABLE task ADD COLUMN IF NOT EXISTS pipeline_version text NOT NULL DEFAULT 'w6-1';
ALTER TABLE task ADD COLUMN IF NOT EXISTS kind text NOT NULL DEFAULT 'SINGLE';
ALTER TABLE task ADD COLUMN IF NOT EXISTS error text;
ALTER TABLE task ADD COLUMN IF NOT EXISTS calls integer NOT NULL DEFAULT 0;
ALTER TABLE task ADD COLUMN IF NOT EXISTS tokens integer NOT NULL DEFAULT 0;
ALTER TABLE task ADD COLUMN IF NOT EXISTS elapsed_ms integer NOT NULL DEFAULT 0;
ALTER TABLE task ADD COLUMN IF NOT EXISTS progress real NOT NULL DEFAULT 0;
ALTER TABLE task ADD COLUMN IF NOT EXISTS message text;

-- kind 只允许两种：单文档诊断 / 配对变更审查
ALTER TABLE task DROP CONSTRAINT IF EXISTS task_kind_check;
ALTER TABLE task ADD CONSTRAINT task_kind_check CHECK (kind IN ('SINGLE', 'PAIR'));

-- 幂等：同一组文档 + 同一流水线版本，只应有一个未失败的任务
CREATE UNIQUE INDEX IF NOT EXISTS uq_task_docs_version
    ON task (doc_ids, pipeline_version)
    WHERE status <> 'FAILED';

-- ── issue：结论的结构化字段 ────────────────────────────────────────
ALTER TABLE issue ADD COLUMN IF NOT EXISTS label text;
ALTER TABLE issue ADD COLUMN IF NOT EXISTS tier text;
ALTER TABLE issue ADD COLUMN IF NOT EXISTS votes text;
ALTER TABLE issue ADD COLUMN IF NOT EXISTS evidence_verified boolean NOT NULL DEFAULT false;

-- tier 只有两档：core 会报缺失，observe 只观察
ALTER TABLE issue DROP CONSTRAINT IF EXISTS issue_tier_check;
ALTER TABLE issue ADD CONSTRAINT issue_tier_check CHECK (tier IS NULL OR tier IN ('core', 'observe'));

-- 同一任务里同一清单项只应有一条结论
CREATE UNIQUE INDEX IF NOT EXISTS uq_issue_task_item
    ON issue (task_id, item) WHERE item IS NOT NULL;

-- ── review：人工驳回的补充说明 ────────────────────────────────────
-- 现有 reason_code 是枚举（FALSE_POSITIVE 等），但页面允许自由填写理由，
-- 所以补一个 note 存原话，枚举继续用于统计。
ALTER TABLE review ADD COLUMN IF NOT EXISTS note text;

-- 驳回必须给理由：原来只认 reason_code，现在 note 也算
ALTER TABLE review DROP CONSTRAINT IF EXISTS reject_needs_reason;
ALTER TABLE review ADD CONSTRAINT reject_needs_reason
    CHECK (action <> 'REJECT' OR reason_code IS NOT NULL OR (note IS NOT NULL AND note <> ''));

COMMIT;
