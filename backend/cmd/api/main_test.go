package main

import (
	"context"
	"os"
	"strings"
	"testing"
	"time"

	"github.com/farin-works/luminants/backend/internal/gameservers"
	"github.com/farin-works/luminants/backend/internal/matches"
	"github.com/farin-works/luminants/backend/internal/persistence"
	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
)

// A draining server can continue an assigned match while its heartbeat is
// fresh. If it stops heartbeating, maintenance must release the match without
// awarding Elo, just as it does for an ONLINE server that goes offline.
func TestCheckServersExpiresStaleDraining(t *testing.T) {
	dsn := os.Getenv("TEST_DATABASE_URL")
	if dsn == "" {
		t.Skip("set TEST_DATABASE_URL to a disposable PostgreSQL database")
	}
	ctx := t.Context()
	admin, err := pgxpool.New(ctx, dsn)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(admin.Close)
	schema := "aegis_sweep_" + strings.ReplaceAll(uuid.NewString(), "-", "")
	quoted := pgx.Identifier{schema}.Sanitize()
	if _, err := admin.Exec(ctx, "CREATE SCHEMA "+quoted); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() {
		cleanup, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		defer cancel()
		if _, err := admin.Exec(cleanup, "DROP SCHEMA "+quoted+" CASCADE"); err != nil {
			t.Error(err)
		}
	})
	cfg, err := pgxpool.ParseConfig(dsn)
	if err != nil {
		t.Fatal(err)
	}
	cfg.ConnConfig.RuntimeParams["search_path"] = schema
	db, err := pgxpool.NewWithConfig(ctx, cfg)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(db.Close)
	for _, migration := range []string{
		"00001_initial.sql", "00002_integrity.sql", "00003_session_proof.sql",
		"00004_match_queue_integrity.sql", "00005_server_credential_revocation.sql",
		"00006_arena_readiness.sql", "00007_test_match_scope.sql", "00008_admission_receipts.sql",
	} {
		content, err := os.ReadFile("../../migrations/" + migration)
		if err != nil {
			t.Fatal(err)
		}
		up, _, ok := strings.Cut(string(content), "-- +goose Down")
		if !ok {
			t.Fatalf("missing Down marker in %s", migration)
		}
		if _, err := db.Exec(ctx, up); err != nil {
			t.Fatalf("apply %s: %v", migration, err)
		}
	}
	servers := gameservers.New(db)
	serverID, _, err := servers.Register(ctx, "test-region", "127.0.0.1", []string{"sumo"}, 1)
	if err != nil {
		t.Fatal(err)
	}
	if err := servers.Heartbeat(ctx, serverID); err != nil {
		t.Fatal(err)
	}
	arenaID, err := servers.AddArena(ctx, serverID, "sumo", "test")
	if err != nil {
		t.Fatal(err)
	}
	var seasonID, playerA, playerB, matchID uuid.UUID
	for _, target := range []*uuid.UUID{&playerA, &playerB} {
		if err := db.QueryRow(ctx, "INSERT INTO players(nickname) VALUES('sweep') RETURNING id").Scan(target); err != nil {
			t.Fatal(err)
		}
	}
	if err := db.QueryRow(ctx, "SELECT id FROM seasons WHERE status='ACTIVE'").Scan(&seasonID); err != nil {
		t.Fatal(err)
	}
	if err := db.QueryRow(ctx, `INSERT INTO matches(mode_id,season_id,status,game_server_id,started_at)
	VALUES('sumo',$1,'PLAYING',$2,now()-interval '2 minutes') RETURNING id`, seasonID, serverID).Scan(&matchID); err != nil {
		t.Fatal(err)
	}
	if _, err := db.Exec(ctx, "INSERT INTO match_participants(match_id,player_id) VALUES($1,$2),($1,$3)", matchID, playerA, playerB); err != nil {
		t.Fatal(err)
	}
	if _, err := db.Exec(ctx, "INSERT INTO arena_reservations(match_id,arena_id,expires_at) VALUES($1,$2,now()+interval '10 minutes')", matchID, arenaID); err != nil {
		t.Fatal(err)
	}
	if _, err := db.Exec(ctx, "UPDATE arenas SET status='OCCUPIED' WHERE id=$1", arenaID); err != nil {
		t.Fatal(err)
	}
	if _, err := db.Exec(ctx, "UPDATE game_servers SET status='DRAINING',last_heartbeat=clock_timestamp()-interval '2 minutes' WHERE id=$1", serverID); err != nil {
		t.Fatal(err)
	}
	service := matches.New(db)
	if err := checkServers(ctx, &persistence.Store{DB: db}, service, 30*time.Second); err != nil {
		t.Fatal(err)
	}
	var serverStatus, matchStatus string
	var released bool
	var ratings int
	if err := db.QueryRow(ctx, "SELECT status FROM game_servers WHERE id=$1", serverID).Scan(&serverStatus); err != nil {
		t.Fatal(err)
	}
	if err := db.QueryRow(ctx, "SELECT status FROM matches WHERE id=$1", matchID).Scan(&matchStatus); err != nil {
		t.Fatal(err)
	}
	if err := db.QueryRow(ctx, "SELECT released_at IS NOT NULL FROM arena_reservations WHERE match_id=$1", matchID).Scan(&released); err != nil {
		t.Fatal(err)
	}
	if err := db.QueryRow(ctx, "SELECT count(*) FROM rating_transactions WHERE match_id=$1", matchID).Scan(&ratings); err != nil {
		t.Fatal(err)
	}
	if serverStatus != "OFFLINE" || matchStatus != "TECHNICAL_FAILURE" || !released || ratings != 0 {
		t.Fatalf("stale draining server not cleaned up: server=%s match=%s released=%t ratings=%d", serverStatus, matchStatus, released, ratings)
	}
}
