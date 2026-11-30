-- +goose Up
ALTER TABLE matches ADD CONSTRAINT matches_status_valid CHECK (status IN (
 'CREATED','AWAITING_ACCEPTANCE','PREPARING','WAITING_FOR_PLAYERS',
 'PLAYING','FINALIZING','FINISHED','CANCELLED','TECHNICAL_FAILURE'
));
ALTER TABLE matches ADD CONSTRAINT matches_reason_valid CHECK (finish_reason IS NULL OR finish_reason IN (
 'NORMAL','PLAYER_DISCONNECTED','PLAYER_KICKED','PLAYER_FORFEITED','SERVER_FAILURE','MATCH_CANCELLED'
));
ALTER TABLE match_participants ADD CONSTRAINT match_participants_result_valid CHECK (result IS NULL OR result IN (
 'WIN','LOSS','TECHNICAL_WIN','TECHNICAL_LOSS','CANCELLED'
));
ALTER TABLE matches ADD CONSTRAINT matches_finished_at_valid CHECK (status <> 'FINISHED' OR (finished_at IS NOT NULL AND winner_id IS NOT NULL));
CREATE INDEX match_participants_recent_idx ON match_participants(player_id, match_id DESC);
CREATE INDEX matches_mode_finished_idx ON matches(mode_id, finished_at DESC) WHERE status='FINISHED';
CREATE INDEX game_servers_heartbeat_idx ON game_servers(status,last_heartbeat);
CREATE INDEX match_events_type_idx ON match_events(match_id,event_type,created_at DESC);

-- +goose Down
DROP INDEX match_events_type_idx;
DROP INDEX game_servers_heartbeat_idx;
DROP INDEX matches_mode_finished_idx;
DROP INDEX match_participants_recent_idx;
ALTER TABLE matches DROP CONSTRAINT matches_finished_at_valid;
ALTER TABLE match_participants DROP CONSTRAINT match_participants_result_valid;
ALTER TABLE matches DROP CONSTRAINT matches_reason_valid;
ALTER TABLE matches DROP CONSTRAINT matches_status_valid;
