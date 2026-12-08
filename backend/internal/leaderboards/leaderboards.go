package leaderboards

import (
	"context"
	"fmt"
	"math"

	"github.com/farin-works/luminants/backend/internal/ratings"
	"github.com/google/uuid"
	"github.com/jackc/pgx/v5/pgxpool"
)

type Service struct{ db *pgxpool.Pool }

func New(pool *pgxpool.Pool) *Service { return &Service{db: pool} }

type Entry struct {
	Rank          int          `json:"rank"`
	Position      int          `json:"position"`
	PlayerID      uuid.UUID    `json:"playerId"`
	Nickname      string       `json:"nickname"`
	CountryCode   *string      `json:"countryCode"`
	Elo           int          `json:"elo"`
	MatchesPlayed int          `json:"matchesPlayed"`
	Wins          int          `json:"wins"`
	Losses        int          `json:"losses"`
	Winrate       float64      `json:"winrate"`
	Tier          ratings.Tier `json:"tier"`
}

func (s *Service) List(ctx context.Context, modeID string, seasonID uuid.UUID, limit, offset, topLimit int) ([]Entry, error) {
	if limit < 1 || limit > 100 || offset < 0 || offset > math.MaxInt32 {
		return nil, fmt.Errorf("invalid pagination")
	}
	rows, err := s.db.Query(ctx, `SELECT row_number() OVER (ORDER BY r.elo DESC,r.player_id),r.player_id,p.nickname,p.country_code,r.elo,r.matches_played,r.wins,r.losses
		FROM player_ratings r JOIN players p ON p.id=r.player_id
		WHERE r.mode_id=$1 AND r.season_id=$2 AND r.matches_played>=10 AND p.account_status='ACTIVE' AND NOT p.is_synthetic
		AND NOT EXISTS(SELECT 1 FROM player_sanctions s WHERE s.player_id=r.player_id AND s.revoked_at IS NULL AND s.start_at<=now() AND (s.end_at IS NULL OR s.end_at>now()))
		ORDER BY r.elo DESC,r.player_id LIMIT $3 OFFSET $4`, modeID, seasonID, limit, offset)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	entries := make([]Entry, 0)
	for rows.Next() {
		var e Entry
		if err := rows.Scan(&e.Rank, &e.PlayerID, &e.Nickname, &e.CountryCode, &e.Elo, &e.MatchesPlayed, &e.Wins, &e.Losses); err != nil {
			return nil, err
		}
		e.Tier = ratings.Classify(e.Elo, e.MatchesPlayed, e.Rank, topLimit)
		e.Position = e.Rank
		if e.MatchesPlayed > 0 {
			e.Winrate = 100 * float64(e.Wins) / float64(e.MatchesPlayed)
		}
		entries = append(entries, e)
	}
	return entries, rows.Err()
}

// Position uses the same stable rank order as List.
func (s *Service) Position(ctx context.Context, modeID string, seasonID, playerID uuid.UUID) (int, error) {
	var position int
	err := s.db.QueryRow(ctx, `SELECT position FROM (
		SELECT r.player_id,row_number() OVER (ORDER BY r.elo DESC,r.player_id) AS position
		FROM player_ratings r JOIN players p ON p.id=r.player_id
		WHERE r.mode_id=$1 AND r.season_id=$2 AND r.matches_played>=10 AND p.account_status='ACTIVE' AND NOT p.is_synthetic
		AND NOT EXISTS(SELECT 1 FROM player_sanctions s WHERE s.player_id=r.player_id AND s.revoked_at IS NULL AND s.start_at<=now() AND (s.end_at IS NULL OR s.end_at>now()))
	) leaderboard WHERE player_id=$3`, modeID, seasonID, playerID).Scan(&position)
	return position, err
}
