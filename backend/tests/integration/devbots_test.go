package integration_test

import (
	"errors"
	"os"
	"strings"
	"testing"

	"github.com/farin-works/luminants/backend/internal/devbots"
	"github.com/farin-works/luminants/backend/internal/gameservers"
	"github.com/farin-works/luminants/backend/internal/matches"
	"github.com/farin-works/luminants/backend/internal/matchmaking"
	"github.com/google/uuid"
)

func TestDevTestMatchDoesNotAffectPublicRatings(t *testing.T) {
	db := database(t)
	r := redisClient(t)
	ctx := t.Context()
	for _, name := range []string{
		"00002_integrity.sql", "00004_match_queue_integrity.sql", "00005_server_credential_revocation.sql",
		"00006_arena_readiness.sql", "00007_test_match_scope.sql", "00008_admission_receipts.sql",
	} {
		file, err := os.ReadFile("../../migrations/" + name)
		must(t, err)
		up, _, _ := strings.Cut(string(file), "-- +goose Down")
		_, err = db.Exec(ctx, up)
		must(t, err)
	}
	games := gameservers.New(db)
	match := matches.New(db)
	bots := devbots.New(db, match)
	region := uuid.NewString()[:24]
	server, _, err := games.Register(ctx, region, "127.0.0.1:25565", []string{"sumo"}, 2)
	must(t, err)
	must(t, games.Heartbeat(ctx, server))
	testArena, err := games.AddArenaScoped(ctx, server, "sumo", "test-arena", true)
	must(t, err)
	must(t, games.SetArenaReady(ctx, server, testArena, true))
	// The ranked scheduler must never see this dedicated test slot.
	ok, err := match.Available(ctx, "sumo", region)
	must(t, err)
	if ok {
		t.Fatal("test arena leaked into ranked matchmaking")
	}

	var real uuid.UUID
	must(t, db.QueryRow(ctx, "INSERT INTO players(nickname) VALUES('REAL-TEST') RETURNING id").Scan(&real))
	ely := uuid.New()
	_, err = db.Exec(ctx, "INSERT INTO auth_identities(player_id,provider,provider_user_id) VALUES($1,'ely.by',$2)", real, ely.String())
	must(t, err)

	request := devbots.Request{RequestID: uuid.New(), ModeID: "sumo", Region: region, Behavior: "passive", Action: "targeted", TargetPlayerID: real}
	created, err := bots.Create(ctx, request)
	must(t, err)
	if created.MatchID == nil || !created.TestMatch || created.BotID == uuid.Nil {
		t.Fatalf("not an assigned test match: %+v", created)
	}
	replayed, err := bots.Create(ctx, request)
	must(t, err)
	if replayed.BotID != created.BotID || *replayed.MatchID != *created.MatchID {
		t.Fatal("idempotent replay created another bot or match")
	}
	request.Behavior = "basic"
	if _, err = bots.Create(ctx, request); !errors.Is(err, devbots.ErrConflict) {
		t.Fatalf("different request reused ID: %v", err)
	}

	assigned, err := games.Assignments(ctx, server)
	must(t, err)
	if len(assigned) != 1 || !assigned[0].TestMatch || len(assigned[0].Participants) != 2 {
		t.Fatalf("test assignment missing: %+v", assigned)
	}
	var synthetic int
	for _, participant := range assigned[0].Participants {
		if participant.Synthetic {
			synthetic++
			if participant.ElyUUID != nil || participant.Behavior == nil || *participant.Behavior != "passive" {
				t.Fatalf("test bot identity not isolated: %+v", participant)
			}
		}
	}
	if synthetic != 1 {
		t.Fatal("expected one synthetic participant")
	}
	// Synthetic profiles have no Ely.by identity and cannot enter ranked queues.
	queue := matchmaking.New(db, r, match)
	if _, err = queue.Join(ctx, created.BotID, "sumo", region); !errors.Is(err, matchmaking.ErrIneligible) {
		t.Fatalf("synthetic participant entered ranked queue: %v", err)
	}
	must(t, match.Accept(ctx, *created.MatchID, real))
	_, err = db.Exec(ctx, `INSERT INTO match_admissions(match_id,player_id,server_id,ely_uuid)
		VALUES($1,$2,$3,$4)`, *created.MatchID, real, server, ely)
	must(t, err)
	must(t, games.RecordMatchEvent(ctx, *created.MatchID, server, real, uuid.New(), "match.player_connected", nil))
	must(t, games.RecordMatchEvent(ctx, *created.MatchID, server, created.BotID, uuid.New(), "match.player_connected", nil))
	must(t, match.Start(ctx, *created.MatchID, server))
	must(t, match.Finish(ctx, *created.MatchID, server, real, "NORMAL"))
	must(t, match.Finish(ctx, *created.MatchID, server, real, "NORMAL"))
	var total int
	must(t, db.QueryRow(ctx, "SELECT count(*) FROM rating_transactions WHERE match_id=$1", *created.MatchID).Scan(&total))
	if total != 0 {
		t.Fatal("test match produced rating transaction")
	}
	must(t, db.QueryRow(ctx, "SELECT count(*) FROM player_ratings WHERE player_id IN ($1,$2)", real, created.BotID).Scan(&total))
	if total != 0 {
		t.Fatal("test match changed public rating")
	}
	history, err := match.History(ctx, real, 10)
	must(t, err)
	if len(history) != 0 {
		t.Fatalf("test match entered public history: %+v", history)
	}
	must(t, bots.Cleanup(ctx, created.BotID))
}

func TestIsolatedTestQueuePairsBotOnlyWithOptedInPlayer(t *testing.T) {
	db := database(t)
	ctx := t.Context()
	for _, name := range []string{
		"00002_integrity.sql", "00004_match_queue_integrity.sql",
		"00005_server_credential_revocation.sql", "00006_arena_readiness.sql",
		"00007_test_match_scope.sql", "00008_admission_receipts.sql",
	} {
		file, err := os.ReadFile("../../migrations/" + name)
		must(t, err)
		up, _, _ := strings.Cut(string(file), "-- +goose Down")
		_, err = db.Exec(ctx, up)
		must(t, err)
	}
	serverSvc := gameservers.New(db)
	matchSvc := matches.New(db)
	dev := devbots.New(db, matchSvc)
	region := uuid.NewString()[:24]
	server, _, err := serverSvc.Register(ctx, region, "127.0.0.1:25565", []string{"sumo"}, 2)
	must(t, err)
	must(t, serverSvc.Heartbeat(ctx, server))
	arena, err := serverSvc.AddArenaScoped(ctx, server, "sumo", "synthetic-slot", true)
	must(t, err)
	must(t, serverSvc.SetArenaReady(ctx, server, arena, true))
	var player uuid.UUID
	must(t, db.QueryRow(ctx, "INSERT INTO players(nickname) VALUES('queue-real') RETURNING id").Scan(&player))
	_, err = db.Exec(ctx, "INSERT INTO auth_identities(player_id,provider,provider_user_id) VALUES($1,'ely.by',$2)", player, uuid.NewString())
	must(t, err)
	req := devbots.Request{RequestID: uuid.New(), ModeID: "sumo", Region: region, Behavior: "basic", Action: "enqueue"}
	bot, err := dev.Create(ctx, req)
	must(t, err)
	if bot.MatchID != nil || bot.Status != "QUEUED" {
		t.Fatalf("bot paired without real opt-in: %+v", bot)
	}
	var count int
	must(t, db.QueryRow(ctx, "SELECT count(*) FROM dev_test_queue WHERE player_id=$1", bot.BotID).Scan(&count))
	if count != 1 {
		t.Fatal("bot not actually queued")
	}
	paired, err := dev.EnqueueReal(ctx, devbots.TestPlayerRequest{PlayerID: player, ModeID: "sumo", Region: region})
	must(t, err)
	if paired.MatchID == nil || paired.Status != "ASSIGNED" {
		t.Fatalf("test queue failed to pair: %+v", paired)
	}
	replayed, err := dev.Create(ctx, req)
	must(t, err)
	if replayed.MatchID == nil || *replayed.MatchID != *paired.MatchID {
		t.Fatalf("queue request replay did not return assigned match: %+v", replayed)
	}
	must(t, db.QueryRow(ctx, "SELECT count(*) FROM dev_test_queue").Scan(&count))
	if count != 0 {
		t.Fatal("paired test participants remained queued")
	}
	var scope string
	must(t, db.QueryRow(ctx, "SELECT scope FROM matches WHERE id=$1", *paired.MatchID).Scan(&scope))
	if scope != "TEST" {
		t.Fatal("queued bot entered ranked match")
	}
}
