package integration_test

import (
	"context"
	"crypto/sha256"
	"encoding/json"
	"errors"
	"net/http"
	"net/http/httptest"
	"os"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/farin-works/luminants/backend/internal/auth"
	"github.com/farin-works/luminants/backend/internal/players"
	"github.com/farin-works/luminants/backend/internal/sessions"
	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/redis/go-redis/v9"
)

func must(t *testing.T, err error) {
	t.Helper()
	if err != nil {
		t.Fatal(err)
	}
}
func database(t *testing.T) *pgxpool.Pool {
	t.Helper()
	dsn := os.Getenv("DATABASE_URL")
	if dsn == "" {
		t.Skip("DATABASE_URL not set")
	}
	ctx, cancel := context.WithTimeout(t.Context(), 30*time.Second)
	defer cancel()
	admin, err := pgxpool.New(ctx, dsn)
	must(t, err)
	t.Cleanup(admin.Close)
	schema := "auth_test_" + strings.ReplaceAll(uuid.NewString(), "-", "")
	quoted := pgx.Identifier{schema}.Sanitize()
	_, err = admin.Exec(ctx, "CREATE SCHEMA "+quoted)
	must(t, err)
	t.Cleanup(func() {
		ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
		defer cancel()
		if _, err := admin.Exec(ctx, "DROP SCHEMA "+quoted+" CASCADE"); err != nil {
			t.Error(err)
		}
	})
	cfg, err := pgxpool.ParseConfig(dsn)
	must(t, err)
	cfg.ConnConfig.RuntimeParams["search_path"] = schema
	db, err := pgxpool.NewWithConfig(ctx, cfg)
	must(t, err)
	t.Cleanup(db.Close)
	for _, name := range []string{"00001_initial.sql", "00003_session_proof.sql"} {
		migration, err := os.ReadFile("../../migrations/" + name)
		must(t, err)
		up, _, ok := strings.Cut(string(migration), "-- +goose Down")
		if !ok {
			t.Fatalf("missing migration down marker: %s", name)
		}
		_, err = db.Exec(ctx, up)
		must(t, err)
	}
	return db
}
func redisClient(t *testing.T) *redis.Client {
	t.Helper()
	endpoint := os.Getenv("REDIS_URL")
	if endpoint == "" {
		t.Skip("REDIS_URL not set")
	}
	opts, err := redis.ParseURL(endpoint)
	must(t, err)
	r := redis.NewClient(opts)
	t.Cleanup(func() { must(t, r.Close()) })
	ctx, cancel := context.WithTimeout(t.Context(), 5*time.Second)
	defer cancel()
	must(t, r.Ping(ctx).Err())
	return r
}
func TestIdentityAndPreferences(t *testing.T) {
	db := database(t)
	svc := players.NewService(db)
	ctx := t.Context()
	identity := uuid.New()
	const n = 8
	var wg sync.WaitGroup
	results := make(chan players.Player, n)
	failures := make(chan error, n)
	for range n {
		wg.Go(func() { p, e := svc.ResolveElyIdentity(ctx, identity, "Steve"); results <- p; failures <- e })
	}
	wg.Wait()
	close(results)
	close(failures)
	for e := range failures {
		must(t, e)
	}
	var id uuid.UUID
	for p := range results {
		if id == uuid.Nil {
			id = p.ID
		}
		if p.ID != id {
			t.Fatal("duplicate player")
		}
	}
	var count int
	must(t, db.QueryRow(ctx, "SELECT count(*) FROM players").Scan(&count))
	if count != 1 {
		t.Fatalf("players=%d", count)
	}
	must(t, db.QueryRow(ctx, "SELECT count(*) FROM auth_identities").Scan(&count))
	if count != 1 {
		t.Fatalf("identities=%d", count)
	}
	p, err := svc.ResolveElyIdentity(ctx, identity, "Renamed")
	must(t, err)
	if p.ID != id || p.Nickname != "Renamed" {
		t.Fatalf("unexpected rename: %+v", p)
	}
	other, err := svc.ResolveElyIdentity(ctx, uuid.New(), "Renamed")
	must(t, err)
	if other.ID == id {
		t.Fatal("linked unrelated account by nickname")
	}
	p, err = svc.SetCountry(ctx, id, " kg ")
	must(t, err)
	if p.CountryCode == nil || *p.CountryCode != "KG" {
		t.Fatal("country normalization failed")
	}
	if _, err = svc.SetCountry(ctx, id, "123"); !errors.Is(err, players.ErrCountry) {
		t.Fatalf("invalid country: %v", err)
	}
	p, err = svc.Get(ctx, id)
	must(t, err)
	if p.CountryCode == nil || *p.CountryCode != "KG" {
		t.Fatal("country did not persist")
	}
	p, err = svc.SetCountry(ctx, id, "")
	must(t, err)
	if p.CountryCode != nil {
		t.Fatal("country not cleared")
	}
	_, err = db.Exec(ctx, `INSERT INTO player_sanctions(player_id,type,start_at,end_at,revoked_at) VALUES
 ($1,'active',now()-interval '1 hour',NULL,NULL),
 ($1,'expired',now()-interval '2 hours',now()-interval '1 hour',NULL),
 ($1,'future',now()+interval '1 hour',NULL,NULL),
 ($1,'revoked',now()-interval '1 hour',NULL,now()),
 ($2,'other',now()-interval '1 hour',NULL,NULL)`, id, other.ID)
	must(t, err)
	sanctions, err := svc.ActiveSanctions(ctx, id)
	must(t, err)
	if len(sanctions) != 1 || sanctions[0].Type != "active" {
		t.Fatalf("sanctions: %+v", sanctions)
	}
}
func TestSessionLifecycle(t *testing.T) {
	db := database(t)
	ctx := t.Context()
	providerID := uuid.New()
	p, err := players.NewService(db).ResolveElyIdentity(ctx, providerID, "Steve")
	must(t, err)
	svc := sessions.NewService(db, time.Hour, 2*time.Hour)
	original, err := svc.Issue(ctx, p.ID)
	must(t, err)
	if !original.ProofExpiresAt.After(original.ExpiresAt) || original.ProofExpiresAt.Sub(original.ExpiresAt) < 59*time.Minute {
		t.Fatalf("wrong proof deadline: %+v", original)
	}
	id, err := svc.Authenticate(ctx, original.Token)
	must(t, err)
	if id != p.ID {
		t.Fatal("wrong session owner")
	}
	var stored []byte
	must(t, db.QueryRow(ctx, "SELECT token_hash FROM auth_sessions WHERE player_id=$1", p.ID).Scan(&stored))
	hash := sha256.Sum256([]byte(original.Token))
	if string(stored) != string(hash[:]) {
		t.Fatal("incorrect stored digest")
	}
	// Concurrent refresh must permit exactly one successor.
	type outcome struct {
		session sessions.Session
		err     error
	}
	ch := make(chan outcome, 2)
	for range 2 {
		go func() { v, e := svc.Refresh(ctx, original.Token); ch <- outcome{v, e} }()
	}
	var successor sessions.Session
	successes := 0
	for range 2 {
		v := <-ch
		if v.err == nil {
			successes++
			successor = v.session
		} else if !errors.Is(v.err, sessions.ErrUnauthorized) {
			t.Fatal(v.err)
		}
	}
	if successes != 1 || successor.Token == original.Token {
		t.Fatal("refresh not single-use")
	}
	if !successor.ProofExpiresAt.Equal(original.ProofExpiresAt) {
		t.Fatal("refresh silently extended the Ely.by proof deadline")
	}
	if _, err = svc.Authenticate(ctx, original.Token); !errors.Is(err, sessions.ErrUnauthorized) {
		t.Fatalf("old token: %v", err)
	}
	id, err = svc.Authenticate(ctx, successor.Token)
	must(t, err)
	if id != p.ID {
		t.Fatal("wrong successor owner")
	}
	if _, err := svc.Reproof(ctx, successor.Token, uuid.New()); !errors.Is(err, sessions.ErrUnauthorized) {
		t.Fatalf("foreign Ely.by identity reproof: %v", err)
	}
	if _, err := svc.Authenticate(ctx, successor.Token); err != nil {
		t.Fatalf("rejected reproof consumed the original token: %v", err)
	}
	reproved, err := svc.Reproof(ctx, successor.Token, providerID)
	must(t, err)
	if !reproved.ProofExpiresAt.After(successor.ProofExpiresAt) || reproved.PlayerID != p.ID {
		t.Fatalf("reproof did not renew owner proof deadline: %+v", reproved)
	}
	if _, err = svc.Authenticate(ctx, successor.Token); !errors.Is(err, sessions.ErrUnauthorized) {
		t.Fatalf("reproof did not revoke old token: %v", err)
	}
	successor = reproved
	must(t, svc.Logout(ctx, successor.Token))
	if err = svc.Logout(ctx, successor.Token); !errors.Is(err, sessions.ErrUnauthorized) {
		t.Fatalf("revoked token reused for logout: %v", err)
	}
	if _, err = svc.Refresh(ctx, successor.Token); !errors.Is(err, sessions.ErrUnauthorized) {
		t.Fatalf("revoked refresh: %v", err)
	}
	if _, err = svc.Authenticate(ctx, successor.Token); !errors.Is(err, sessions.ErrUnauthorized) {
		t.Fatalf("revoked auth: %v", err)
	}
	expired, err := svc.Issue(ctx, p.ID)
	must(t, err)
	// Set timestamps in the past while preserving the migration CHECK.
	hash = sha256.Sum256([]byte(expired.Token))
	_, err = db.Exec(ctx, "UPDATE auth_sessions SET created_at=now()-interval '2 hours',expires_at=now()-interval '1 hour' WHERE token_hash=$1", hash[:])
	must(t, err)
	if _, err = svc.Authenticate(ctx, expired.Token); !errors.Is(err, sessions.ErrUnauthorized) {
		t.Fatalf("expired auth: %v", err)
	}
	if _, err = svc.Refresh(ctx, expired.Token); !errors.Is(err, sessions.ErrUnauthorized) {
		t.Fatalf("expired refresh: %v", err)
	}
	proofExpired, err := svc.Issue(ctx, p.ID)
	must(t, err)
	hash = sha256.Sum256([]byte(proofExpired.Token))
	_, err = db.Exec(ctx, "UPDATE auth_sessions SET proof_expires_at=now()-interval '1 second' WHERE token_hash=$1", hash[:])
	must(t, err)
	if _, err = svc.Authenticate(ctx, proofExpired.Token); !errors.Is(err, sessions.ErrUnauthorized) {
		t.Fatalf("accepted expired proof with unexpired bearer token: %v", err)
	}
	if _, err = svc.Refresh(ctx, proofExpired.Token); !errors.Is(err, sessions.ErrUnauthorized) {
		t.Fatalf("refreshed expired external proof: %v", err)
	}
	if _, err = svc.Reproof(ctx, proofExpired.Token, providerID); !errors.Is(err, sessions.ErrUnauthorized) {
		t.Fatalf("renewed expired session with unrelated proof: %v", err)
	}
	shortProof := sessions.NewService(db, 2*time.Hour, 30*time.Minute)
	capped, err := shortProof.Issue(ctx, p.ID)
	must(t, err)
	if capped.ExpiresAt.After(capped.ProofExpiresAt) {
		t.Fatal("session lifetime exceeds external proof lifetime")
	}
	capRefresh, err := shortProof.Refresh(ctx, capped.Token)
	must(t, err)
	if capRefresh.ExpiresAt.After(capped.ProofExpiresAt) || !capRefresh.ProofExpiresAt.Equal(capped.ProofExpiresAt) {
		t.Fatal("refresh bypassed the proof deadline cap")
	}
	active, err := svc.Issue(ctx, p.ID)
	must(t, err)
	_, err = db.Exec(ctx, "UPDATE players SET account_status='BANNED' WHERE id=$1", p.ID)
	must(t, err)
	if _, err = svc.Authenticate(ctx, active.Token); !errors.Is(err, sessions.ErrUnauthorized) {
		t.Fatalf("banned auth: %v", err)
	}
	if _, err = svc.Refresh(ctx, active.Token); !errors.Is(err, sessions.ErrUnauthorized) {
		t.Fatalf("banned refresh: %v", err)
	}
	if _, err = svc.Issue(ctx, p.ID); !errors.Is(err, sessions.ErrUnauthorized) {
		t.Fatalf("banned issue: %v", err)
	}
}
func TestChallengeProofLifecycle(t *testing.T) {
	if os.Getenv("REDIS_URL") == "" || os.Getenv("DATABASE_URL") == "" {
		t.Skip("DATABASE_URL and REDIS_URL required")
	}
	db := database(t)
	r := redisClient(t)
	ctx := t.Context()
	const limitKey = "auth:challenge:limit:steve"
	must(t, r.Del(ctx, limitKey).Err())
	t.Cleanup(func() {
		cleanup, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		defer cancel()
		if err := r.Del(cleanup, limitKey).Err(); err != nil {
			t.Error(err)
		}
	})
	identity := uuid.New()
	var status atomic.Int32
	status.Store(200)
	var calls atomic.Int32
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, req *http.Request) {
		calls.Add(1)
		if req.Method != "GET" || req.URL.Query().Get("username") != "Steve" || len(req.URL.Query().Get("serverId")) != 40 {
			t.Error("incorrect Ely.by request")
		}
		w.WriteHeader(int(status.Load()))
		if status.Load() == 200 {
			_ = json.NewEncoder(w).Encode(map[string]string{"id": identity.String(), "name": "Steve"})
		}
	}))
	t.Cleanup(server.Close)
	p := players.NewService(db)
	s := sessions.NewService(db, time.Hour, 2*time.Hour)
	svc := auth.NewService(r, p, s, auth.NewElyClient(server.URL, server.Client()), time.Minute)
	challenge := func() auth.Challenge {
		t.Helper()
		c, e := svc.Challenge(ctx, "Steve")
		must(t, e)
		t.Cleanup(func() {
			cctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
			defer cancel()
			must(t, r.Del(cctx, "auth:challenge:"+c.ID).Err())
		})
		if c.ID != c.ServerID || len(c.ID) != 40 {
			t.Fatal("invalid challenge")
		}
		ttl, e := r.PTTL(ctx, "auth:challenge:"+c.ID).Result()
		must(t, e)
		if ttl <= 0 || ttl > time.Minute {
			t.Fatalf("invalid TTL %v", ttl)
		}
		return c
	}
	c := challenge()
	type outcome struct {
		result auth.Result
		err    error
	}
	ch := make(chan outcome, 8)
	for range 8 {
		go func() { v, e := svc.Verify(ctx, c.ID); ch <- outcome{v, e} }()
	}
	successes := 0
	for range 8 {
		v := <-ch
		if v.err == nil {
			successes++
			id, e := s.Authenticate(ctx, v.result.Session.Token)
			must(t, e)
			if id != v.result.Player.ID {
				t.Fatal("invalid proof session")
			}
			if v.result.ElyUUID != identity {
				t.Fatal("authenticated response must bind the verified Ely.by UUID")
			}
		} else if !errors.Is(v.err, auth.ErrInvalidChallenge) {
			t.Fatal(v.err)
		}
	}
	if successes != 1 || calls.Load() != 1 {
		t.Fatalf("challenge replay: successes=%d upstream calls=%d", successes, calls.Load())
	}
	for _, code := range []int32{204, 503} {
		status.Store(code)
		c = challenge()
		if _, e := svc.Verify(ctx, c.ID); e == nil {
			t.Fatalf("accepted HTTP %d", code)
		}
		if _, e := svc.Verify(ctx, c.ID); !errors.Is(e, auth.ErrInvalidChallenge) {
			t.Fatalf("failed proof replay: %v", e)
		}
	}
	status.Store(200)
	c = challenge()
	// Expire the key on the real Redis server without a timing-dependent sleep.
	must(t, r.PExpireAt(ctx, "auth:challenge:"+c.ID, time.Now().Add(-time.Minute)).Err())
	before := calls.Load()
	if _, e := svc.Verify(ctx, c.ID); !errors.Is(e, auth.ErrInvalidChallenge) {
		t.Fatalf("expired proof: %v", e)
	}
	if calls.Load() != before {
		t.Fatal("expired challenge called upstream")
	}
	var count int
	must(t, db.QueryRow(ctx, "SELECT count(*) FROM auth_sessions").Scan(&count))
	if count != 1 {
		t.Fatalf("failed/replayed challenge issued sessions: %d", count)
	}
}

func TestReproofChallengeCannotCrossPlayerIdentity(t *testing.T) {
	if os.Getenv("REDIS_URL") == "" || os.Getenv("DATABASE_URL") == "" {
		t.Skip("DATABASE_URL and REDIS_URL required")
	}
	db := database(t)
	r := redisClient(t)
	ctx := t.Context()
	identity := uuid.New()
	playerService := players.NewService(db)
	ownerName := "P" + strings.ReplaceAll(uuid.NewString(), "-", "")[:8]
	foreignName := "P" + strings.ReplaceAll(uuid.NewString(), "-", "")[:8]
	owner, err := playerService.ResolveElyIdentity(ctx, identity, ownerName)
	must(t, err)
	sessionService := sessions.NewService(db, time.Hour, 2*time.Hour)
	first, err := sessionService.Issue(ctx, owner.ID)
	must(t, err)

	var providerName atomic.Value
	providerName.Store(ownerName)
	var providerID atomic.Value
	providerID.Store(identity.String())
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		_ = json.NewEncoder(w).Encode(map[string]string{
			"id": providerID.Load().(string), "name": providerName.Load().(string),
		})
	}))
	t.Cleanup(server.Close)
	svc := auth.NewService(r, playerService, sessionService, auth.NewElyClient(server.URL, server.Client()), time.Minute)
	challenge := func(name string) auth.Challenge {
		t.Helper()
		c, err := svc.Challenge(ctx, name)
		must(t, err)
		t.Cleanup(func() {
			cleanup, cancel := context.WithTimeout(context.Background(), 5*time.Second)
			defer cancel()
			if err := r.Del(cleanup, "auth:challenge:"+c.ID, "auth:challenge:limit:"+strings.ToLower(name)).Err(); err != nil {
				t.Error(err)
			}
		})
		return c
	}
	c := challenge(ownerName)
	reproved, err := svc.VerifyAndReproof(ctx, c.ID, first.Token)
	must(t, err)
	if reproved.ElyUUID != identity || reproved.Player.ID != owner.ID || reproved.Session.PlayerID != owner.ID {
		t.Fatalf("reproof changed owner: %+v", reproved)
	}
	if !reproved.Session.ProofExpiresAt.After(first.ProofExpiresAt) {
		t.Fatal("fresh proof did not renew deadline")
	}
	if _, err := svc.VerifyAndReproof(ctx, c.ID, reproved.Session.Token); !errors.Is(err, auth.ErrInvalidChallenge) {
		t.Fatalf("reused successful proof: %v", err)
	}
	if _, err := sessionService.Authenticate(ctx, first.Token); !errors.Is(err, sessions.ErrUnauthorized) {
		t.Fatalf("reproof did not revoke previous session: %v", err)
	}

	providerName.Store(foreignName)
	providerID.Store(uuid.NewString())
	c = challenge(foreignName)
	if _, err := svc.VerifyAndReproof(ctx, c.ID, reproved.Session.Token); !errors.Is(err, sessions.ErrUnauthorized) {
		t.Fatalf("accepted foreign Ely.by proof: %v", err)
	}
	if _, err := svc.Verify(ctx, c.ID); !errors.Is(err, auth.ErrInvalidChallenge) {
		t.Fatalf("foreign proof was reusable: %v", err)
	}
	if id, err := sessionService.Authenticate(ctx, reproved.Session.Token); err != nil || id != owner.ID {
		t.Fatalf("foreign proof destroyed valid owner's session: id=%v err=%v", id, err)
	}
	var identities int
	must(t, db.QueryRow(ctx, "SELECT count(*) FROM auth_identities").Scan(&identities))
	if identities != 1 {
		t.Fatalf("foreign proof created an account: identities=%d", identities)
	}
}

func TestChallengeCreationDoesNotLockOutUsername(t *testing.T) {
	r := redisClient(t)
	ctx := t.Context()
	name := "User" + strings.ReplaceAll(uuid.NewString(), "-", "")[:8]
	service := auth.NewService(r, nil, nil, nil, time.Minute)
	for range 6 {
		challenge, err := service.Challenge(ctx, name)
		must(t, err)
		t.Cleanup(func() {
			cleanup, cancel := context.WithTimeout(context.Background(), 3*time.Second)
			defer cancel()
			_ = r.Del(cleanup, "auth:challenge:"+challenge.ID).Err()
		})
	}
}
