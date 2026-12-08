package e2e_test

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"os"
	"strings"
	"testing"
	"time"

	"github.com/coder/websocket"
	"github.com/farin-works/luminants/backend/internal/auth"
	"github.com/farin-works/luminants/backend/internal/config"
	"github.com/farin-works/luminants/backend/internal/connectpermits"
	"github.com/farin-works/luminants/backend/internal/gameservers"
	"github.com/farin-works/luminants/backend/internal/matches"
	"github.com/farin-works/luminants/backend/internal/matchmaking"
	"github.com/farin-works/luminants/backend/internal/persistence"
	"github.com/farin-works/luminants/backend/internal/players"
	"github.com/farin-works/luminants/backend/internal/realtime"
	"github.com/farin-works/luminants/backend/internal/sessions"
	"github.com/farin-works/luminants/backend/internal/transport"
	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/redis/go-redis/v9"
)

func require(t *testing.T, err error) {
	t.Helper()
	if err != nil {
		t.Fatal(err)
	}
}

// Open an isolated PostgreSQL schema and an otherwise unused Redis logical DB.
// The test never flushes a shared Redis database or drops an existing schema.
func environment(t *testing.T) (*persistence.Store, string) {
	t.Helper()
	dsn := os.Getenv("DATABASE_URL")
	redisURL := os.Getenv("REDIS_URL")
	if dsn == "" || redisURL == "" {
		t.Skip("set DATABASE_URL and REDIS_URL for PostgreSQL/Redis e2e")
	}
	ctx := t.Context()
	admin, err := pgxpool.New(ctx, dsn)
	require(t, err)
	t.Cleanup(admin.Close)
	schema := "luminants_e2e_" + strings.ReplaceAll(uuid.NewString(), "-", "")
	quoted := pgx.Identifier{schema}.Sanitize()
	_, err = admin.Exec(ctx, "CREATE SCHEMA "+quoted)
	require(t, err)
	t.Cleanup(func() {
		cleanup, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		defer cancel()
		if _, err := admin.Exec(cleanup, "DROP SCHEMA "+quoted+" CASCADE"); err != nil {
			t.Error(err)
		}
	})
	cfg, err := pgxpool.ParseConfig(dsn)
	require(t, err)
	cfg.ConnConfig.RuntimeParams["search_path"] = schema
	db, err := pgxpool.NewWithConfig(ctx, cfg)
	require(t, err)
	t.Cleanup(db.Close)
	for _, migration := range []string{"00001_initial.sql", "00002_integrity.sql", "00003_session_proof.sql", "00004_match_queue_integrity.sql", "00005_server_credential_revocation.sql", "00006_arena_readiness.sql", "00007_test_match_scope.sql", "00008_admission_receipts.sql"} {
		contents, err := os.ReadFile("../../migrations/" + migration)
		require(t, err)
		up, _, ok := strings.Cut(string(contents), "-- +goose Down")
		if !ok {
			t.Fatalf("invalid migration %s", migration)
		}
		_, err = db.Exec(ctx, up)
		require(t, err)
	}
	options, err := redis.ParseURL(redisURL)
	require(t, err)
	options.DB = 15
	r := redis.NewClient(options)
	t.Cleanup(func() { _ = r.Close() })
	require(t, r.Ping(ctx).Err())
	// Only use a dedicated empty Redis DB because queue hashes have global names.
	count, err := r.DBSize(ctx).Result()
	require(t, err)
	if count != 0 {
		t.Skip("Redis DB 15 is not empty; supply an isolated Redis instance")
	}
	t.Cleanup(func() {
		cleanup, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		defer cancel()
		_ = r.Del(cleanup, "luminants:{queue}:entries", "luminants:{queue}:ordered", "luminants:{queue}:claims", "luminants:{queue}:expiry").Err()
	})
	return &persistence.Store{DB: db, Redis: r}, redisURL
}

func post(t *testing.T, client *http.Client, base, path, bearer string, body any, want int) map[string]json.RawMessage {
	t.Helper()
	encoded, err := json.Marshal(body)
	require(t, err)
	req, err := http.NewRequestWithContext(t.Context(), "POST", base+path, bytes.NewReader(encoded))
	require(t, err)
	req.Header.Set("Content-Type", "application/json")
	if bearer != "" {
		req.Header.Set("Authorization", "Bearer "+bearer)
	}
	resp, err := client.Do(req)
	require(t, err)
	defer func() { _ = resp.Body.Close() }()
	raw, err := io.ReadAll(io.LimitReader(resp.Body, 64*1024))
	require(t, err)
	if resp.StatusCode != want {
		t.Fatalf("%s returned %d, want %d: %s", path, resp.StatusCode, want, raw)
	}
	var doc map[string]json.RawMessage
	if len(raw) > 0 {
		require(t, json.Unmarshal(raw, &doc))
	}
	return doc
}

func get(t *testing.T, client *http.Client, base, path, bearer string, want int) map[string]json.RawMessage {
	t.Helper()
	req, err := http.NewRequestWithContext(t.Context(), "GET", base+path, nil)
	require(t, err)
	if bearer != "" {
		req.Header.Set("Authorization", "Bearer "+bearer)
	}
	resp, err := client.Do(req)
	require(t, err)
	defer func() { _ = resp.Body.Close() }()
	raw, err := io.ReadAll(io.LimitReader(resp.Body, 64*1024))
	require(t, err)
	if resp.StatusCode != want {
		t.Fatalf("%s returned %d, want %d: %s", path, resp.StatusCode, want, raw)
	}
	var doc map[string]json.RawMessage
	require(t, json.Unmarshal(raw, &doc))
	return doc
}

type wsPeer struct {
	conn *websocket.Conn
	t    *testing.T
	seq  int
}

func dial(t *testing.T, base string) *wsPeer {
	t.Helper()
	ctx, cancel := context.WithTimeout(t.Context(), 5*time.Second)
	defer cancel()
	conn, _, err := websocket.Dial(ctx, "ws"+strings.TrimPrefix(base, "http")+"/v1/realtime", nil)
	require(t, err)
	t.Cleanup(func() { _ = conn.Close(websocket.StatusNormalClosure, "") })
	return &wsPeer{conn: conn, t: t}
}

func (p *wsPeer) send(kind string, data any) {
	p.t.Helper()
	p.seq++
	msg := map[string]any{"v": 1, "requestId": fmt.Sprintf("test-%d", p.seq), "type": kind, "data": data}
	raw, err := json.Marshal(msg)
	require(p.t, err)
	ctx, cancel := context.WithTimeout(p.t.Context(), 5*time.Second)
	defer cancel()
	require(p.t, p.conn.Write(ctx, websocket.MessageText, raw))
}

func (p *wsPeer) receive(kind string) map[string]json.RawMessage {
	p.t.Helper()
	ctx, cancel := context.WithTimeout(p.t.Context(), 10*time.Second)
	defer cancel()
	for {
		_, raw, err := p.conn.Read(ctx)
		require(p.t, err)
		var event struct {
			Type string                     `json:"type"`
			Data map[string]json.RawMessage `json:"data"`
		}
		require(p.t, json.Unmarshal(raw, &event))
		if event.Type == "error" && kind != "error" {
			p.t.Fatalf("realtime error %s", raw)
		}
		if event.Type == kind {
			return event.Data
		}
	}
}

type playerSession struct {
	id    uuid.UUID
	ely   uuid.UUID
	token string
	ws    *wsPeer
}

func (p *wsPeer) authenticate(name string, ely uuid.UUID) playerSession {
	p.t.Helper()
	p.send("auth.challenge", map[string]string{"username": name})
	challenge := p.receive("auth.challenge")
	var id string
	require(p.t, json.Unmarshal(challenge["challenge_id"], &id))
	if len(id) != 40 {
		p.t.Fatalf("wrong challenge %q", id)
	}
	p.send("auth.verify", map[string]string{"challengeId": id})
	result := p.receive("auth.authenticated")
	var authenticated struct {
		Player struct {
			ID uuid.UUID `json:"id"`
		} `json:"player"`
		Session struct {
			Token string `json:"token"`
		} `json:"session"`
	}
	encoded, err := json.Marshal(result)
	require(p.t, err)
	require(p.t, json.Unmarshal(encoded, &authenticated))
	if authenticated.Player.ID == uuid.Nil || authenticated.Session.Token == "" {
		p.t.Fatal("missing session")
	}
	p.receive("session.snapshot")
	return playerSession{id: authenticated.Player.ID, ely: ely, token: authenticated.Session.Token, ws: p}
}

// TestFullFlow exercises the same REST, WS and protected Game API boundaries
// future Fabric and Purpur integrations will use. Ely.by is a mock HTTP server
// because live Ely.by challenge behavior remains a separate verification gate.
func TestFullFlow(t *testing.T) {
	store, _ := environment(t)
	ctx := t.Context()
	identities := map[string]uuid.UUID{"Steve": uuid.New(), "Alex": uuid.New()}
	ely := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/session/hasJoined" || r.URL.Query().Get("serverId") == "" {
			http.Error(w, "bad proof", 400)
			return
		}
		name := r.URL.Query().Get("username")
		id, ok := identities[name]
		if !ok {
			w.WriteHeader(204)
			return
		}
		_ = json.NewEncoder(w).Encode(map[string]any{"id": id.String(), "name": name})
	}))
	defer ely.Close()
	bootstrap := strings.Repeat("s", 40)
	cfg := config.Config{AppEnv: "test", ServerAPIKey: bootstrap, MatchHistoryLimit: 30, TopLimit: 1000, SessionTTL: time.Minute, ChallengeTTL: 30 * time.Second, MatchJoinTimeout: 30 * time.Second, MatchAcceptTimeout: 15 * time.Second, ServerHeartbeatTTL: 30 * time.Second}
	ps := players.NewService(store.DB)
	ss := sessions.NewService(store.DB, cfg.SessionTTL, 24*time.Hour)
	as := auth.NewService(store.Redis, ps, ss, auth.NewElyClient(ely.URL+"/session/hasJoined", ely.Client()), cfg.ChallengeTTL)
	ms := matches.New(store.DB)
	qs := matchmaking.New(store.DB, store.Redis, ms)
	gs := gameservers.New(store.DB)
	permits := connectpermits.New(store.DB, store.Redis, cfg.MatchJoinTimeout)
	log := slog.New(slog.NewTextHandler(io.Discard, nil))
	h := transport.New(store, cfg, ss, log)
	ws := realtime.New(as, ss, qs, ms, store.DB, log)
	ws.Presence = store.Redis
	h.Realtime = ws
	h.Permits = permits
	h.Internal = (&transport.GameAPI{Servers: gs, Matches: ms, Config: cfg, Permits: permits}).Routes()
	server := httptest.NewServer(h.Router())
	defer server.Close()
	defer ws.Close()
	client := server.Client()
	get(t, client, server.URL, "/health/ready", "", 200)
	registered := post(t, client, server.URL, "/internal/v1/servers/register", bootstrap, map[string]any{"region": "eu-test", "address": "127.0.0.1:25565", "supportedModes": []string{"sumo"}, "capacity": 1}, 201)
	var serverID uuid.UUID
	var credential string
	require(t, json.Unmarshal(registered["serverId"], &serverID))
	require(t, json.Unmarshal(registered["credential"], &credential))
	post(t, client, server.URL, "/internal/v1/servers/heartbeat", credential, map[string]any{}, 200)
	registeredArena := post(t, client, server.URL, "/internal/v1/servers/arenas", credential, map[string]any{"modeId": "sumo", "name": "Arena 1"}, 201)
	var arenaID uuid.UUID
	require(t, json.Unmarshal(registeredArena["arenaId"], &arenaID))
	post(t, client, server.URL, "/internal/v1/servers/arenas/"+arenaID.String()+"/readiness", credential, map[string]any{"ready": true}, 200)
	owner := dial(t, server.URL)
	owner.send("auth.challenge", map[string]string{"username": "Steve"})
	proof := owner.receive("auth.challenge")
	var challengeID string
	require(t, json.Unmarshal(proof["challenge_id"], &challengeID))
	stranger := dial(t, server.URL)
	stranger.send("auth.verify", map[string]string{"challengeId": challengeID})
	stranger.receive("error")
	a := owner.authenticate("Steve", identities["Steve"])
	b := dial(t, server.URL).authenticate("Alex", identities["Alex"])
	a.ws.send("auth.resume", map[string]string{"token": b.token})
	a.ws.receive("error")
	a.ws.send("session.snapshot", map[string]any{})
	snapshot := a.ws.receive("session.snapshot")
	var snapshotID uuid.UUID
	require(t, json.Unmarshal(snapshot["playerId"], &snapshotID))
	if snapshotID != a.id {
		t.Fatal("socket identity changed")
	}
	for _, p := range []playerSession{a, b} {
		p.ws.send("queue.join", map[string]string{"modeId": "sumo", "region": "eu-test"})
		p.ws.receive("queue.joined")
	}
	found, err := qs.MatchOnce(ctx)
	require(t, err)
	if found == nil || found.Status != "AWAITING_ACCEPTANCE" {
		t.Fatalf("match not found: %+v", found)
	}
	assignments := get(t, client, server.URL, "/internal/v1/servers/assignments", credential, 200)
	var list []json.RawMessage
	require(t, json.Unmarshal(assignments["items"], &list))
	if len(list) != 1 {
		t.Fatalf("expected one assignment, got %d", len(list))
	}
	for _, p := range []playerSession{a, b} {
		p.ws.send("match.accept", map[string]string{"matchId": found.ID.String()})
		snapshot := p.ws.receive("session.snapshot")
		var resumed struct {
			SelfAccepted bool `json:"selfAccepted"`
		}
		require(t, json.Unmarshal(snapshot["match"], &resumed))
		if !resumed.SelfAccepted {
			t.Fatal("accepted match lost selfAccepted on snapshot")
		}
	}
	for _, p := range []playerSession{a, b} {
		path := "/v1/matches/" + found.ID.String() + "/connect-permit"
		permit := post(t, client, server.URL, path, p.token, map[string]any{}, 200)
		var token string
		require(t, json.Unmarshal(permit["token"], &token))
		post(t, client, server.URL, "/internal/v1/matches/"+found.ID.String()+"/verify-permit", credential, map[string]any{"playerId": p.id, "token": strings.Repeat("A", 43)}, 403)
		verified := post(t, client, server.URL, "/internal/v1/matches/"+found.ID.String()+"/verify-permit", credential, map[string]any{"playerId": p.id, "token": token}, 200)
		var elyUUID uuid.UUID
		require(t, json.Unmarshal(verified["elyUuid"], &elyUUID))
		if elyUUID != p.ely {
			t.Fatal("verified wrong Ely.by identity")
		}
		post(t, client, server.URL, "/internal/v1/matches/"+found.ID.String()+"/verify-permit", credential, map[string]any{"playerId": p.id, "token": token}, 403)
		post(t, client, server.URL, "/internal/v1/matches/"+found.ID.String()+"/player-connected", credential, map[string]any{"playerId": p.id, "eventId": uuid.New()}, 200)
	}
	post(t, client, server.URL, "/internal/v1/matches/"+found.ID.String()+"/start", credential, map[string]any{}, 200)
	post(t, client, server.URL, "/internal/v1/matches/"+found.ID.String()+"/events", credential,
		map[string]any{"eventId": uuid.New(), "type": "match.round_finished",
			"data": map[string]any{"scoreA": 3, "scoreB": 1, "winnerId": a.id}}, 200)
	finish := map[string]any{"winnerId": a.id, "reason": "NORMAL", "eventId": uuid.New()}
	post(t, client, server.URL, "/internal/v1/matches/"+found.ID.String()+"/finish", credential, finish, 200)
	post(t, client, server.URL, "/internal/v1/matches/"+found.ID.String()+"/finish", credential, finish, 200)
	result := get(t, client, server.URL, "/v1/matches/"+found.ID.String(), a.token, 200)
	var scoreA, scoreB, rounds int
	require(t, json.Unmarshal(result["scoreA"], &scoreA))
	require(t, json.Unmarshal(result["scoreB"], &scoreB))
	require(t, json.Unmarshal(result["roundsPlayed"], &rounds))
	if scoreA != 3 || scoreB != 1 || rounds != 1 {
		t.Fatalf("authoritative match score/round missing: %d:%d rounds %d", scoreA, scoreB, rounds)
	}
	var eloA, eloB int
	require(t, store.DB.QueryRow(ctx, "SELECT elo FROM player_ratings WHERE player_id=$1 AND mode_id='sumo'", a.id).Scan(&eloA))
	require(t, store.DB.QueryRow(ctx, "SELECT elo FROM player_ratings WHERE player_id=$1 AND mode_id='sumo'", b.id).Scan(&eloB))
	if eloA != 1016 || eloB != 984 {
		t.Fatalf("Elo after one match: %d/%d", eloA, eloB)
	}
	var n int
	require(t, store.DB.QueryRow(ctx, "SELECT count(*) FROM rating_transactions WHERE match_id=$1", found.ID).Scan(&n))
	if n != 2 {
		t.Fatalf("replay created %d ledger rows", n)
	}
	get(t, client, server.URL, "/v1/players/"+a.id.String()+"/ratings", "", 200)
	get(t, client, server.URL, "/v1/players/"+a.id.String()+"/matches?mode=sumo", "", 200)
	get(t, client, server.URL, "/v1/leaderboards/sumo", "", 200)
	resume := dial(t, server.URL)
	resume.send("auth.resume", map[string]string{"token": a.token})
	resume.receive("auth.resumed")
	resume.receive("session.snapshot")
	get(t, client, server.URL, "/v1/me", a.token, 200)
	post(t, client, server.URL, "/v1/sessions/revoke", a.token, map[string]any{}, 204)
	get(t, client, server.URL, "/v1/me", a.token, 401)
	resume.send("session.snapshot", map[string]any{})
	resume.receive("error")
}
