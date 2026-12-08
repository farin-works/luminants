package ratings_test

import (
	"context"
	"os"
	"strings"
	"testing"
	"time"

	"github.com/farin-works/luminants/backend/internal/leaderboards"
	"github.com/farin-works/luminants/backend/internal/ratings"
	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/jackc/pgx/v5/stdlib"
	"github.com/pressly/goose/v3"
)

// This test owns a uniquely named schema. Existing application tables are never touched.
func TestPostgresRatingLifecycle(t *testing.T) {
	dsn := os.Getenv("TEST_DATABASE_URL")
	if dsn == "" {
		t.Skip("set TEST_DATABASE_URL to run PostgreSQL integration test")
	}
	ctx, cancel := context.WithTimeout(context.Background(), time.Minute)
	defer cancel()
	admin, err := pgxpool.New(ctx, dsn)
	if err != nil {
		t.Fatal(err)
	}
	defer admin.Close()
	schema := "rating_test_" + strings.ReplaceAll(uuid.NewString(), "-", "")
	ident := pgx.Identifier{schema}.Sanitize()
	if _, err := admin.Exec(ctx, "CREATE SCHEMA "+ident); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() {
		cleanup, cancel := context.WithTimeout(context.Background(), 10*time.Second)
		defer cancel()
		conn, err := pgx.Connect(cleanup, dsn)
		if err != nil {
			t.Error(err)
			return
		}
		defer func() { _ = conn.Close(cleanup) }()
		if _, err := conn.Exec(cleanup, "DROP SCHEMA "+ident+" CASCADE"); err != nil {
			t.Error(err)
		}
	})
	cfg, err := pgxpool.ParseConfig(dsn)
	if err != nil {
		t.Fatal(err)
	}
	cfg.ConnConfig.RuntimeParams["search_path"] = schema
	pool, err := pgxpool.NewWithConfig(ctx, cfg)
	if err != nil {
		t.Fatal(err)
	}
	defer pool.Close()
	sqlDB := stdlib.OpenDB(*cfg.ConnConfig)
	defer func() { _ = sqlDB.Close() }()
	provider, err := goose.NewProvider(goose.DialectPostgres, sqlDB, os.DirFS("../../migrations"))
	if err != nil {
		t.Fatal(err)
	}
	if _, err := provider.Up(ctx); err != nil {
		t.Fatalf("migration: %v", err)
	}
	var count int
	if err := pool.QueryRow(ctx, "SELECT count(*) FROM information_schema.tables WHERE table_schema=$1 AND table_name<>'goose_db_version' AND table_type='BASE TABLE'", schema).Scan(&count); err != nil || count != 18 {
		t.Fatalf("tables=%d, err=%v", count, err)
	}
	if err := pool.QueryRow(ctx, "SELECT count(*) FROM game_modes WHERE enabled").Scan(&count); err != nil || count != 5 {
		t.Fatalf("modes=%d, err=%v", count, err)
	}
	var season uuid.UUID
	if err := pool.QueryRow(ctx, "SELECT id FROM seasons WHERE status='ACTIVE'").Scan(&season); err != nil {
		t.Fatal(err)
	}
	a, b, c := uuid.New(), uuid.New(), uuid.New()
	if _, err := pool.Exec(ctx, "INSERT INTO players(id,nickname) VALUES($1,'Alpha'),($2,'Bravo'),($3,'Charlie')", a, b, c); err != nil {
		t.Fatal(err)
	}
	rs, ls := ratings.New(pool), leaderboards.New(pool)
	initial, err := rs.Get(ctx, a, "sumo", season, 1000)
	if err != nil || initial.Elo != 1000 || !initial.Tier.Calibrating {
		t.Fatalf("initial %+v %v", initial, err)
	}
	create := func(mode string) uuid.UUID {
		t.Helper()
		id := uuid.New()
		if _, err := pool.Exec(ctx, "INSERT INTO matches(id,mode_id,season_id,status,started_at) VALUES($1,$2,$3,'PLAYING',now())", id, mode, season); err != nil {
			t.Fatal(err)
		}
		if _, err := pool.Exec(ctx, "INSERT INTO match_participants(match_id,player_id) VALUES($1,$2),($1,$3)", id, a, b); err != nil {
			t.Fatal(err)
		}
		return id
	}
	finish := func(id, winner uuid.UUID, policies ...ratings.Policy) error {
		tx, err := pool.Begin(ctx)
		if err != nil {
			return err
		}
		defer func() { _ = tx.Rollback(ctx) }()
		if err := ratings.ApplyResult(ctx, tx, id, winner, policies...); err != nil {
			return err
		}
		if _, err := tx.Exec(ctx, "UPDATE matches SET status='FINISHED',winner_id=$2,finished_at=now() WHERE id=$1", id, winner); err != nil {
			return err
		}
		return tx.Commit(ctx)
	}
	id := create("sumo")
	if err := finish(id, a); err != nil {
		t.Fatal(err)
	}
	win, err := rs.Get(ctx, a, "sumo", season, 1000)
	if err != nil || win.Elo != 1016 || win.MatchesPlayed != 1 || win.Wins != 1 {
		t.Fatalf("winner %+v %v", win, err)
	}
	lose, err := rs.Get(ctx, b, "sumo", season, 1000)
	if err != nil || lose.Elo != 984 || lose.Losses != 1 {
		t.Fatalf("loser %+v %v", lose, err)
	}
	if err := finish(id, a); err == nil {
		t.Fatal("duplicate settlement accepted")
	}
	if err := pool.QueryRow(ctx, "SELECT count(*) FROM rating_transactions WHERE match_id=$1", id).Scan(&count); err != nil || count != 2 {
		t.Fatalf("transaction count %d %v", count, err)
	}
	if err := finish(create("boxing"), c); err == nil {
		t.Fatal("nonparticipant winner accepted")
	}
	other, err := rs.Get(ctx, a, "boxing", season, 1000)
	if err != nil || other.Elo != 1000 || other.MatchesPlayed != 0 {
		t.Fatalf("mode isolation %+v %v", other, err)
	}
	for i := 1; i < 10; i++ {
		if err := finish(create("sumo"), a); err != nil {
			t.Fatal(err)
		}
	}
	win, err = rs.Get(ctx, a, "sumo", season, 1000)
	if err != nil || win.MatchesPlayed != 10 || win.Tier.Calibrating {
		t.Fatalf("calibration %+v %v", win, err)
	}
	// Two simultaneous settlements must not lose a rating update.
	first, second := create("sumo"), create("sumo")
	results := make(chan error, 2)
	go func() { results <- finish(first, a) }()
	go func() { results <- finish(second, a) }()
	for i := 0; i < 2; i++ {
		if err := <-results; err != nil {
			t.Fatal(err)
		}
	}
	win, err = rs.Get(ctx, a, "sumo", season, 1000)
	if err != nil || win.MatchesPlayed != 12 || win.Wins != 12 {
		t.Fatalf("concurrent settlement %+v %v", win, err)
	}
	policy := ratings.Policy{InitialElo: 1200, DefaultK: 40, HighK: 20, HighThreshold: 2100}
	custom := ratings.New(pool, policy)
	before, err := custom.Get(ctx, a, "uhc", season, 1000)
	if err != nil || before.Elo != 1200 {
		t.Fatalf("custom initial %+v %v", before, err)
	}
	if err := finish(create("uhc"), a, policy); err != nil {
		t.Fatal(err)
	}
	configured, err := custom.Get(ctx, a, "uhc", season, 1000)
	if err != nil || configured.Elo != 1220 {
		t.Fatalf("custom K %+v %v", configured, err)
	}
	if _, err := pool.Exec(ctx, "UPDATE player_ratings SET elo=2200 WHERE mode_id='sumo'"); err != nil {
		t.Fatal(err)
	}
	entries, err := ls.List(ctx, "sumo", season, 10, 0, 1)
	if err != nil || len(entries) != 2 || entries[0].Rank != 1 || !entries[0].Tier.Luminant || entries[1].Tier.Luminant {
		t.Fatalf("leaderboard %+v %v", entries, err)
	}
	page, err := ls.List(ctx, "sumo", season, 1, 1, 1)
	if err != nil || len(page) != 1 || page[0].Rank != 2 || page[0].PlayerID != entries[1].PlayerID {
		t.Fatalf("page %+v %v", page, err)
	}
	for _, entry := range entries {
		r, err := rs.Get(ctx, entry.PlayerID, "sumo", season, 1)
		if err != nil || r.Tier != entry.Tier {
			t.Fatalf("rank mismatch %+v %+v %v", r, entry, err)
		}
	}
	if _, err := provider.DownTo(ctx, 0); err != nil {
		t.Fatalf("rollback: %v", err)
	}
}
