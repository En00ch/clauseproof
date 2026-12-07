-- V003：issue 的唯一索引去掉 WHERE 条件
-- 原因：ON CONFLICT (task_id, item) 无法推断部分索引，需要写出同样的 WHERE；
-- 而 item 为 NULL 的行在普通唯一索引里本来就不算冲突，没必要用部分索引。
BEGIN;
DROP INDEX IF EXISTS uq_issue_task_item;
CREATE UNIQUE INDEX IF NOT EXISTS uq_issue_task_item ON issue (task_id, item);
COMMIT;