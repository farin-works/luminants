// Package devbots provisions synthetic test participants exclusively for
// explicitly enabled, loopback-only integration environments.
package devbots

import (
	"context"
	"crypto/sha256"
	"encoding/json"
	"errors"
	"fmt"
	"regexp"
	"sync"
	"time"

	"github.com/farin-works/luminants/backend/internal/matches"
	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
)

var ErrInvalid = errors.New("invalid development bot request")
var ErrLimit = errors.New("development bot capacity exhausted")
var ErrConflict = errors.New("development bot idempotency conflict")

const maxActiveBots = 16

var slug = regexp.MustCompile(`^[a-z0-9][a-z0-9_-]{0,31}$`)

type Request struct {
	RequestID      uuid.UUID `json:"requestId"`
	ModeID         string    `json:"modeId"`
	Region         string    `json:"region"`
	Behavior       string    `json:"behavior"`
	Action         string    `json:"action"`
	TargetPlayerID uuid.UUID `json:"targetPlayerId,omitempty"`
}

type Result struct {
	BotID     uuid.UUID  `json:"botId"`
	MatchID   *uuid.UUID `json:"matchId,omitempty"`
	ModeID    string     `json:"modeId"`
	Region    string     `json:"region"`
	Behavior  string     `json:"behavior"`
	Action    string     `json:"action"`
	Status    string     `json:"status"`
	ExpiresAt time.Time  `json:"expiresAt"`
	TestMatch bool       `json:"testMatch"`
}

type Service struct {
	db      *pgxpool.Pool
	matches *matches.Service
	pairMu  sync.Mutex
}

func New(db *pgxpool.Pool, m *matches.Service) *Service {
	return &Service{db: db, matches: m}
}

func (r Request) valid() bool {
	if r.RequestID == uuid.Nil || !slug.MatchString(r.ModeID) || !slug.MatchString(r.Region) {
		return false
	}
	switch r.Behavior {
	case "passive", "basic", "forfeit", "disconnect":
	default:
		return false
	}
	if r.Action == "targeted" {
		return r.TargetPlayerID != uuid.Nil
	}
	return r.Action == "enqueue" && r.TargetPlayerID == uuid.Nil
}

// Create holds a small global advisory lock while claiming a bot slot and
// request ID. Replays return the original identity, never a second bot.
func (s *Service) Create(ctx context.Context, request Request) (Result, error) {
	if !request.valid() {
		return Result{}, ErrInvalid
	}
	fingerprint, err := json.Marshal(request)
	if err != nil {
		return Result{}, err
	}
	digest := sha256.Sum256(fingerprint)
	ctx, cancel := context.WithTimeout(ctx, 10*time.Second)
	defer cancel()
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return Result{}, err
	}
	defer func() {
		cleanup, stop := context.WithTimeout(context.WithoutCancel(ctx), 3*time.Second)
		defer stop()
		_ = tx.Rollback(cleanup)
	}()

	if _, err = tx.Exec(ctx, "SELECT pg_advisory_xact_lock(66440522)"); err != nil {
		return Result{}, err
	}
	var bot uuid.UUID
	var existingDigest []byte
	var match *uuid.UUID
	var expires time.Time
	err = tx.QueryRow(ctx, `SELECT r.bot_id,r.fingerprint,r.match_id,b.expires_at
	FROM dev_test_requests r JOIN dev_test_bots b ON b.player_id=r.bot_id
	WHERE r.request_id=$1`, request.RequestID).Scan(&bot, &existingDigest, &match, &expires)
	if err == nil {
		if string(existingDigest) != string(digest[:]) {
			return Result{}, ErrConflict
		}
	} else if errors.Is(err, pgx.ErrNoRows) {
		var active int
		if err = tx.QueryRow(ctx, `SELECT count(*) FROM dev_test_bots WHERE expires_at>clock_timestamp()`).Scan(&active); err != nil {
			return Result{}, err
		}
		if active >= maxActiveBots {
			return Result{}, ErrLimit
		}
		var enabled bool
		if err = tx.QueryRow(ctx, `SELECT enabled FROM game_modes WHERE id=$1`, request.ModeID).Scan(&enabled); err != nil {
			return Result{}, ErrInvalid
		}
		if !enabled {
			return Result{}, ErrInvalid
		}
		bot = uuid.New()
		expires = time.Now().UTC().Add(5 * time.Minute)
		if _, err = tx.Exec(ctx, `INSERT INTO players(id,nickname,is_synthetic) VALUES($1,$2,true)`, bot, "TEST-BOT-"+bot.String()[:8]); err != nil {
			return Result{}, err
		}
		if _, err = tx.Exec(ctx, `INSERT INTO dev_test_bots(player_id,mode_id,region,behavior,expires_at)
		VALUES($1,$2,$3,$4,$5)`, bot, request.ModeID, request.Region, request.Behavior, expires); err != nil {
			return Result{}, err
		}
		if _, err = tx.Exec(ctx, `INSERT INTO dev_test_requests(request_id,fingerprint,bot_id)
		VALUES($1,$2,$3)`, request.RequestID, digest[:], bot); err != nil {
			return Result{}, err
		}
		if request.Action == "enqueue" {
			if _, err = tx.Exec(ctx, `INSERT INTO dev_test_queue(player_id,mode_id,region,synthetic,expires_at)
			VALUES($1,$2,$3,true,$4)`, bot, request.ModeID, request.Region, expires); err != nil {
				return Result{}, err
			}
		}
	} else {
		return Result{}, err
	}
	if err = tx.Commit(ctx); err != nil {
		return Result{}, err
	}

	result := Result{BotID: bot, MatchID: match, ModeID: request.ModeID, Region: request.Region, Behavior: request.Behavior, Action: request.Action, Status: "QUEUED", ExpiresAt: expires, TestMatch: true}
	if request.Action != "targeted" {
		if result.MatchID == nil && time.Now().Before(expires) {
			if _, err = s.MatchOnce(ctx); err != nil {
				return Result{}, err
			}
			_ = s.db.QueryRow(ctx, "SELECT match_id FROM dev_test_requests WHERE request_id=$1", request.RequestID).Scan(&result.MatchID)
		}
		if result.MatchID != nil {
			result.Status = "ASSIGNED"
		}
		return result, nil
	}
	if match != nil {
		result.Status = "ASSIGNED"
		return result, nil
	}
	if !time.Now().Before(expires) {
		return Result{}, ErrConflict
	}
	// The operator's target must be a real Ely.by-backed platform profile.
	var season uuid.UUID
	err = s.db.QueryRow(ctx, `SELECT s.id FROM seasons s
	WHERE s.status='ACTIVE' AND s.starts_at<=now() AND (s.ends_at IS NULL OR s.ends_at>now())
	AND EXISTS(SELECT 1 FROM players p JOIN auth_identities a ON a.player_id=p.id
	  WHERE p.id=$1 AND NOT p.is_synthetic AND p.account_status='ACTIVE' AND a.provider='ely.by')`, request.TargetPlayerID).Scan(&season)
	if errors.Is(err, pgx.ErrNoRows) {
		return Result{}, ErrInvalid
	}
	if err != nil {
		return Result{}, err
	}
	created, err := s.matches.CreateTest(ctx, request.ModeID, season, request.TargetPlayerID, bot, request.Region)
	if errors.Is(err, matches.ErrConflict) {
		// A concurrent retry may have already created the assignment.
		err = s.db.QueryRow(ctx, `SELECT m.id FROM matches m
		JOIN match_participants p ON p.match_id=m.id
		WHERE p.player_id=$1 AND m.scope='TEST'
		ORDER BY m.created_at DESC LIMIT 1`, bot).Scan(&created.ID)
	}
	if err != nil {
		return Result{}, fmt.Errorf("create test match: %w", err)
	}
	if _, err = s.db.Exec(ctx, `UPDATE dev_test_requests SET match_id=$2 WHERE request_id=$1 AND (match_id IS NULL OR match_id=$2)`, request.RequestID, created.ID); err != nil {
		return Result{}, err
	}
	if err = s.matches.Accept(ctx, created.ID, bot); err != nil {
		return Result{}, err
	}
	result.MatchID = &created.ID
	result.Status = "ASSIGNED"
	return result, nil
}

// Cleanup expires an active synthetic identity; existing matches remain
// durable and are handled by the normal timeout/failure reconciliation path.
func (s *Service) Cleanup(ctx context.Context, bot uuid.UUID) error {
	tag, err := s.db.Exec(ctx, `UPDATE dev_test_bots SET expires_at=clock_timestamp()
		WHERE player_id=$1 AND expires_at>clock_timestamp()`, bot)
	if err != nil {
		return err
	}
	if tag.RowsAffected() != 1 {
		return ErrInvalid
	}
	_, err = s.db.Exec(ctx, "DELETE FROM dev_test_queue WHERE player_id=$1", bot)
	return err
}

type TestPlayerRequest struct {
	PlayerID uuid.UUID `json:"playerId"`
	ModeID   string    `json:"modeId"`
	Region   string    `json:"region"`
}

type TestQueueStatus struct {
	PlayerID uuid.UUID  `json:"playerId"`
	ModeID   string     `json:"modeId"`
	Region   string     `json:"region"`
	MatchID  *uuid.UUID `json:"matchId,omitempty"`
	Status   string     `json:"status"`
}

// EnqueueReal is an operator-only opt-in. This table is independent of the
// public ranked Redis queue; regular player traffic cannot enqueue test bots.
func (s *Service) EnqueueReal(ctx context.Context, req TestPlayerRequest) (TestQueueStatus, error) {
	if req.PlayerID == uuid.Nil || !slug.MatchString(req.ModeID) || !slug.MatchString(req.Region) {
		return TestQueueStatus{}, ErrInvalid
	}
	var eligible bool
	err := s.db.QueryRow(ctx, `SELECT EXISTS(SELECT 1 FROM players p
		JOIN auth_identities a ON a.player_id=p.id AND a.provider='ely.by'
		JOIN game_modes g ON g.id=$2 AND g.enabled
		WHERE p.id=$1 AND NOT p.is_synthetic AND p.account_status='ACTIVE')`, req.PlayerID, req.ModeID).Scan(&eligible)
	if err != nil {
		return TestQueueStatus{}, err
	}
	if !eligible {
		return TestQueueStatus{}, ErrInvalid
	}
	_, err = s.db.Exec(ctx, `INSERT INTO dev_test_queue(player_id,mode_id,region,synthetic,expires_at)
	VALUES($1,$2,$3,false,clock_timestamp()+interval '5 minutes')
	ON CONFLICT(player_id) DO UPDATE SET
	mode_id=EXCLUDED.mode_id,region=EXCLUDED.region,expires_at=EXCLUDED.expires_at
	WHERE NOT dev_test_queue.synthetic`, req.PlayerID, req.ModeID, req.Region)
	if err != nil {
		return TestQueueStatus{}, err
	}
	result := TestQueueStatus{PlayerID: req.PlayerID, ModeID: req.ModeID, Region: req.Region, Status: "QUEUED"}
	if _, err = s.MatchOnce(ctx); err != nil {
		return TestQueueStatus{}, err
	}
	err = s.db.QueryRow(ctx, `SELECT m.id FROM matches m
		JOIN match_participants p ON p.match_id=m.id WHERE p.player_id=$1 AND m.scope='TEST'
	AND m.status IN ('AWAITING_ACCEPTANCE','WAITING_FOR_PLAYERS','PLAYING')
	ORDER BY m.created_at DESC LIMIT 1`, req.PlayerID).Scan(&result.MatchID)
	if err != nil && !errors.Is(err, pgx.ErrNoRows) {
		return TestQueueStatus{}, err
	}
	if result.MatchID != nil {
		result.Status = "ASSIGNED"
	}
	return result, nil
}

// MatchOnce connects one real test participant with one queued synthetic bot,
// through the standard match lifecycle and dedicated TEST arena allocation.
// In a shared deployment, the match service's player row locks arbitrate
// concurrent workers; each successful pairing removes its queue entries.
func (s *Service) MatchOnce(ctx context.Context) (*uuid.UUID, error) {
	s.pairMu.Lock()
	defer s.pairMu.Unlock()
	ctx, cancel := context.WithTimeout(ctx, 10*time.Second)
	defer cancel()
	_, _ = s.db.Exec(ctx, `DELETE FROM dev_test_queue WHERE expires_at<=clock_timestamp()`)
	var season, real, bot uuid.UUID
	var mode, region string
	err := s.db.QueryRow(ctx, `SELECT s.id,r.player_id,b.player_id,r.mode_id,r.region
	FROM dev_test_queue r JOIN dev_test_queue b
	  ON b.mode_id=r.mode_id AND b.region=r.region AND b.synthetic
	JOIN dev_test_bots bt ON bt.player_id=b.player_id AND bt.expires_at>clock_timestamp()
	JOIN players p ON p.id=r.player_id AND NOT p.is_synthetic AND p.account_status='ACTIVE'
	JOIN seasons s ON s.status='ACTIVE' AND s.starts_at<=clock_timestamp()
	  AND (s.ends_at IS NULL OR s.ends_at>clock_timestamp())
	WHERE NOT r.synthetic AND r.expires_at>clock_timestamp() AND b.expires_at>clock_timestamp()
	  AND EXISTS(SELECT 1 FROM auth_identities a WHERE a.player_id=r.player_id AND a.provider='ely.by')
	ORDER BY r.joined_at,b.joined_at LIMIT 1`).Scan(&season, &real, &bot, &mode, &region)
	if errors.Is(err, pgx.ErrNoRows) {
		return nil, nil
	}
	if err != nil {
		return nil, err
	}
	m, err := s.matches.CreateTest(ctx, mode, season, real, bot, region)
	if errors.Is(err, matches.ErrNoArena) {
		return nil, nil
	}
	if errors.Is(err, matches.ErrConflict) || errors.Is(err, matches.ErrForbidden) {
		// An already paired or no-longer-eligible participant leaves the
		// test queue on the next cleanup; never fabricate a second match.
		return nil, nil
	}
	if err != nil {
		return nil, err
	}
	if err = s.matches.Accept(ctx, m.ID, bot); err != nil {
		return nil, err
	}
	_, err = s.db.Exec(ctx, `DELETE FROM dev_test_queue WHERE player_id IN ($1,$2)`, real, bot)
	if err != nil {
		return nil, err
	}
	_, err = s.db.Exec(ctx, `UPDATE dev_test_requests SET match_id=$2
	WHERE bot_id=$1 AND match_id IS NULL`, bot, m.ID)
	if err != nil {
		return nil, err
	}
	return &m.ID, nil
}
