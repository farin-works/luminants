package leaderboards

import (
	"context"
	"fmt"
	"math"

	"github.com/farin-works/luminants/backend/internal/persistence/db"
	"github.com/farin-works/luminants/backend/internal/ratings"
	"github.com/google/uuid"
	"github.com/jackc/pgx/v5/pgxpool"
)

type Service struct{ queries *db.Queries }

func New(pool *pgxpool.Pool) *Service { return &Service{queries: db.New(pool)} }

type Entry struct {
	Rank          int          `json:"rank"`
	PlayerID      uuid.UUID    `json:"playerId"`
	Nickname      string       `json:"nickname"`
	Elo           int          `json:"elo"`
	MatchesPlayed int          `json:"matchesPlayed"`
	Wins          int          `json:"wins"`
	Losses        int          `json:"losses"`
	Tier          ratings.Tier `json:"tier"`
}

func (s *Service) List(ctx context.Context, modeID string, seasonID uuid.UUID, limit, offset, topLimit int) ([]Entry, error) {
	if limit < 1 || limit > 100 || offset < 0 || offset > math.MaxInt32 {
		return nil, fmt.Errorf("invalid pagination")
	}
	rows, err := s.queries.ListLeaderboard(ctx, db.ListLeaderboardParams{ModeID: modeID, SeasonID: seasonID, Limit: int32(limit), Offset: int32(offset)})
	if err != nil {
		return nil, err
	}
	entries := make([]Entry, 0, len(rows))
	for _, row := range rows {
		e := Entry{Rank: int(row.Rank), PlayerID: row.PlayerID, Nickname: row.Nickname, Elo: int(row.Elo), MatchesPlayed: int(row.MatchesPlayed), Wins: int(row.Wins), Losses: int(row.Losses)}
		e.Tier = ratings.Classify(e.Elo, e.MatchesPlayed, e.Rank, topLimit)
		entries = append(entries, e)
	}
	return entries, nil
}
