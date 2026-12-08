-- +goose Up
-- A revoked credential stays recorded for forensic attribution and cannot be
-- reactivated by heartbeat, registration or match state callbacks.
ALTER TABLE game_servers ADD COLUMN revoked_at timestamptz;

-- +goose Down
ALTER TABLE game_servers DROP COLUMN revoked_at;
