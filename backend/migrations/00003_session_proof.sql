-- +goose Up
-- Invalidate sessions issued before this migration; their external proof age
-- cannot be established. Fresh login obtains a new proof deadline.
ALTER TABLE auth_sessions ADD COLUMN proof_expires_at timestamptz NOT NULL DEFAULT now();
CREATE INDEX auth_sessions_proof_expiry_idx ON auth_sessions(proof_expires_at) WHERE revoked_at IS NULL;

-- +goose Down
DROP INDEX auth_sessions_proof_expiry_idx;
ALTER TABLE auth_sessions DROP COLUMN proof_expires_at;
