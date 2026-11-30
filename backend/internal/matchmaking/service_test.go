package matchmaking

import (
	"github.com/google/uuid"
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
