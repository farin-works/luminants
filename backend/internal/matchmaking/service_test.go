package matchmaking

import (
	"context"
	"encoding/json"
	"github.com/google/uuid"
	"github.com/redis/go-redis/v9"
	"os"
	"testing"
	"time"
)

func TestCompatibility(t *testing.T) {
	now := time.Now()
	a := Entry{PlayerID: uuid.New(), SeasonID: uuid.New(), ModeID: "sumo", Region: "eu", Elo: 1000, JoinedAt: now}
	b := a
	b.PlayerID = uuid.New()
	for _, tc := range []struct {
		name   string
		change func(*Entry, *Entry)
		want   bool
	}{
		{"equal", func(a, b *Entry) {}, true},
		{"boundary", func(a, b *Entry) { b.Elo = 1100 }, true},
		{"too far", func(a, b *Entry) { b.Elo = 1101 }, false},
		{"expanded", func(a, b *Entry) { a.JoinedAt = now.Add(-15 * time.Second); b.JoinedAt = a.JoinedAt; b.Elo = 1150 }, true},
		{"new arrival", func(a, b *Entry) { a.JoinedAt = now.Add(-time.Hour); b.Elo = 1150 }, false},
		{"different region", func(a, b *Entry) { b.Region = "asia" }, false},
		{"different mode", func(a, b *Entry) { b.ModeID = "uhc" }, false},
		{"different season", func(a, b *Entry) { b.SeasonID = uuid.New() }, false},
		{"self", func(a, b *Entry) { b.PlayerID = a.PlayerID }, false},
		{"maximum spread", func(a, b *Entry) { a.JoinedAt = now.Add(-time.Hour); b.JoinedAt = a.JoinedAt; b.Elo = 1601 }, false},
	} {
		t.Run(tc.name, func(t *testing.T) {
			x, y := a, b
			tc.change(&x, &y)
			if got := compatible(x, y, now); got != tc.want {
				t.Fatalf("got %v want %v", got, tc.want)
			}
		})
	}
}

func TestGroupSchedulerBoundsScanAndVisitsSparseGroup(t *testing.T) {
	endpoint := os.Getenv("MATCHMAKING_TEST_REDIS_URL")
	if endpoint == "" {
		t.Skip("MATCHMAKING_TEST_REDIS_URL (disposable Redis DB) required")
	}
	opts, err := redis.ParseURL(endpoint)
	if err != nil {
		t.Fatal(err)
	}
	r := redis.NewClient(opts)
	t.Cleanup(func() { _ = r.Close() })
	ctx := t.Context()
	var joined []string
	join := func(region string) string {
		t.Helper()
		v := Entry{PlayerID: uuid.New(), ModeID: "sumo", Region: region, SeasonID: uuid.NewSHA1(uuid.NameSpaceDNS, []byte("test-season")), Ticket: uuid.New()}
		v.JoinedAt = time.Now().UTC()
		raw, err := json.Marshal(v)
		if err != nil {
			t.Fatal(err)
		}
		id := v.PlayerID.String()
		joined = append(joined, id)
		if n, err := joinScript.Run(ctx, r, keys(), id, string(raw), 60000, groupKey(v)).Int(); err != nil || n != 1 {
			t.Fatalf("join failed: n=%d err=%v", n, err)
		}
		return id
	}
	defer func() {
		cleanup, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		defer cancel()
		for _, id := range joined {
			if err := leaveScript.Run(cleanup, r, keys(), id).Err(); err != nil {
				t.Error(err)
			}
		}
	}()
	for range 180 {
		join("common")
	}
	lastInCommon := joined[len(joined)-1]
	targetA, targetB := join("rare"), join("rare")
	seen := make(map[string]bool)
	for range 8 {
		ids, err := scanGroupScript.Run(ctx, r, keys(), queueWindow).StringSlice()
		if err != nil {
			t.Fatal(err)
		}
		if len(ids) > queueWindow {
			t.Fatalf("scan returned %d IDs, max %d", len(ids), queueWindow)
		}
		for _, id := range ids {
			seen[id] = true
		}
	}
	if !seen[targetA] || !seen[targetB] || !seen[lastInCommon] || !seen[joined[0]] {
		t.Fatalf("group scheduler starved one of the groups or the end of a large group: first=%t last=%t rare=%t/%t", seen[joined[0]], seen[lastInCommon], seen[targetA], seen[targetB])
	}
}
