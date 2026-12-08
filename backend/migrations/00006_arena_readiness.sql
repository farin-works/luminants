-- +goose Up
-- Existing unlocked slots require explicit confirmation from their server
-- before the scheduler can assign them after an API upgrade/restart.
ALTER TABLE arenas ALTER COLUMN status SET DEFAULT 'DISABLED';
UPDATE arenas SET status='DISABLED' WHERE status='AVAILABLE';

-- Older versions permitted duplicate names. Preserve all IDs and reservations,
-- giving legacy duplicates unique names before enforcing idempotent registration.
WITH duplicates AS (
  SELECT id, row_number() OVER (PARTITION BY server_id,mode_id,name ORDER BY id) AS position
  FROM arenas
)
UPDATE arenas a SET name=left(a.name,25)||'-'||a.id::text
FROM duplicates d WHERE d.id=a.id AND d.position>1;
CREATE UNIQUE INDEX arenas_server_mode_name_unique ON arenas(server_id,mode_id,name);

-- +goose Down
DROP INDEX arenas_server_mode_name_unique;
ALTER TABLE arenas ALTER COLUMN status SET DEFAULT 'AVAILABLE';
