package sessions

import (
	"context"
	"crypto/rand"
	"crypto/sha256"
	"encoding/base64"
	"errors"
	"time"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
)

var ErrUnauthorized = errors.New("invalid or expired session")

type Session struct {
	Token          string    `json:"token"`
	PlayerID       uuid.UUID `json:"player_id"`
	ExpiresAt      time.Time `json:"expires_at"`
	ProofExpiresAt time.Time `json:"proof_expires_at"`
}
type Service struct {
	db       *pgxpool.Pool
	ttl      time.Duration
	proofTTL time.Duration
}

func NewService(db *pgxpool.Pool, ttl, proofTTL time.Duration) *Service {
	return &Service{db: db, ttl: ttl, proofTTL: proofTTL}
}
func generate() (string, []byte, error) {
	b := make([]byte, 32)
	if _, err := rand.Read(b); err != nil {
		return "", nil, err
	}
	token := base64.RawURLEncoding.EncodeToString(b)
	return token, digest(token), nil
}
func digest(token string) []byte { h := sha256.Sum256([]byte(token)); return h[:] }
func valid(token string) bool {
	if len(token) != 43 {
		return false
	}
	b, e := base64.RawURLEncoding.Strict().DecodeString(token)
	return e == nil && len(b) == 32
}

func rollback(ctx context.Context, tx pgx.Tx) {
	cleanupCtx, cancel := context.WithTimeout(context.WithoutCancel(ctx), 3*time.Second)
	defer cancel()
	_ = tx.Rollback(cleanupCtx)
}

// Sanctions take the player FOR UPDATE before revoking sessions. Session
// creation and rotation must take its player lock first, then re-evaluate
// eligibility in a new READ COMMITTED statement. Reading authorization and
// taking the foreign-key lock in the same INSERT can use a stale snapshot.
func lockPlayer(ctx context.Context, tx pgx.Tx, player uuid.UUID) error {
	var locked uuid.UUID
	err := tx.QueryRow(ctx, "SELECT id FROM players WHERE id=$1 FOR SHARE", player).Scan(&locked)
	if errors.Is(err, pgx.ErrNoRows) {
		return ErrUnauthorized
	}
	return err
}

// Lock the player without first taking a session-row lock. That order also
// prevents a refresh/reproof deadlock against sanctions: player -> sessions.
func lockSessionPlayer(ctx context.Context, tx pgx.Tx, tokenHash []byte) error {
	var player uuid.UUID
	err := tx.QueryRow(ctx, `SELECT p.id FROM auth_sessions a
		JOIN players p ON p.id=a.player_id WHERE a.token_hash=$1 FOR SHARE OF p`, tokenHash).Scan(&player)
	if errors.Is(err, pgx.ErrNoRows) {
		return ErrUnauthorized
	}
	return err
}

func (s *Service) Issue(ctx context.Context, id uuid.UUID) (Session, error) {
	token, h, err := generate()
	if err != nil {
		return Session{}, err
	}
	v := Session{Token: token, PlayerID: id}
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return Session{}, err
	}
	defer rollback(ctx, tx)
	if err := lockPlayer(ctx, tx, id); err != nil {
		return Session{}, err
	}
	err = tx.QueryRow(ctx, `INSERT INTO auth_sessions(player_id,token_hash,expires_at,proof_expires_at)
SELECT p.id,$2,least(now()+$3*interval '1 microsecond',now()+$4*interval '1 microsecond'),now()+$4*interval '1 microsecond'
FROM players p WHERE p.id=$1 AND p.account_status='ACTIVE'
AND NOT EXISTS(SELECT 1 FROM player_sanctions s WHERE s.player_id=p.id AND s.revoked_at IS NULL AND s.start_at<=now() AND (s.end_at IS NULL OR s.end_at>now()))
RETURNING expires_at,proof_expires_at`, id, h, s.ttl.Microseconds(), s.proofTTL.Microseconds()).Scan(&v.ExpiresAt, &v.ProofExpiresAt)
	if errors.Is(err, pgx.ErrNoRows) {
		return Session{}, ErrUnauthorized
	}
	if err != nil {
		return Session{}, err
	}
	if err := tx.Commit(ctx); err != nil {
		return Session{}, err
	}
	return v, nil
}
func (s *Service) Authenticate(ctx context.Context, token string) (uuid.UUID, error) {
	if !valid(token) {
		return uuid.Nil, ErrUnauthorized
	}
	var id uuid.UUID
	err := s.db.QueryRow(ctx, "UPDATE auth_sessions AS a SET last_seen_at=now() FROM players p WHERE a.player_id=p.id AND p.account_status='ACTIVE' AND a.token_hash=$1 AND a.revoked_at IS NULL AND a.expires_at>now() AND a.proof_expires_at>now() AND NOT EXISTS(SELECT 1 FROM player_sanctions s WHERE s.player_id=p.id AND s.revoked_at IS NULL AND s.start_at<=now() AND (s.end_at IS NULL OR s.end_at>now())) RETURNING a.player_id", digest(token)).Scan(&id)
	if errors.Is(err, pgx.ErrNoRows) {
		return uuid.Nil, ErrUnauthorized
	}
	return id, err
}

// Validate checks authorization without generating a write on every event poll.
func (s *Service) Validate(ctx context.Context, token string) (uuid.UUID, error) {
	if !valid(token) {
		return uuid.Nil, ErrUnauthorized
	}
	var id uuid.UUID
	err := s.db.QueryRow(ctx, `SELECT a.player_id FROM auth_sessions a JOIN players p ON p.id=a.player_id WHERE a.token_hash=$1 AND p.account_status='ACTIVE' AND a.revoked_at IS NULL AND a.expires_at>now() AND a.proof_expires_at>now() AND NOT EXISTS(SELECT 1 FROM player_sanctions s WHERE s.player_id=p.id AND s.revoked_at IS NULL AND s.start_at<=now() AND (s.end_at IS NULL OR s.end_at>now()))`, digest(token)).Scan(&id)
	if errors.Is(err, pgx.ErrNoRows) {
		return uuid.Nil, ErrUnauthorized
	}
	return id, err
}
func (s *Service) Refresh(ctx context.Context, token string) (Session, error) {
	if !valid(token) {
		return Session{}, ErrUnauthorized
	}
	next, h, err := generate()
	if err != nil {
		return Session{}, err
	}
	v := Session{Token: next}
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return Session{}, err
	}
	defer rollback(ctx, tx)
	if err := lockSessionPlayer(ctx, tx, digest(token)); err != nil {
		return Session{}, err
	}
	err = tx.QueryRow(ctx, `WITH revoked AS (
UPDATE auth_sessions AS a SET revoked_at=now() FROM players p
WHERE a.player_id=p.id AND p.account_status='ACTIVE' AND a.token_hash=$1 AND a.revoked_at IS NULL
AND a.expires_at>now() AND a.proof_expires_at>now()
AND NOT EXISTS(SELECT 1 FROM player_sanctions s WHERE s.player_id=p.id AND s.revoked_at IS NULL AND s.start_at<=now() AND (s.end_at IS NULL OR s.end_at>now()))
RETURNING a.player_id,a.proof_expires_at)
INSERT INTO auth_sessions(player_id,token_hash,expires_at,proof_expires_at)
SELECT player_id,$2,least(now()+$3*interval '1 microsecond',proof_expires_at),proof_expires_at FROM revoked
RETURNING player_id,expires_at,proof_expires_at`, digest(token), h, s.ttl.Microseconds()).Scan(&v.PlayerID, &v.ExpiresAt, &v.ProofExpiresAt)
	if errors.Is(err, pgx.ErrNoRows) {
		return Session{}, ErrUnauthorized
	}
	if err != nil {
		return Session{}, err
	}
	if err := tx.Commit(ctx); err != nil {
		return Session{}, err
	}
	return v, nil
}

// Reproof only rotates a still-valid session if a fresh external proof matches
// the existing Ely.by identity. Unlike Refresh, it restarts the proof deadline.
func (s *Service) Reproof(ctx context.Context, token string, elyUUID uuid.UUID) (Session, error) {
	if !valid(token) || elyUUID == uuid.Nil {
		return Session{}, ErrUnauthorized
	}
	next, h, err := generate()
	if err != nil {
		return Session{}, err
	}
	v := Session{Token: next}
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return Session{}, err
	}
	defer rollback(ctx, tx)
	if err := lockSessionPlayer(ctx, tx, digest(token)); err != nil {
		return Session{}, err
	}
	err = tx.QueryRow(ctx, `WITH revoked AS (
UPDATE auth_sessions AS a SET revoked_at=now() FROM players p
WHERE a.player_id=p.id AND p.account_status='ACTIVE' AND a.token_hash=$1 AND a.revoked_at IS NULL
AND a.expires_at>now() AND a.proof_expires_at>now()
AND EXISTS(SELECT 1 FROM auth_identities i WHERE i.player_id=p.id AND i.provider='ely.by' AND i.provider_user_id=$2)
AND NOT EXISTS(SELECT 1 FROM player_sanctions s WHERE s.player_id=p.id AND s.revoked_at IS NULL AND s.start_at<=now() AND (s.end_at IS NULL OR s.end_at>now()))
RETURNING a.player_id)
INSERT INTO auth_sessions(player_id,token_hash,expires_at,proof_expires_at)
SELECT player_id,$3,least(now()+$4*interval '1 microsecond',now()+$5*interval '1 microsecond'),now()+$5*interval '1 microsecond' FROM revoked
RETURNING player_id,expires_at,proof_expires_at`, digest(token), elyUUID.String(), h, s.ttl.Microseconds(), s.proofTTL.Microseconds()).Scan(&v.PlayerID, &v.ExpiresAt, &v.ProofExpiresAt)
	if errors.Is(err, pgx.ErrNoRows) {
		return Session{}, ErrUnauthorized
	}
	if err != nil {
		return Session{}, err
	}
	if err := tx.Commit(ctx); err != nil {
		return Session{}, err
	}
	return v, nil
}

func (s *Service) Logout(ctx context.Context, token string) error {
	if !valid(token) {
		return ErrUnauthorized
	}
	command, err := s.db.Exec(ctx, "UPDATE auth_sessions SET revoked_at=now() WHERE token_hash=$1 AND revoked_at IS NULL AND expires_at>now() AND proof_expires_at>now()", digest(token))
	if err == nil && command.RowsAffected() != 1 {
		return ErrUnauthorized
	}
	return err
}
