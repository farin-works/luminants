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
	"github.com/jackc/pgx/v5"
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
	var e error
	for _, name := range []string{"00002_integrity.sql", "00004_match_queue_integrity.sql", "00005_server_credential_revocation.sql", "00006_arena_readiness.sql", "00007_test_match_scope.sql", "00008_admission_receipts.sql"} {
		migration, err := os.ReadFile("../../migrations/" + name)
		must(t, err)
		up, _, _ := strings.Cut(string(migration), "-- +goose Down")
		_, err = db.Exec(ctx, up)
		must(t, err)
	}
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
	arenaID, e := gs.AddArena(ctx, server, "sumo", "test")
	must(t, e)
	must(t, gs.SetArenaReady(ctx, server, arenaID, true))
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
	// A server may only re-advertise an arena after the reservation has
	// been released and the underlying world cleaned and revalidated.
	if e = gs.SetArenaReady(ctx, server, arenaID, true); !errors.Is(e, matches.ErrConflict) {
		t.Fatalf("reserved arena was made AVAILABLE: %v", e)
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
	for _, pid := range []uuid.UUID{a, b} {
		_, e = db.Exec(ctx, "INSERT INTO match_admissions(match_id,player_id,server_id,ely_uuid) VALUES($1,$2,$3,$4)", m.ID, pid, server, identities[pid])
		must(t, e)
	}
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
	if e = gs.RecordMatchEvent(ctx, m.ID, server, uuid.Nil, uuid.New(), "match.round_finished", map[string]any{"payload": strings.Repeat("x", 17<<10)}); !errors.Is(e, matches.ErrConflict) {
		t.Fatalf("accepted oversized server event: %v", e)
	}
	var replayEvent uuid.UUID
	for i := range 126 {
		id := uuid.New()
		if i == 0 {
			replayEvent = id
		}
		must(t, gs.RecordMatchEvent(ctx, m.ID, server, uuid.Nil, id, "match.round_finished", map[string]any{"sequence": i}))
	}
	// The two connection events and 126 round events fill the durable budget.
	if e = gs.RecordMatchEvent(ctx, m.ID, server, uuid.Nil, uuid.New(), "match.round_finished", nil); !errors.Is(e, matches.ErrConflict) {
		t.Fatalf("compromised server exceeded per-match event budget: %v", e)
	}
	// Exact replay remains idempotent even when the event budget is exhausted.
	must(t, gs.RecordMatchEvent(ctx, m.ID, server, uuid.Nil, replayEvent, "match.round_finished", map[string]any{"sequence": 0}))
	_, e = db.Exec(ctx, "UPDATE game_servers SET last_heartbeat=now()-interval '2 minutes' WHERE id=$1", server)
	must(t, e)
	if e = gs.RecordMatchEvent(ctx, m.ID, server, uuid.Nil, uuid.New(), "match.round_finished", nil); !errors.Is(e, matches.ErrForbidden) {
		t.Fatalf("stale server emitted event: %v", e)
	}
	if e = ms.Finish(ctx, m.ID, server, a, "NORMAL"); !errors.Is(e, matches.ErrForbidden) {
		t.Fatalf("stale server finalized rated match: %v", e)
	}
	must(t, gs.Heartbeat(ctx, server))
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
	if status != "DISABLED" {
		t.Fatal(status)
	}
	must(t, gs.SetArenaReady(ctx, server, arenaID, true))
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
	must(t, gs.SetArenaReady(ctx, server, arenaID, true))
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
	must(t, gs.SetArenaReady(ctx, server, arenaID, true))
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
	defer func() { _ = restore.Rollback(context.WithoutCancel(ctx)) }()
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
	must(t, gs.SetArenaReady(ctx, server, arenaID, true))
	technical, e := ms.Create(ctx, "sumo", season, a, b, region)
	must(t, e)
	must(t, ms.Accept(ctx, technical.ID, a))
	must(t, ms.Accept(ctx, technical.ID, b))
	for _, pid := range []uuid.UUID{a, b} {
		_, e = db.Exec(ctx, "INSERT INTO match_admissions(match_id,player_id,server_id,ely_uuid) VALUES($1,$2,$3,$4)", technical.ID, pid, server, identities[pid])
		must(t, e)
	}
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
	sessionService := sessions.NewService(db, time.Minute, 24*time.Hour)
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
	must(t, gs.SetArenaReady(ctx, server, arenaID, true))
	ms.SetRatingPolicy(10, 1000)
	policyMatch, e := ms.Create(ctx, "sumo", season, a, b, region)
	must(t, e)
	must(t, ms.Accept(ctx, policyMatch.ID, a))
	must(t, ms.Accept(ctx, policyMatch.ID, b))
	for _, pid := range []uuid.UUID{a, b} {
		_, e = db.Exec(ctx, "INSERT INTO match_admissions(match_id,player_id,server_id,ely_uuid) VALUES($1,$2,$3,$4)", policyMatch.ID, pid, server, identities[pid])
		must(t, e)
	}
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

func TestActiveSeasonDatesGateQueueAndDirectMatch(t *testing.T) {
	db := database(t)
	r := redisClient(t)
	ctx := t.Context()
	for _, name := range []string{"00005_server_credential_revocation.sql", "00006_arena_readiness.sql", "00007_test_match_scope.sql", "00008_admission_receipts.sql"} {
		migration, err := os.ReadFile("../../migrations/" + name)
		must(t, err)
		up, _, ok := strings.Cut(string(migration), "-- +goose Down")
		if !ok {
			t.Fatalf("migration %s without Down", name)
		}
		_, err = db.Exec(ctx, up)
		must(t, err)
	}
	var season uuid.UUID
	must(t, db.QueryRow(ctx, "SELECT id FROM seasons WHERE status='ACTIVE'").Scan(&season))
	var a, b uuid.UUID
	for _, id := range []*uuid.UUID{&a, &b} {
		must(t, db.QueryRow(ctx, "INSERT INTO players(nickname) VALUES('season-gate') RETURNING id").Scan(id))
	}
	ms := matches.New(db)
	gs := gameservers.New(db)
	region := uuid.NewString()
	server, _, err := gs.Register(ctx, region, "127.0.0.1", []string{"sumo"}, 1)
	must(t, err)
	must(t, gs.Heartbeat(ctx, server))
	arenaID, err := gs.AddArena(ctx, server, "sumo", "season-gate")
	must(t, err)
	must(t, gs.SetArenaReady(ctx, server, arenaID, true))
	q := matchmaking.New(db, r, ms)
	now := time.Now().UTC()
	for _, tc := range []struct {
		name  string
		start time.Time
		end   time.Time
	}{
		{"future season", now.Add(24 * time.Hour), now.Add(48 * time.Hour)},
		{"ended season", now.Add(-48 * time.Hour), now.Add(-24 * time.Hour)},
	} {
		t.Run(tc.name, func(t *testing.T) {
			_, err := db.Exec(ctx, "UPDATE seasons SET starts_at=$2,ends_at=$3 WHERE id=$1", season, tc.start, tc.end)
			must(t, err)
			if _, err := q.Join(ctx, a, "sumo", region); !errors.Is(err, matchmaking.ErrIneligible) {
				t.Fatalf("joined out-of-window season: %v", err)
			}
			if _, err := ms.Create(ctx, "sumo", season, a, b, region); !errors.Is(err, pgx.ErrNoRows) {
				t.Fatalf("created match outside season dates: %v", err)
			}
		})
	}
	_, err = db.Exec(ctx, "UPDATE seasons SET starts_at=now()-interval '1 day',ends_at=now()+interval '1 day' WHERE id=$1", season)
	must(t, err)
	m, err := ms.Create(ctx, "sumo", season, a, b, region)
	must(t, err)
	must(t, ms.Decline(ctx, m.ID, a))
}

func TestLegacyQueueTicketsAreBackfilledAndBecomeUnique(t *testing.T) {
	db := database(t)
	ctx := t.Context()
	var season, match uuid.UUID
	must(t, db.QueryRow(ctx, "SELECT id FROM seasons WHERE status='ACTIVE'").Scan(&season))
	must(t, db.QueryRow(ctx, "INSERT INTO matches(mode_id,season_id,status) VALUES('sumo',$1,'CREATED') RETURNING id", season).Scan(&match))
	a, b := uuid.New(), uuid.New()
	_, err := db.Exec(ctx, `INSERT INTO match_events(match_id,event_type,payload)
VALUES($1,'MATCH_QUEUE_TICKETS',jsonb_build_object('ticketA',$2::text,'ticketB',$3::text))`, match, a.String(), b.String())
	must(t, err)
	migration, err := os.ReadFile("../../migrations/00004_match_queue_integrity.sql")
	must(t, err)
	up, _, _ := strings.Cut(string(migration), "-- +goose Down")
	_, err = db.Exec(ctx, up)
	must(t, err)
	var count int
	must(t, db.QueryRow(ctx, "SELECT count(*) FROM consumed_queue_tickets WHERE ticket IN ($1,$2) AND match_id=$3", a, b, match).Scan(&count))
	if count != 2 {
		t.Fatalf("legacy ticket migration lost records: %d", count)
	}
	_, err = db.Exec(ctx, "INSERT INTO consumed_queue_tickets(ticket,match_id) VALUES($1,$2)", a, match)
	var pgErr *pgconn.PgError
	if !errors.As(err, &pgErr) || pgErr.Code != "23505" {
		t.Fatalf("replayed ticket was not rejected by durable uniqueness: %v", err)
	}
}

func TestRevokedGameServerCannotActOnAssignedMatches(t *testing.T) {
	db := database(t)
	ctx := t.Context()
	for _, name := range []string{"00002_integrity.sql", "00004_match_queue_integrity.sql", "00005_server_credential_revocation.sql", "00006_arena_readiness.sql", "00007_test_match_scope.sql", "00008_admission_receipts.sql"} {
		migration, err := os.ReadFile("../../migrations/" + name)
		must(t, err)
		up, _, ok := strings.Cut(string(migration), "-- +goose Down")
		if !ok {
			t.Fatal("migration without Down: " + name)
		}
		_, err = db.Exec(ctx, up)
		must(t, err)
	}
	serverService := gameservers.New(db)
	matchService := matches.New(db)
	region := uuid.NewString()
	server, token, err := serverService.Register(ctx, region, "127.0.0.1", []string{"sumo"}, 2)
	must(t, err)
	must(t, serverService.Heartbeat(ctx, server))
	for range 2 {
		arenaID, addErr := serverService.AddArena(ctx, server, "sumo", uuid.NewString())
		err = addErr
		must(t, err)
		must(t, serverService.SetArenaReady(ctx, server, arenaID, true))
	}
	var season uuid.UUID
	must(t, db.QueryRow(ctx, "SELECT id FROM seasons WHERE status='ACTIVE'").Scan(&season))
	createReady := func(start bool) (matches.Match, uuid.UUID, uuid.UUID, uuid.UUID) {
		t.Helper()
		var a, b uuid.UUID
		for _, id := range []*uuid.UUID{&a, &b} {
			must(t, db.QueryRow(ctx, "INSERT INTO players(nickname) VALUES('revoke-test') RETURNING id").Scan(id))
		}
		m, err := matchService.Create(ctx, "sumo", season, a, b, region)
		must(t, err)
		must(t, matchService.Accept(ctx, m.ID, a))
		must(t, matchService.Accept(ctx, m.ID, b))
		for _, pid := range []uuid.UUID{a, b} {
			_, err = db.Exec(ctx, "INSERT INTO match_admissions(match_id,player_id,server_id,ely_uuid) VALUES($1,$2,$3,$4)", m.ID, pid, server, uuid.New())
			must(t, err)
		}
		eventID := uuid.New()
		must(t, serverService.RecordMatchEvent(ctx, m.ID, server, a, eventID, "match.player_connected", nil))
		must(t, serverService.RecordMatchEvent(ctx, m.ID, server, b, uuid.New(), "match.player_connected", nil))
		if start {
			must(t, matchService.Start(ctx, m.ID, server))
		}
		return m, a, b, eventID
	}
	waiting, wa, _, connectionID := createReady(false)
	playing, pa, _, _ := createReady(true)
	if _, err = serverService.Authenticate(ctx, token); err != nil {
		t.Fatalf("fresh server credential rejected: %v", err)
	}
	if err = serverService.Revoke(ctx, server, "", "incident"); !errors.Is(err, gameservers.ErrInvalidRevocation) {
		t.Fatalf("unattributed operator revocation accepted: %v", err)
	}
	// A failed audit insertion must roll back the server revocation itself.
	_, err = db.Exec(ctx, `ALTER TABLE admin_audit_log ADD CONSTRAINT test_reject_server_revoke CHECK(action <> 'SERVER_CREDENTIAL_REVOKED')`)
	must(t, err)
	if err = serverService.Revoke(ctx, server, "operator-test", "must audit"); err == nil {
		t.Fatal("revocation committed despite rejected audit")
	}
	var stillOnline bool
	must(t, db.QueryRow(ctx, "SELECT status='ONLINE' AND revoked_at IS NULL FROM game_servers WHERE id=$1", server).Scan(&stillOnline))
	if !stillOnline {
		t.Fatal("failed audit left server revoked")
	}
	_, err = db.Exec(ctx, "ALTER TABLE admin_audit_log DROP CONSTRAINT test_reject_server_revoke")
	must(t, err)
	must(t, serverService.Revoke(ctx, server, "operator-test", "credential suspected compromised"))
	must(t, serverService.Revoke(ctx, server, "operator-test", "duplicate request"))
	var revokedAt time.Time
	var status string
	must(t, db.QueryRow(ctx, "SELECT revoked_at,status FROM game_servers WHERE id=$1", server).Scan(&revokedAt, &status))
	if status != "OFFLINE" || revokedAt.IsZero() {
		t.Fatalf("revocation not persisted: status=%s at=%s", status, revokedAt)
	}
	var auditCount int
	var operator, reason string
	must(t, db.QueryRow(ctx, `SELECT count(*), min(details->>'operator'), min(details->>'reason')
	FROM admin_audit_log WHERE action='SERVER_CREDENTIAL_REVOKED' AND target_type='GAME_SERVER' AND target_id=$1`, server.String()).Scan(&auditCount, &operator, &reason))
	if auditCount != 1 || operator != "operator-test" || reason != "credential suspected compromised" {
		t.Fatalf("non-durable or duplicate revocation audit: count=%d operator=%q reason=%q", auditCount, operator, reason)
	}
	if _, err = serverService.Authenticate(ctx, token); !errors.Is(err, gameservers.ErrUnauthorized) {
		t.Fatalf("revoked credential authenticated: %v", err)
	}
	if err = serverService.Heartbeat(ctx, server); !errors.Is(err, gameservers.ErrUnauthorized) {
		t.Fatalf("revoked heartbeat refreshed server: %v", err)
	}
	if _, err = serverService.AddArena(ctx, server, "sumo", "unauthorized-arena"); !errors.Is(err, pgx.ErrNoRows) {
		t.Fatalf("revoked server added arena: %v", err)
	}
	assignments, err := serverService.Assignments(ctx, server)
	must(t, err)
	if len(assignments) != 0 {
		t.Fatalf("revoked server obtained assignments: %d", len(assignments))
	}
	if err = serverService.MatchOpponent(ctx, playing.ID, server, pa).Scan(&auditCount); !errors.Is(err, pgx.ErrNoRows) {
		t.Fatalf("revoked server obtained opponent: %v", err)
	}
	for _, tc := range []struct {
		name string
		run  func() error
	}{
		{"start", func() error { return matchService.Start(ctx, waiting.ID, server) }},
		{"start replay", func() error { return matchService.Start(ctx, playing.ID, server) }},
		{"finish", func() error { return matchService.Finish(ctx, playing.ID, server, pa, "NORMAL") }},
		{"server failure", func() error { return matchService.Fail(ctx, playing.ID, server) }},
		{"event", func() error {
			return serverService.RecordMatchEvent(ctx, playing.ID, server, uuid.Nil, uuid.New(), "match.round_finished", nil)
		}},
		{"event replay", func() error {
			return serverService.RecordMatchEvent(ctx, waiting.ID, server, wa, connectionID, "match.player_connected", nil)
		}},
	} {
		t.Run(tc.name, func(t *testing.T) {
			if err := tc.run(); !errors.Is(err, matches.ErrForbidden) {
				t.Fatalf("revoked game-server callback authorized: %v", err)
			}
		})
	}
	available, err := matchService.Available(ctx, "sumo", region)
	must(t, err)
	if available {
		t.Fatal("revoked server advertised available arena")
	}
	var freshA, freshB uuid.UUID
	for _, id := range []*uuid.UUID{&freshA, &freshB} {
		must(t, db.QueryRow(ctx, "INSERT INTO players(nickname) VALUES('unassigned') RETURNING id").Scan(id))
	}
	if _, err = matchService.Create(ctx, "sumo", season, freshA, freshB, region); !errors.Is(err, matches.ErrNoArena) {
		t.Fatalf("revoked server allocated a new match: %v", err)
	}
	for _, m := range []matches.Match{waiting, playing} {
		must(t, matchService.FailIfServerOffline(ctx, m.ID, server, 30*time.Second))
		var state string
		must(t, db.QueryRow(ctx, "SELECT status FROM matches WHERE id=$1", m.ID).Scan(&state))
		if state != "TECHNICAL_FAILURE" {
			t.Fatalf("revoked assigned server left active match %s: %s", m.ID, state)
		}
		var ratingCount int
		must(t, db.QueryRow(ctx, "SELECT count(*) FROM rating_transactions WHERE match_id=$1", m.ID).Scan(&ratingCount))
		if ratingCount != 0 {
			t.Fatalf("revocation gave Elo for match %s", m.ID)
		}
	}
}

func TestServerRevocationWinsAgainstCallbackWaitingOnMatchLock(t *testing.T) {
	db := database(t)
	ctx := t.Context()
	for _, name := range []string{"00002_integrity.sql", "00004_match_queue_integrity.sql", "00005_server_credential_revocation.sql", "00006_arena_readiness.sql", "00007_test_match_scope.sql", "00008_admission_receipts.sql"} {
		migration, err := os.ReadFile("../../migrations/" + name)
		must(t, err)
		up, _, ok := strings.Cut(string(migration), "-- +goose Down")
		if !ok {
			t.Fatal("migration without Down: " + name)
		}
		_, err = db.Exec(ctx, up)
		must(t, err)
	}
	serverService := gameservers.New(db)
	matchService := matches.New(db)
	region := uuid.NewString()
	server, _, err := serverService.Register(ctx, region, "127.0.0.1", []string{"sumo"}, 1)
	must(t, err)
	must(t, serverService.Heartbeat(ctx, server))
	arenaID, err := serverService.AddArena(ctx, server, "sumo", "race")
	must(t, err)
	must(t, serverService.SetArenaReady(ctx, server, arenaID, true))
	var season, a, b uuid.UUID
	must(t, db.QueryRow(ctx, "SELECT id FROM seasons WHERE status='ACTIVE'").Scan(&season))
	for _, id := range []*uuid.UUID{&a, &b} {
		must(t, db.QueryRow(ctx, "INSERT INTO players(nickname) VALUES('race') RETURNING id").Scan(id))
	}
	m, err := matchService.Create(ctx, "sumo", season, a, b, region)
	must(t, err)
	must(t, matchService.Accept(ctx, m.ID, a))
	must(t, matchService.Accept(ctx, m.ID, b))

	// Force the callback to wait on its first lock (match row). Revocation
	// needs only the server row and must commit before that callback proceeds.
	blocker, err := db.Begin(ctx)
	must(t, err)
	defer func() { _ = blocker.Rollback(context.WithoutCancel(ctx)) }()
	var locked uuid.UUID
	must(t, blocker.QueryRow(ctx, "SELECT id FROM matches WHERE id=$1 FOR UPDATE", m.ID).Scan(&locked))
	eventDone := make(chan error, 1)
	go func() {
		eventDone <- serverService.RecordMatchEvent(ctx, m.ID, server, a, uuid.New(), "match.player_connected", nil)
	}()
	select {
	case err := <-eventDone:
		t.Fatalf("callback bypassed held match lock: %v", err)
	case <-time.After(60 * time.Millisecond):
	}
	must(t, serverService.Revoke(ctx, server, "incident-response", "race regression"))
	must(t, blocker.Commit(ctx))
	select {
	case err := <-eventDone:
		if !errors.Is(err, matches.ErrForbidden) {
			t.Fatalf("callback passed revocation barrier: %v", err)
		}
	case <-time.After(3 * time.Second):
		t.Fatal("revocation/callback lock ordering deadlocked")
	}
	var connections int
	must(t, db.QueryRow(ctx, "SELECT count(*) FROM match_events WHERE match_id=$1 AND event_type='match.player_connected'", m.ID).Scan(&connections))
	if connections != 0 {
		t.Fatalf("revoked callback inserted %d connection events", connections)
	}
	// A shared server lock held by an authorized in-flight callback must
	// likewise serialize an operator's subsequent exclusive revocation.
	second, _, err := serverService.Register(ctx, region, "127.0.0.2", []string{"sumo"}, 1)
	must(t, err)
	serverLock, err := db.Begin(ctx)
	must(t, err)
	defer func() { _ = serverLock.Rollback(context.WithoutCancel(ctx)) }()
	must(t, serverLock.QueryRow(ctx, "SELECT id FROM game_servers WHERE id=$1 FOR SHARE", second).Scan(&locked))
	revokeDone := make(chan error, 1)
	go func() { revokeDone <- serverService.Revoke(ctx, second, "incident-response", "shared lock") }()
	select {
	case err := <-revokeDone:
		t.Fatalf("revocation bypassed server shared lock: %v", err)
	case <-time.After(60 * time.Millisecond):
	}
	must(t, serverLock.Commit(ctx))
	select {
	case err := <-revokeDone:
		must(t, err)
	case <-time.After(3 * time.Second):
		t.Fatal("server shared-lock and revocation deadlocked")
	}
}
