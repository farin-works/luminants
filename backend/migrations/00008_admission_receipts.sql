-- +goose Up
-- A Redis permit can be consumed only once; its successful server verification
-- must leave a durable record before player-connected is accepted.
CREATE TABLE match_admissions (
  match_id uuid NOT NULL,
  player_id uuid NOT NULL,
  server_id uuid NOT NULL REFERENCES game_servers(id),
  ely_uuid uuid NOT NULL,
  verified_at timestamptz NOT NULL DEFAULT clock_timestamp(),
  PRIMARY KEY(match_id,player_id),
  FOREIGN KEY(match_id,player_id) REFERENCES match_participants(match_id,player_id)
);
CREATE INDEX match_admissions_server_idx ON match_admissions(server_id,verified_at DESC);

-- +goose Down
DROP TABLE match_admissions;
