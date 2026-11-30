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
	Token     string    `json:"token"`
	PlayerID  uuid.UUID `json:"player_id"`
	ExpiresAt time.Time `json:"expires_at"`
}
type Service struct {
	db  *pgxpool.Pool
	ttl time.Duration
}

func NewService(db *pgxpool.Pool, ttl time.Duration) *Service { return &Service{db, ttl} }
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
	b, e := base64.RawURLEncoding.Strict().DecodeString(token)
	return e == nil && len(b) == 32
}
func (s *Service) Issue(ctx context.Context, id uuid.UUID) (Session, error) {
	token, h, err := generate()
	if err != nil {
		return Session{}, err
	}
	v := Session{Token: token, PlayerID: id}
	err = s.db.QueryRow(ctx, "INSERT INTO auth_sessions(player_id,token_hash,expires_at) SELECT id,$2,now()+$3*interval '1 microsecond' FROM players WHERE id=$1 AND account_status='ACTIVE' RETURNING expires_at", id, h, s.ttl.Microseconds()).Scan(&v.ExpiresAt)
	if errors.Is(err, pgx.ErrNoRows) {
		return Session{}, ErrUnauthorized
	}
	if err != nil {
		return Session{}, err
	}
	return v, nil
}
func (s *Service) Authenticate(ctx context.Context, token string) (uuid.UUID, error) {
	if !valid(token) {
		return uuid.Nil, ErrUnauthorized
	}
	var id uuid.UUID
	err := s.db.QueryRow(ctx, "UPDATE auth_sessions AS a SET last_seen_at=now() FROM players p WHERE a.player_id=p.id AND p.account_status='ACTIVE' AND a.token_hash=$1 AND a.revoked_at IS NULL AND a.expires_at>now() AND NOT EXISTS(SELECT 1 FROM player_sanctions s WHERE s.player_id=p.id AND s.revoked_at IS NULL AND s.start_at<=now() AND (s.end_at IS NULL OR s.end_at>now())) RETURNING a.player_id", digest(token)).Scan(&id)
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
	err = s.db.QueryRow(ctx, "WITH revoked AS (UPDATE auth_sessions AS a SET revoked_at=now() FROM players p WHERE a.player_id=p.id AND p.account_status='ACTIVE' AND a.token_hash=$1 AND a.revoked_at IS NULL AND a.expires_at>now() AND NOT EXISTS(SELECT 1 FROM player_sanctions s WHERE s.player_id=p.id AND s.revoked_at IS NULL AND s.start_at<=now() AND (s.end_at IS NULL OR s.end_at>now())) RETURNING a.player_id) INSERT INTO auth_sessions(player_id,token_hash,expires_at) SELECT player_id,$2,now()+$3*interval '1 microsecond' FROM revoked RETURNING player_id,expires_at", digest(token), h, s.ttl.Microseconds()).Scan(&v.PlayerID, &v.ExpiresAt)
	if errors.Is(err, pgx.ErrNoRows) {
		return Session{}, ErrUnauthorized
	}
	if err != nil {
		return Session{}, err
	}
	return v, nil
}
func (s *Service) Logout(ctx context.Context, token string) error {
	if !valid(token) {
		return ErrUnauthorized
	}
	_, err := s.db.Exec(ctx, "UPDATE auth_sessions SET revoked_at=now() WHERE token_hash=$1 AND revoked_at IS NULL", digest(token))
	return err
}
