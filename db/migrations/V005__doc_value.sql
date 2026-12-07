-- V005：字段抽取结果单独存一张表
--
-- 为什么不存在 issue 里：issue 是"问题"，字段是"事实"。
-- 一张干净文档会抽出 3-5 个字段却 0 条问题；混在一起会让"没问题"看起来像"没数据"。
CREATE TABLE IF NOT EXISTS doc_value (
  value_id      uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  doc_id        uuid NOT NULL REFERENCES doc(doc_id) ON DELETE CASCADE,
  field         text NOT NULL,
  value         text,
  kind          text,              -- WRITTEN / DERIVED
  status        text,              -- OK / UNVERIFIED / NOT_FOUND / ERROR
  source        text,              -- MODEL / RULE
  page          integer,
  start_incl    integer,
  end_incl      integer,
  quote         text,
  created_at    timestamptz NOT NULL DEFAULT now(),
  UNIQUE (doc_id, field)
);

CREATE INDEX IF NOT EXISTS idx_doc_value_doc ON doc_value (doc_id);
