package integration_test

import (
	"context"
	"encoding/json"
	"errors"
	"github.com/farin-works/luminants/backend/internal/gameservers"
	"github.com/farin-works/luminants/backend/internal/matches"
	"github.com/farin-works/luminants/backend/internal/matchmaking"
	"github.com/farin-works/luminants/backend/internal/sanctions"
	"github.com/farin-works/luminants/backend/internal/sessions"
	"github.com/google/uuid"
	"github.com/jackc/pgx/v5/pgconn"
	"github.com/redis/go-redis/v9"
	"os"
	"strings"
	"sync"
	"testing"
	"time"
)

func TestMatchLifecycle(t *testing.T) {
	db := database(t)
	r := redisClient(t)
	ctx := t.Context()
	migration, e := os.ReadFile("../../migrations/00002_integrity.sql")
	must(t, e)
	up, _, _ := strings.Cut(string(migration), "-- +goose Down")
	_, e = db.Exec(ctx, up)
	must(t, e)
	ms := matches.New(db)
	gs := gameservers.New(db)
	q := matchmaking.New(db, r, ms)
	var a, b, c, season uuid.UUID
	identities := map[uuid.UUID]uuid.UUID{}
	for _, id := range []*uuid.UUID{&a, &b, &c} {
		must(t, db.QueryRow(ctx, "INSERT INTO players(nickname) VALUES('test') RETURNING id").Scan(id))
		identity := uuid.New()
		identities[*id] = identity
		_, e = db.Exec(ctx, "INSERT INTO auth_identities(player_id,provider,provider_user_id) VALUES($1,'ely.by',$2)", *id, identity.String())
		must(t, e)
	}
	must(t, db.QueryRow(ctx, "SELECT id FROM seasons WHERE status='ACTIVE'").Scan(&season))
	region := uuid.NewString()
	server, token, e := gs.Register(ctx, region, "127.0.0.1", []string{"sumo"}, 1)
	must(t, e)
	got, e := gs.Authenticate(ctx, token)
	must(t, e)
	if got != server {
		t.Fatal("wrong server")
	}
	must(t, gs.Heartbeat(ctx, server))
	_, e = gs.AddArena(ctx, server, "sumo", "test")
	must(t, e)
	t.Cleanup(func() {
		for _, id := range []uuid.UUID{a, b, c} {
			cleanup, cancel := context.WithTimeout(context.Background(), 2*time.Second)
			_ = q.Leave(cleanup, id)
			cancel()
		}
	})
	if _, e = q.Join(ctx, a, "sumo", "missing-region"); !errors.Is(e, matches.ErrNoArena) {
		t.Fatalf("queue without arena: %v", e)
	}
	entryA, e := q.Join(ctx, a, "sumo", region)
	must(t, e)
	if _, e = q.Join(ctx, a, "uhc", region); !errors.Is(e, matchmaking.ErrQueued) {
		t.Fatalf("duplicate queue: %v", e)
	}
	entryB, e := q.Join(ctx, b, "sumo", region)
	must(t, e)
	m, e := q.MatchOnce(ctx)
	must(t, e)
	if m == nil || m.Status != "AWAITING_ACCEPTANCE" {
		t.Fatalf("no match: %+v", m)
	}
	assignments, e := gs.Assignments(ctx, server)
	must(t, e)
	if len(assignments) != 1 || assignments[0].MatchID != m.ID || assignments[0].BestOf != 5 || len(assignments[0].Participants) != 2 || assignments[0].ArenaName != "test" {
		t.Fatalf("assignments: %+v", assignments)
	}
	for _, p := range assignments[0].Participants {
		if p.ElyUUID == nil || *p.ElyUUID != identities[p.PlayerID] {
			t.Fatalf("identity mismatch: %+v", p)
		}
	}
	outsider, e := gs.Assignments(ctx, uuid.New())
	must(t, e)
	if len(outsider) != 0 {
		t.Fatal("foreign assignments")
	}
	if _, e = q.Join(ctx, c, "sumo", region); !errors.Is(e, matches.ErrNoArena) {
		t.Fatalf("reserved arena allowed queue: %v", e)
	}
	if e = ms.Start(ctx, m.ID, server); !errors.Is(e, matches.ErrConflict) {
		t.Fatalf("premature start: %v", e)
	}
	if e = ms.Accept(ctx, m.ID, c); !errors.Is(e, matches.ErrForbidden) {
		t.Fatalf("outsider accepted: %v", e)
	}
	must(t, ms.Accept(ctx, m.ID, a))
	must(t, ms.Accept(ctx, m.ID, b))
	if e = ms.Start(ctx, m.ID, server); !errors.Is(e, matches.ErrConflict) {
		t.Fatalf("unconnected start: %v", e)
	}
	ev := uuid.New()
	must(t, gs.RecordMatchEvent(ctx, m.ID, server, a, ev, "match.player_connected", nil))
	must(t, gs.RecordMatchEvent(ctx, m.ID, server, a, ev, "match.player_connected", nil))
	if e = gs.RecordMatchEvent(ctx, m.ID, server, b, ev, "match.player_connected", nil); !errors.Is(e, matches.ErrConflict) {
		t.Fatalf("conflicting event replay: %v", e)
	}
	must(t, gs.RecordMatchEvent(ctx, m.ID, server, b, uuid.New(), "match.player_connected", nil))
	must(t, ms.Start(ctx, m.ID, server))
	if e = ms.Finish(ctx, m.ID, uuid.New(), a, "NORMAL"); !errors.Is(e, matches.ErrForbidden) {
		t.Fatalf("wrong server finish: %v", e)
	}
	// Simulate a persistence failure after ratings were written but before commit.
	_, e = db.Exec(ctx, `ALTER TABLE outbox_events ADD CONSTRAINT test_reject_finish CHECK(event_type <> 'MATCH_FINISHED')`)
	must(t, e)
	if e = ms.Finish(ctx, m.ID, server, a, "NORMAL"); e == nil {
		t.Fatal("outbox failure did not abort finalization")
	}
	var rolledBack int
	must(t, db.QueryRow(ctx, "SELECT count(*) FROM rating_transactions WHERE match_id=$1", m.ID).Scan(&rolledBack))
	if rolledBack != 0 {
		t.Fatal("rating transactions survived rollback")
	}
	must(t, db.QueryRow(ctx, "SELECT count(*) FROM player_ratings WHERE player_id IN ($1,$2)", a, b).Scan(&rolledBack))
	if rolledBack != 0 {
		t.Fatal("rating changes survived rollback")
	}
	current, e := ms.Get(ctx, m.ID, a)
	must(t, e)
	if current.Status != "PLAYING" {
		t.Fatalf("match status survived rollback: %s", current.Status)
	}
	_, e = db.Exec(ctx, "ALTER TABLE outbox_events DROP CONSTRAINT test_reject_finish")
	must(t, e)
	var wg sync.WaitGroup
	errs := make(chan error, 8)
	for range 8 {
		wg.Go(func() { errs <- ms.Finish(ctx, m.ID, server, a, "NORMAL") })
	}
	wg.Wait()
	close(errs)
	for e := range errs {
		must(t, e)
	}
	if e = ms.Finish(ctx, m.ID, server, b, "NORMAL"); !errors.Is(e, matches.ErrConflict) {
		t.Fatalf("conflicting replay: %v", e)
	}
	for id, want := range map[uuid.UUID]int{a: 1016, b: 984} {
		var elo, count int
		must(t, db.QueryRow(ctx, "SELECT elo,matches_played FROM player_ratings WHERE player_id=$1 AND mode_id='sumo' AND season_id=$2", id, season).Scan(&elo, &count))
		if elo != want || count != 1 {
			t.Fatalf("rating %d count %d", elo, count)
		}
	}
	var n int
	must(t, db.QueryRow(ctx, "SELECT count(*) FROM rating_transactions WHERE match_id=$1", m.ID).Scan(&n))
	if n != 2 {
		t.Fatalf("ledger count %d", n)
	}
	var status string
	must(t, db.QueryRow(ctx, "SELECT status FROM arenas WHERE server_id=$1", server).Scan(&status))
	if status != "AVAILABLE" {
		t.Fatal(status)
	}
	h, e := ms.History(ctx, a, 10)
	must(t, e)
	if len(h) != 1 || h[0].Status != "FINISHED" {
		t.Fatalf("history %+v", h)
	}
	// A lost Redis cleanup after PostgreSQL commit cannot replay the same tickets.
	for _, entry := range []matchmaking.Entry{entryA, entryB} {
		data, e := json.Marshal(entry)
		must(t, e)
		must(t, r.HSet(ctx, "luminants:{queue}:entries", entry.PlayerID.String(), data).Err())
		must(t, r.ZAdd(ctx, "luminants:{queue}:ordered", redis.Z{Score: float64(entry.JoinedAt.UnixMilli()), Member: entry.PlayerID.String()}).Err())
		must(t, r.ZAdd(ctx, "luminants:{queue}:expiry", redis.Z{Score: float64(time.Now().Add(time.Minute).UnixMilli()), Member: entry.PlayerID.String()}).Err())
	}
	recovered, e := q.MatchOnce(ctx)
	must(t, e)
	if recovered != nil {
		t.Fatal("consumed queue tickets replayed")
	}
	for _, id := range []uuid.UUID{a, b} {
		queued, e := q.Status(ctx, id)
		must(t, e)
		if queued != nil {
			t.Fatal("stale ticket remained")
		}
	}
	if _, e = ms.CreateQueued(ctx, "sumo", season, a, b, region, entryA.Ticket, entryB.Ticket); !errors.Is(e, matches.ErrConflict) {
		t.Fatalf("durable duplicate tickets: %v", e)
	}
	// The default cooldown keeps recent opponents queued without consuming their
	// tickets, but permits another eligible opponent in the same group.
	_, e = q.Join(ctx, a, "sumo", region)
	must(t, e)
	_, e = q.Join(ctx, b, "sumo", region)
	must(t, e)
	blocked, e := q.MatchOnce(ctx)
	must(t, e)
	if blocked != nil {
		t.Fatal("recent opponents matched during cooldown")
	}
	for _, id := range []uuid.UUID{a, b} {
		v, e := q.Status(ctx, id)
		must(t, e)
		if v == nil {
			t.Fatal("cooldown consumed queue ticket")
		}
	}
	// The same pair is not blocked for a different mode or region.
	for _, scope := range [][2]string{{"uhc", region}, {"sumo", "other-region"}} {
		recent, e := ms.RecentOpponent(ctx, scope[0], scope[1], b, a, time.Minute)
		must(t, e)
		if recent {
			t.Fatalf("cooldown leaked to %v", scope)
		}
	}
	_, e = q.Join(ctx, c, "sumo", region)
	must(t, e)
	alternative, e := q.MatchOnce(ctx)
	must(t, e)
	if alternative == nil {
		t.Fatal("cooldown prevented alternative opponent")
	}
	var countC int
	must(t, db.QueryRow(ctx, "SELECT count(*) FROM match_participants WHERE match_id=$1 AND player_id=$2", alternative.ID, c).Scan(&countC))
	if countC != 1 {
		t.Fatal("matched the recent pair instead of alternative")
	}
	must(t, ms.Decline(ctx, alternative.ID, c))
	for _, id := range []uuid.UUID{a, b, c} {
		must(t, q.Leave(ctx, id))
	}
	// Expire the prior finished match's cooldown using database time.
	_, e = db.Exec(ctx, "UPDATE matches SET started_at=now()-interval '2 minutes',finished_at=now()-interval '61 seconds' WHERE id=$1", m.ID)
	must(t, e)
	_, e = q.Join(ctx, a, "sumo", region)
	must(t, e)
	_, e = q.Join(ctx, b, "sumo", region)
	must(t, e)
	rematch, e := q.MatchOnce(ctx)
	must(t, e)
	if rematch == nil {
		t.Fatal("expired cooldown still blocked rematch")
	}
	must(t, ms.Decline(ctx, rematch.ID, a))
	// Logical per-player expiry allows a fresh queue join and cleans both indexes.
	short := matchmaking.New(db, r, ms)
	short.SetQueueTTL(time.Millisecond)
	_, e = short.Join(ctx, c, "sumo", region)
	must(t, e)
	timer := time.NewTimer(10 * time.Millisecond)
	<-timer.C
	expired, e := short.Status(ctx, c)
	must(t, e)
	if expired != nil {
		t.Fatal("expired entry returned")
	}
	_, e = q.Join(ctx, c, "sumo", region)
	must(t, e)
	must(t, q.Leave(ctx, c))
	next, e := ms.Create(ctx, "sumo", season, a, b, region)
	must(t, e)
	must(t, ms.Accept(ctx, next.ID, a))
	must(t, ms.Accept(ctx, next.ID, b))
	// A heartbeat restored while maintenance waits on the server row must win.
	_, e = db.Exec(ctx, "UPDATE game_servers SET status='OFFLINE',last_heartbeat=now()-interval '2 minutes' WHERE id=$1", server)
	must(t, e)
	restore, e := db.Begin(ctx)
	must(t, e)
	defer restore.Rollback(context.WithoutCancel(ctx))
	_, e = restore.Exec(ctx, "UPDATE game_servers SET status='ONLINE',last_heartbeat=now() WHERE id=$1", server)
	must(t, e)
	done := make(chan error, 1)
	go func() { done <- ms.FailIfServerOffline(ctx, next.ID, server, 30*time.Second) }()
	// Observe maintenance's match lock before committing the restored heartbeat.
	deadline := time.Now().Add(3 * time.Second)
	for {
		probe, e := db.Begin(ctx)
		must(t, e)
		var id uuid.UUID
		e = probe.QueryRow(ctx, "SELECT id FROM matches WHERE id=$1 FOR UPDATE NOWAIT", next.ID).Scan(&id)
		must(t, probe.Rollback(ctx))
		var pgErr *pgconn.PgError
		if errors.As(e, &pgErr) && pgErr.Code == "55P03" {
			break
		}
		must(t, e)
		if time.Now().After(deadline) {
			t.Fatal("maintenance did not lock match")
		}
		timer := time.NewTimer(time.Millisecond)
		<-timer.C
	}
	must(t, restore.Commit(ctx))
	must(t, <-done)
	recoveredMatch, e := ms.Get(ctx, next.ID, a)
	must(t, e)
	if recoveredMatch.Status != "WAITING_FOR_PLAYERS" {
		t.Fatalf("restored heartbeat wrongly failed match: %s", recoveredMatch.Status)
	}
	// A genuinely stale heartbeat causes infrastructure failure without Elo.
	_, e = db.Exec(ctx, "UPDATE game_servers SET last_heartbeat=now()-interval '2 minutes' WHERE id=$1", server)
	must(t, e)
	must(t, ms.FailIfServerOffline(ctx, next.ID, server, 30*time.Second))
	must(t, ms.FailIfServerOffline(ctx, next.ID, server, 30*time.Second))
	must(t, gs.Heartbeat(ctx, server))
	failedMatch, e := ms.Get(ctx, next.ID, a)
	must(t, e)
	if failedMatch.Status != "TECHNICAL_FAILURE" {
		t.Fatalf("stale server not failed: %s", failedMatch.Status)
	}

	must(t, db.QueryRow(ctx, "SELECT count(*) FROM rating_transactions WHERE match_id=$1", next.ID).Scan(&n))
	if n != 0 {
		t.Fatal("server failure altered Elo")
	}
	technical, e := ms.Create(ctx, "sumo", season, a, b, region)
	must(t, e)
	must(t, ms.Accept(ctx, technical.ID, a))
	must(t, ms.Accept(ctx, technical.ID, b))
	must(t, gs.RecordMatchEvent(ctx, technical.ID, server, a, uuid.New(), "match.player_connected", nil))
	must(t, gs.RecordMatchEvent(ctx, technical.ID, server, b, uuid.New(), "match.player_connected", nil))
	must(t, ms.Start(ctx, technical.ID, server))
	must(t, ms.Finish(ctx, technical.ID, server, b, "PLAYER_DISCONNECTED"))
	for id, want := range map[uuid.UUID]string{a: "TECHNICAL_LOSS", b: "TECHNICAL_WIN"} {
		var result string
		must(t, db.QueryRow(ctx, "SELECT result FROM match_participants WHERE match_id=$1 AND player_id=$2", technical.ID, id).Scan(&result))
		if result != want {
			t.Fatalf("technical result %s expected %s", result, want)
		}
	}
	must(t, db.QueryRow(ctx, "SELECT count(*) FROM rating_transactions WHERE match_id=$1", technical.ID).Scan(&n))
	if n != 2 {
		t.Fatal("technical loss not rated")
	}
	sessionService := sessions.NewService(db, time.Minute)
	session, e := sessionService.Issue(ctx, a)
	must(t, e)
	sanctionService := sanctions.New(db)
	sanctionID, e := sanctionService.Apply(ctx, a, "QUEUE_BAN", "integration test", nil)
	must(t, e)
	var revoked bool
	must(t, db.QueryRow(ctx, "SELECT revoked_at IS NOT NULL FROM auth_sessions WHERE player_id=$1", a).Scan(&revoked))
	if !revoked {
		t.Fatal("sanction did not revoke session")
	}
	if _, e = sessionService.Authenticate(ctx, session.Token); !errors.Is(e, sessions.ErrUnauthorized) {
		t.Fatalf("sanction session still usable: %v", e)
	}
	active, e := sanctionService.Active(ctx, a)
	must(t, e)
	if !active {
		t.Fatal("sanction missing")
	}
	if _, e = ms.Create(ctx, "sumo", season, a, b, region); !errors.Is(e, matches.ErrConflict) {
		t.Fatalf("sanction bypass: %v", e)
	}
	must(t, sanctionService.Revoke(ctx, sanctionID))
	must(t, sanctionService.Revoke(ctx, sanctionID))
	active, e = sanctionService.Active(ctx, a)
	must(t, e)
	if active {
		t.Fatal("revoked sanction still active")
	}
	if _, e = sessionService.Authenticate(ctx, session.Token); !errors.Is(e, sessions.ErrUnauthorized) {
		t.Fatal("revoked session reactivated")
	}
	must(t, db.QueryRow(ctx, "SELECT count(*) FROM admin_audit_log WHERE target_id=$1 AND action IN ('SANCTION_APPLY','SANCTION_REVOKE')", a.String()).Scan(&n))
	if n != 2 {
		t.Fatalf("sanctions audit count %d", n)
	}
	ms.SetRatingPolicy(10, 1000)
	policyMatch, e := ms.Create(ctx, "sumo", season, a, b, region)
	must(t, e)
	must(t, ms.Accept(ctx, policyMatch.ID, a))
	must(t, ms.Accept(ctx, policyMatch.ID, b))
	must(t, gs.RecordMatchEvent(ctx, policyMatch.ID, server, a, uuid.New(), "match.player_connected", nil))
	must(t, gs.RecordMatchEvent(ctx, policyMatch.ID, server, b, uuid.New(), "match.player_connected", nil))
	must(t, ms.Start(ctx, policyMatch.ID, server))
	must(t, ms.Finish(ctx, policyMatch.ID, server, a, "NORMAL"))
	var delta int
	must(t, db.QueryRow(ctx, "SELECT delta FROM rating_transactions WHERE match_id=$1 AND player_id=$2", policyMatch.ID, a).Scan(&delta))
	if delta < 4 || delta > 6 {
		t.Fatalf("custom high K not applied: %d", delta)
	}

}
