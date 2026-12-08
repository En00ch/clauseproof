-- V007：配对结论入库
--
-- 之前配对结果只落 reports/web/pair-*.json：查不了历史、统计不了，
-- 文件丢了结果就没了。这里按"主题"存，一个主题一行。
--
-- 和 issue 表的区别：issue 是"某清单项缺不缺"，pair_topic 是
-- "某主题改没改、改完还剩什么风险"。结构不同，不合并。
CREATE TABLE IF NOT EXISTS pair_topic (
  topic_id      uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  task_id       uuid NOT NULL REFERENCES task(task_id) ON DELETE CASCADE,
  topic         text NOT NULL,
  verdict       text NOT NULL,          -- CONFLICT / MODIFIED / NEW / IRRELEVANT
  reason        text,
  risk          text,
  caveat        text,
  votes         text,
  unanimous     boolean NOT NULL DEFAULT true,
  main_count    int NOT NULL DEFAULT 0,
  supp_count    int NOT NULL DEFAULT 0,
  main_page     int,
  main_quote    text,
  supp_page     int,
  supp_quote    text,
  agent_answer  text,                   -- 调查循环的结论（可能为空）
  agent_trigger text,
  agent_steps   int NOT NULL DEFAULT 0,
  created_at    timestamptz NOT NULL DEFAULT now(),
  UNIQUE (task_id, topic)
);

CREATE INDEX IF NOT EXISTS idx_pair_topic_task ON pair_topic (task_id);
