-- +goose Up
-- Isolated synthetic participants. No identity provider credentials are issued
-- and no TEST match may contribute to public ratings or leaderboards.
ALTER TABLE players ADD COLUMN is_synthetic boolean NOT NULL DEFAULT false;
ALTER TABLE matches ADD COLUMN scope text NOT NULL DEFAULT 'RANKED' CHECK(scope IN ('RANKED','TEST'));
CREATE INDEX matches_scope_status_idx ON matches(scope,status,created_at);
ALTER TABLE arenas ADD COLUMN is_test boolean NOT NULL DEFAULT false;
CREATE INDEX arenas_test_allocation_idx ON arenas(server_id,mode_id,is_test,status);

CREATE TABLE dev_test_bots(
  player_id uuid PRIMARY KEY REFERENCES players(id),
  mode_id text NOT NULL REFERENCES game_modes(id),
  region text NOT NULL,
  behavior text NOT NULL CHECK(behavior IN ('passive','basic','forfeit','disconnect')),
  expires_at timestamptz NOT NULL,
  created_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX dev_test_bots_expiry_idx ON dev_test_bots(expires_at);
CREATE TABLE dev_test_requests(
  request_id uuid PRIMARY KEY,
  fingerprint bytea NOT NULL CHECK(octet_length(fingerprint)=32),
  bot_id uuid NOT NULL REFERENCES dev_test_bots(player_id),
  match_id uuid REFERENCES matches(id),
  created_at timestamptz NOT NULL DEFAULT now()
);
CREATE TABLE dev_test_queue (
  player_id uuid PRIMARY KEY REFERENCES players(id),
  mode_id text NOT NULL REFERENCES game_modes(id),
  region text NOT NULL,
  synthetic boolean NOT NULL,
  joined_at timestamptz NOT NULL DEFAULT clock_timestamp(),
  expires_at timestamptz NOT NULL
);
CREATE INDEX dev_test_queue_match_idx ON dev_test_queue(mode_id,region,synthetic,joined_at)
  WHERE expires_at IS NOT NULL;

-- +goose Down
DROP TABLE dev_test_queue;
DROP TABLE dev_test_requests;
DROP TABLE dev_test_bots;
DROP INDEX arenas_test_allocation_idx;
ALTER TABLE arenas DROP COLUMN is_test;
DROP INDEX matches_scope_status_idx;
ALTER TABLE matches DROP COLUMN scope;
ALTER TABLE players DROP COLUMN is_synthetic;
