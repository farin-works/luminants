-- +goose Up
CREATE TABLE players (
 id uuid PRIMARY KEY DEFAULT gen_random_uuid(), nickname text NOT NULL CHECK (length(nickname) BETWEEN 1 AND 64), country_code char(2), account_status text NOT NULL DEFAULT 'ACTIVE' CHECK (account_status IN ('ACTIVE','SUSPENDED','BANNED')), last_seen_at timestamptz NOT NULL DEFAULT now(), created_at timestamptz NOT NULL DEFAULT now(), updated_at timestamptz NOT NULL DEFAULT now()
);
CREATE TABLE auth_identities (
 id uuid PRIMARY KEY DEFAULT gen_random_uuid(), player_id uuid NOT NULL REFERENCES players(id), provider text NOT NULL, provider_user_id text NOT NULL, created_at timestamptz NOT NULL DEFAULT now(), UNIQUE(provider,provider_user_id)
);
CREATE INDEX auth_identities_player_idx ON auth_identities(player_id);
CREATE TABLE auth_sessions (
 id uuid PRIMARY KEY DEFAULT gen_random_uuid(), player_id uuid NOT NULL REFERENCES players(id), token_hash bytea NOT NULL UNIQUE CHECK (octet_length(token_hash)=32), expires_at timestamptz NOT NULL, revoked_at timestamptz, last_seen_at timestamptz NOT NULL DEFAULT now(), created_at timestamptz NOT NULL DEFAULT now(), CHECK(expires_at>created_at)
);
CREATE INDEX auth_sessions_player_idx ON auth_sessions(player_id);
CREATE INDEX auth_sessions_expiry_idx ON auth_sessions(expires_at) WHERE revoked_at IS NULL;
CREATE TABLE game_modes (
 id text PRIMARY KEY, name text NOT NULL, best_of integer NOT NULL CHECK(best_of>0 AND best_of%2=1), k_factor integer NOT NULL DEFAULT 32 CHECK(k_factor>0), enabled boolean NOT NULL DEFAULT true
);
CREATE TABLE seasons (
 id uuid PRIMARY KEY DEFAULT gen_random_uuid(), name text NOT NULL, starts_at timestamptz NOT NULL, ends_at timestamptz, status text NOT NULL CHECK(status IN ('PLANNED','ACTIVE','ENDED')), CHECK(ends_at IS NULL OR ends_at>starts_at)
);
CREATE UNIQUE INDEX seasons_active_idx ON seasons(status) WHERE status='ACTIVE';
CREATE TABLE player_ratings (
 player_id uuid NOT NULL REFERENCES players(id), mode_id text NOT NULL REFERENCES game_modes(id), season_id uuid NOT NULL REFERENCES seasons(id), elo integer NOT NULL DEFAULT 1000 CHECK(elo>=0), matches_played integer NOT NULL DEFAULT 0 CHECK(matches_played>=0), wins integer NOT NULL DEFAULT 0 CHECK(wins>=0), losses integer NOT NULL DEFAULT 0 CHECK(losses>=0), updated_at timestamptz NOT NULL DEFAULT now(), PRIMARY KEY(player_id,mode_id,season_id), CHECK(wins+losses<=matches_played)
);
CREATE INDEX ratings_leaderboard_idx ON player_ratings(mode_id,season_id,elo DESC,player_id) WHERE matches_played>=10;
CREATE TABLE game_servers (
 id uuid PRIMARY KEY DEFAULT gen_random_uuid(), credential_hash bytea NOT NULL UNIQUE CHECK(octet_length(credential_hash)=32), region text NOT NULL, address text NOT NULL, supported_modes text[] NOT NULL DEFAULT '{}', capacity integer NOT NULL CHECK(capacity>0), status text NOT NULL DEFAULT 'OFFLINE' CHECK(status IN ('ONLINE','OFFLINE','DRAINING')), last_heartbeat timestamptz, created_at timestamptz NOT NULL DEFAULT now()
);
CREATE TABLE arenas (
 id uuid PRIMARY KEY DEFAULT gen_random_uuid(), server_id uuid NOT NULL REFERENCES game_servers(id), mode_id text NOT NULL REFERENCES game_modes(id), status text NOT NULL DEFAULT 'AVAILABLE' CHECK(status IN ('AVAILABLE','RESERVED','OCCUPIED','DISABLED')), name text NOT NULL DEFAULT '', UNIQUE(id,server_id)
);
CREATE INDEX arenas_server_mode_idx ON arenas(server_id,mode_id,status);
CREATE TABLE matches (
 id uuid PRIMARY KEY DEFAULT gen_random_uuid(), mode_id text NOT NULL REFERENCES game_modes(id), season_id uuid NOT NULL REFERENCES seasons(id), status text NOT NULL, game_server_id uuid REFERENCES game_servers(id), winner_id uuid REFERENCES players(id), finish_reason text, accept_deadline timestamptz, created_at timestamptz NOT NULL DEFAULT now(), started_at timestamptz, finished_at timestamptz, UNIQUE(id,mode_id,season_id), CHECK(finished_at IS NULL OR started_at IS NULL OR finished_at>=started_at)
);
CREATE INDEX matches_status_idx ON matches(status,created_at);
CREATE TABLE match_participants (
 match_id uuid NOT NULL REFERENCES matches(id), player_id uuid NOT NULL REFERENCES players(id), accepted_at timestamptz, result text, elo_before integer CHECK(elo_before>=0), elo_after integer CHECK(elo_after>=0), PRIMARY KEY(match_id,player_id)
);
CREATE INDEX match_participants_player_idx ON match_participants(player_id,match_id);
ALTER TABLE matches ADD CONSTRAINT matches_winner_participant_fk FOREIGN KEY(id,winner_id) REFERENCES match_participants(match_id,player_id) DEFERRABLE INITIALLY DEFERRED;
CREATE TABLE match_events (
 id uuid PRIMARY KEY DEFAULT gen_random_uuid(), match_id uuid NOT NULL REFERENCES matches(id), event_type text NOT NULL, payload jsonb NOT NULL DEFAULT '{}', created_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX match_events_match_idx ON match_events(match_id,created_at);
CREATE TABLE rating_transactions (
 id uuid PRIMARY KEY DEFAULT gen_random_uuid(), match_id uuid NOT NULL, player_id uuid NOT NULL, mode_id text NOT NULL, season_id uuid NOT NULL, elo_before integer NOT NULL CHECK(elo_before>=0), elo_after integer NOT NULL CHECK(elo_after>=0), delta integer NOT NULL, created_at timestamptz NOT NULL DEFAULT now(), UNIQUE(match_id,player_id), FOREIGN KEY(match_id,player_id) REFERENCES match_participants(match_id,player_id), FOREIGN KEY(match_id,mode_id,season_id) REFERENCES matches(id,mode_id,season_id), FOREIGN KEY(player_id,mode_id,season_id) REFERENCES player_ratings(player_id,mode_id,season_id), CHECK(delta=elo_after-elo_before)
);
CREATE INDEX rating_transactions_player_idx ON rating_transactions(player_id,mode_id,season_id,created_at DESC);
CREATE TABLE arena_reservations (
 id uuid PRIMARY KEY DEFAULT gen_random_uuid(), match_id uuid NOT NULL UNIQUE REFERENCES matches(id), arena_id uuid NOT NULL REFERENCES arenas(id), starts_at timestamptz NOT NULL DEFAULT now(), expires_at timestamptz NOT NULL, released_at timestamptz, CHECK(expires_at>starts_at)
);
CREATE UNIQUE INDEX arena_reservations_active_idx ON arena_reservations(arena_id) WHERE released_at IS NULL;
CREATE TABLE player_sanctions (
 id uuid PRIMARY KEY DEFAULT gen_random_uuid(), player_id uuid NOT NULL REFERENCES players(id), type text NOT NULL, reason text NOT NULL DEFAULT '', start_at timestamptz NOT NULL DEFAULT now(), end_at timestamptz, revoked_at timestamptz, created_at timestamptz NOT NULL DEFAULT now(), CHECK(end_at IS NULL OR end_at>start_at)
);
CREATE INDEX player_sanctions_active_idx ON player_sanctions(player_id,start_at,end_at) WHERE revoked_at IS NULL;
CREATE TABLE reports (
 id uuid PRIMARY KEY DEFAULT gen_random_uuid(), reporter_id uuid NOT NULL REFERENCES players(id), reported_player_id uuid NOT NULL REFERENCES players(id), match_id uuid REFERENCES matches(id), reason text NOT NULL, status text NOT NULL DEFAULT 'OPEN', created_at timestamptz NOT NULL DEFAULT now(), resolved_at timestamptz, CHECK(reporter_id<>reported_player_id)
);
CREATE INDEX reports_status_idx ON reports(status,created_at);
CREATE TABLE outbox_events (
 id uuid PRIMARY KEY DEFAULT gen_random_uuid(), event_type text NOT NULL, payload jsonb NOT NULL, created_at timestamptz NOT NULL DEFAULT now(), published_at timestamptz, attempts integer NOT NULL DEFAULT 0 CHECK(attempts>=0)
);
CREATE INDEX outbox_pending_idx ON outbox_events(created_at) WHERE published_at IS NULL;
CREATE TABLE admin_audit_log (
 id uuid PRIMARY KEY DEFAULT gen_random_uuid(), actor_id uuid REFERENCES players(id), action text NOT NULL, target_type text NOT NULL, target_id text NOT NULL, details jsonb NOT NULL DEFAULT '{}', created_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX admin_audit_created_idx ON admin_audit_log(created_at DESC);
INSERT INTO game_modes(id,name,best_of) VALUES ('vanilla_end_game','Vanilla End Game',1),('sumo','Sumo',5),('boxing','Boxing',1),('uhc','UHC',1),('pot_nodebuff','Pot / NoDebuff',3);
INSERT INTO seasons(id,name,starts_at,status) VALUES ('00000000-0000-0000-0000-000000000001','Preseason',now(),'ACTIVE');
-- +goose Down
DROP TABLE admin_audit_log, outbox_events, reports, player_sanctions, arena_reservations, rating_transactions, match_events;
ALTER TABLE matches DROP CONSTRAINT matches_winner_participant_fk;
DROP TABLE match_participants, matches, arenas, game_servers, player_ratings, seasons, game_modes, auth_sessions, auth_identities, players;
