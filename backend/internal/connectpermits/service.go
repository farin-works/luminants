package connectpermits

import (
	"context"
	"crypto/rand"
	"crypto/sha256"
	"crypto/subtle"
	"encoding/base64"
	"encoding/hex"
	"errors"
	"time"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/redis/go-redis/v9"
)

var ErrDenied = errors.New("connection permit denied")

type Service struct {
	db    *pgxpool.Pool
	redis redis.UniversalClient
	ttl   time.Duration
}

type Permit struct {
	MatchID   uuid.UUID `json:"matchId"`
	ServerID  uuid.UUID `json:"serverId"`
	ArenaID   uuid.UUID `json:"arenaId"`
	Address   string    `json:"serverAddress"`
	Token     string    `json:"token"`
	ExpiresIn int64     `json:"expiresInSeconds"`
}

func New(db *pgxpool.Pool, r redis.UniversalClient, ttl time.Duration) *Service {
	if ttl <= 0 || ttl > 30*time.Second {
		ttl = 30 * time.Second
	}
	return &Service{db: db, redis: r, ttl: ttl}
}

func key(matchID, playerID uuid.UUID) string {
	return "match:permit:" + matchID.String() + ":" + playerID.String()
}

func hash(token string) string {
	sum := sha256.Sum256([]byte(token))
	return hex.EncodeToString(sum[:])
}

// Issue is available only to an authenticated participant who accepted a ready
// match. Each new issuance invalidates any unconsumed earlier permit.
func (s *Service) Issue(ctx context.Context, matchID, playerID uuid.UUID) (Permit, error) {
	var p Permit
	err := s.db.QueryRow(ctx, `SELECT m.game_server_id,ar.id,g.address
		FROM matches m
		JOIN match_participants mp ON mp.match_id=m.id AND mp.player_id=$2 AND mp.accepted_at IS NOT NULL
		JOIN game_servers g ON g.id=m.game_server_id AND g.status='ONLINE' AND g.last_heartbeat>now()-interval '30 seconds'
		JOIN arena_reservations r ON r.match_id=m.id AND r.released_at IS NULL AND r.expires_at>now()
		JOIN arenas ar ON ar.id=r.arena_id
		WHERE m.id=$1 AND m.status='WAITING_FOR_PLAYERS'`, matchID, playerID).Scan(&p.ServerID, &p.ArenaID, &p.Address)
	if errors.Is(err, pgx.ErrNoRows) {
		return Permit{}, ErrDenied
	}
	if err != nil {
		return Permit{}, err
	}
	var secret [32]byte
	if _, err := rand.Read(secret[:]); err != nil {
		return Permit{}, err
	}
	p.Token = base64.RawURLEncoding.EncodeToString(secret[:])
	p.MatchID = matchID
	p.ExpiresIn = int64(s.ttl.Seconds())
	if err := s.redis.Set(ctx, key(matchID, playerID), hash(p.Token), s.ttl).Err(); err != nil {
		return Permit{}, err
	}
	return p, nil
}

// Consume verifies a one-time permit for the assigned game server. The server
// MUST compare the returned Ely.by UUID to the identity of its Minecraft peer.
func (s *Service) Consume(ctx context.Context, matchID, serverID, playerID uuid.UUID, token string) (uuid.UUID, error) {
	bytes, err := base64.RawURLEncoding.Strict().DecodeString(token)
	if err != nil || len(bytes) != 32 {
		return uuid.Nil, ErrDenied
	}
	var ely string
	err = s.db.QueryRow(ctx, `SELECT ai.provider_user_id FROM matches m
		JOIN match_participants p ON p.match_id=m.id AND p.player_id=$3 AND p.accepted_at IS NOT NULL
		JOIN auth_identities ai ON ai.player_id=p.player_id AND ai.provider='ely.by'
		WHERE m.id=$1 AND m.game_server_id=$2 AND m.status='WAITING_FOR_PLAYERS'`, matchID, serverID, playerID).Scan(&ely)
	if errors.Is(err, pgx.ErrNoRows) {
		return uuid.Nil, ErrDenied
	}
	if err != nil {
		return uuid.Nil, err
	}
	value, err := s.redis.GetDel(ctx, key(matchID, playerID)).Result()
	if errors.Is(err, redis.Nil) {
		return uuid.Nil, ErrDenied
	}
	if err != nil {
		return uuid.Nil, err
	}
	if subtle.ConstantTimeCompare([]byte(value), []byte(hash(token))) != 1 {
		return uuid.Nil, ErrDenied
	}
	id, err := uuid.Parse(ely)
	if err != nil {
		return uuid.Nil, ErrDenied
	}
	return id, nil
}
