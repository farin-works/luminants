package ratings

import (
	"context"
	"fmt"
	"math"

	"github.com/farin-works/luminants/backend/internal/config"
	"github.com/farin-works/luminants/backend/internal/persistence/db"
	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgtype"
	"github.com/jackc/pgx/v5/pgxpool"
)

const InitialElo = 1000
const CalibrationMatches = 10

type Tier struct {
	Name        string `json:"name"`
	Level       int    `json:"level"`
	Cadet       int    `json:"cadet,omitempty"`
	Calibrating bool   `json:"calibrating"`
	Luminant    bool   `json:"luminant"`
}

func Classify(elo, matches, rank, topLimit int) Tier {
	if matches < CalibrationMatches {
		return Tier{Name: "CALIBRATION", Level: -1, Calibrating: true}
	}
	switch {
	case elo >= 2000:
		if rank > 0 && rank <= topLimit {
			return Tier{Name: "LUMINANT", Level: 7, Luminant: true}
		}
		return Tier{Name: "RADIANT", Level: 7}
	case elo >= 1750:
		return Tier{Name: "RESONANT", Level: 6}
	case elo >= 1600:
		return Tier{Name: "COMBATANT", Level: 5}
	case elo >= 1450:
		return Tier{Name: "DUELIST", Level: 4}
	case elo >= 1300:
		return Tier{Name: "CONTENDER", Level: 3}
	case elo >= 1150:
		return Tier{Name: "ASPIRANT", Level: 2}
	case elo >= 1000:
		return Tier{Name: "DEBUTANT", Level: 1}
	case elo >= 950:
		return Tier{Name: "CADET", Cadet: 1}
	case elo >= 900:
		return Tier{Name: "CADET", Cadet: 2}
	case elo >= 850:
		return Tier{Name: "CADET", Cadet: 3}
	case elo >= 800:
		return Tier{Name: "CADET", Cadet: 4}
	default:
		return Tier{Name: "CADET", Cadet: 5}
	}
}

// Calculate returns the new ratings of winner and loser. One rounded delta is shared.
func Calculate(winner, loser int) (int, int) { return CalculateWithPolicy(winner, loser, 32, 24, 2000) }

// CalculateWithPolicy applies one symmetric rounded delta to both participants.
// Ratings are non-negative and the high-tier K applies to both players equally.
func CalculateWithPolicy(winner, loser, defaultK, highK, threshold int) (int, int) {
	k := float64(defaultK)
	if winner >= threshold || loser >= threshold {
		k = float64(highK)
	}
	expected := 1 / (1 + math.Pow(10, (float64(loser)-float64(winner))/400))
	delta := int(math.Round(k * (1 - expected)))
	if delta > loser {
		delta = loser
	}
	return winner + delta, loser - delta
}

type Policy struct {
	InitialElo, DefaultK, HighK, HighThreshold int
}

func PolicyFromConfig(c config.Config) Policy {
	p := Policy{c.DefaultElo, c.RatingDefaultK, c.RatingHighEloK, c.RatingHighThreshold}
	return normalizePolicy(p)
}

func normalizePolicy(p Policy) Policy {
	if p.InitialElo <= 0 {
		p.InitialElo = InitialElo
	}
	if p.DefaultK <= 0 {
		p.DefaultK = 32
	}
	if p.HighK <= 0 {
		p.HighK = 24
	}
	if p.HighThreshold <= 0 {
		p.HighThreshold = 2000
	}
	return p
}

type Service struct {
	queries *db.Queries
	policy  Policy
}

func New(pool *pgxpool.Pool, policies ...Policy) *Service {
	p := normalizePolicy(Policy{})
	if len(policies) > 0 {
		p = normalizePolicy(policies[0])
	}
	return &Service{queries: db.New(pool), policy: p}
}

type Rating struct {
	PlayerID      uuid.UUID `json:"playerId"`
	ModeID        string    `json:"modeId"`
	SeasonID      uuid.UUID `json:"seasonId"`
	Elo           int       `json:"elo"`
	MatchesPlayed int       `json:"matchesPlayed"`
	Wins          int       `json:"wins"`
	Losses        int       `json:"losses"`
	Tier          Tier      `json:"tier"`
}

func checkedInt32(value int) (int32, error) {
	if value < math.MinInt32 || value > math.MaxInt32 {
		return 0, fmt.Errorf("rating value out of range")
	}
	return int32(value), nil
}

func (s *Service) Get(ctx context.Context, playerID uuid.UUID, modeID string, seasonID uuid.UUID, topLimit int) (Rating, error) {
	initial, err := checkedInt32(s.policy.InitialElo)
	if err != nil {
		return Rating{}, err
	}
	row, err := s.queries.GetRatingView(ctx, db.GetRatingViewParams{PlayerID: playerID, ModeID: modeID, SeasonID: seasonID, InitialElo: initial})
	if err != nil {
		return Rating{}, err
	}
	return Rating{PlayerID: playerID, ModeID: modeID, SeasonID: seasonID, Elo: int(row.Elo), MatchesPlayed: int(row.MatchesPlayed), Wins: int(row.Wins), Losses: int(row.Losses), Tier: Classify(int(row.Elo), int(row.MatchesPlayed), int(row.Rank), topLimit)}, nil
}

// ApplyResult locks the match and both rating rows in stable order. The caller
// commits the final match state and result in the same transaction.
func ApplyResult(ctx context.Context, tx pgx.Tx, matchID, winnerID uuid.UUID, policies ...Policy) error {
	q := db.New(tx)
	match, err := q.LockMatchRatingContext(ctx, matchID)
	if err != nil {
		return err
	}
	policy := normalizePolicy(Policy{DefaultK: int(match.KFactor)})
	if len(policies) > 0 {
		policy = normalizePolicy(policies[0])
	}
	existing, err := q.CountRatingTransactions(ctx, matchID)
	if err != nil {
		return err
	}
	if existing != 0 {
		return fmt.Errorf("match already rated")
	}
	ids, err := q.ListMatchRatingParticipants(ctx, matchID)
	if err != nil {
		return err
	}
	if len(ids) != 2 || (winnerID != ids[0] && winnerID != ids[1]) {
		return fmt.Errorf("invalid duel result")
	}
	initial, err := checkedInt32(policy.InitialElo)
	if err != nil {
		return err
	}
	var before [2]int
	for i, id := range ids {
		if err := q.EnsurePlayerRating(ctx, db.EnsurePlayerRatingParams{PlayerID: id, ModeID: match.ModeID, SeasonID: match.SeasonID, Elo: initial}); err != nil {
			return err
		}
		elo, err := q.LockPlayerRating(ctx, db.LockPlayerRatingParams{PlayerID: id, ModeID: match.ModeID, SeasonID: match.SeasonID})
		if err != nil {
			return err
		}
		before[i] = int(elo)
	}
	w, l := 0, 1
	if ids[1] == winnerID {
		w, l = 1, 0
	}
	var after [2]int
	after[w], after[l] = CalculateWithPolicy(before[w], before[l], policy.DefaultK, policy.HighK, policy.HighThreshold)
	for i, id := range ids {
		if after[i] < 0 {
			return fmt.Errorf("negative rating")
		}
		after32, err := checkedInt32(after[i])
		if err != nil {
			return err
		}
		before32, err := checkedInt32(before[i])
		if err != nil {
			return err
		}
		delta32, err := checkedInt32(after[i] - before[i])
		if err != nil {
			return err
		}
		win, loss := int32(0), int32(1)
		result := "LOSS"
		if i == w {
			win, loss = 1, 0
			result = "WIN"
		}
		n, err := q.UpdatePlayerRating(ctx, db.UpdatePlayerRatingParams{Elo: after32, Win: win, Loss: loss, PlayerID: id, ModeID: match.ModeID, SeasonID: match.SeasonID})
		if err != nil {
			return err
		}
		if n != 1 {
			return fmt.Errorf("rating row missing")
		}
		n, err = q.UpdateParticipantRating(ctx, db.UpdateParticipantRatingParams{Result: pgtype.Text{String: result, Valid: true}, EloBefore: pgtype.Int4{Int32: before32, Valid: true}, EloAfter: pgtype.Int4{Int32: after32, Valid: true}, MatchID: matchID, PlayerID: id})
		if err != nil {
			return err
		}
		if n != 1 {
			return fmt.Errorf("participant row missing")
		}
		if err := q.InsertRatingTransaction(ctx, db.InsertRatingTransactionParams{MatchID: matchID, PlayerID: id, ModeID: match.ModeID, SeasonID: match.SeasonID, EloBefore: before32, EloAfter: after32, Delta: delta32}); err != nil {
			return err
		}
	}
	return nil
}
