-- V002：task 补时间戳（V001 漏了 finished_at，RunStore.finish 需要它）
BEGIN;
ALTER TABLE task ADD COLUMN IF NOT EXISTS started_at timestamptz;
ALTER TABLE task ADD COLUMN IF NOT EXISTS finished_at timestamptz;
COMMIT;