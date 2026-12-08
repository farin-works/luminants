package connectpermits

import (
	"context"
	"crypto/rand"
	"crypto/sha256"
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
	db           *pgxpool.Pool
	redis        redis.UniversalClient
	ttl          time.Duration
	heartbeatTTL time.Duration
}

type Permit struct {
	MatchID   uuid.UUID `json:"matchId"`
	ServerID  uuid.UUID `json:"serverId"`
	ArenaID   uuid.UUID `json:"arenaId"`
	Address   string    `json:"serverAddress"`
	Token     string    `json:"token"`
	ExpiresIn int64     `json:"expiresInSeconds"`
}

func New(db *pgxpool.Pool, r redis.UniversalClient, ttl time.Duration, heartbeat ...time.Duration) *Service {
	if ttl <= 0 || ttl > 30*time.Second {
		ttl = 30 * time.Second
	}
	heartbeatTTL := 30 * time.Second
	if len(heartbeat) > 0 && heartbeat[0] > 0 {
		heartbeatTTL = heartbeat[0]
	}
	return &Service{db: db, redis: r, ttl: ttl, heartbeatTTL: heartbeatTTL}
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
		JOIN game_servers g ON g.id=m.game_server_id AND g.revoked_at IS NULL AND g.status='ONLINE' AND g.last_heartbeat>clock_timestamp()-$3*interval '1 microsecond'
		JOIN arena_reservations r ON r.match_id=m.id AND r.released_at IS NULL AND r.expires_at>clock_timestamp()
		JOIN arenas ar ON ar.id=r.arena_id
		JOIN players p ON p.id=mp.player_id AND p.account_status='ACTIVE'
 WHERE m.id=$1 AND m.status='WAITING_FOR_PLAYERS' AND NOT EXISTS(SELECT 1 FROM player_sanctions s WHERE s.player_id=p.id AND s.revoked_at IS NULL AND s.start_at<=clock_timestamp() AND (s.end_at IS NULL OR s.end_at>clock_timestamp()))`, matchID, playerID, s.heartbeatTTL.Microseconds()).Scan(&p.ServerID, &p.ArenaID, &p.Address)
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
	if len(token) != 43 {
		return uuid.Nil, ErrDenied
	}
	bytes, err := base64.RawURLEncoding.Strict().DecodeString(token)
	if err != nil || len(bytes) != 32 {
		return uuid.Nil, ErrDenied
	}
	// Keep the match state stable through the bounded atomic Redis consume.
	ctx, cancel := context.WithTimeout(ctx, 5*time.Second)
	defer cancel()
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return uuid.Nil, err
	}
	defer func() {
		cleanup, stop := context.WithTimeout(context.WithoutCancel(ctx), 2*time.Second)
		defer stop()
		_ = tx.Rollback(cleanup)
	}()
	// Lock the player before checking sanctions in a fresh statement snapshot.
	var locked uuid.UUID
	if err := tx.QueryRow(ctx, `SELECT id FROM players WHERE id=$1 FOR SHARE`, playerID).Scan(&locked); err != nil {
		if errors.Is(err, pgx.ErrNoRows) {
			return uuid.Nil, ErrDenied
		}
		return uuid.Nil, err
	}
	var ely string
	err = tx.QueryRow(ctx, `SELECT ai.provider_user_id FROM matches m
		JOIN match_participants p ON p.match_id=m.id AND p.player_id=$3 AND p.accepted_at IS NOT NULL
		JOIN auth_identities ai ON ai.player_id=p.player_id AND ai.provider='ely.by'
		JOIN players pl ON pl.id=p.player_id AND pl.account_status='ACTIVE'
 JOIN game_servers g ON g.id=m.game_server_id AND g.revoked_at IS NULL AND g.status='ONLINE' AND g.last_heartbeat>clock_timestamp()-$4*interval '1 microsecond'
 JOIN arena_reservations ar ON ar.match_id=m.id AND ar.released_at IS NULL AND ar.expires_at>clock_timestamp()
 WHERE m.id=$1 AND m.game_server_id=$2 AND m.status='WAITING_FOR_PLAYERS'
 AND NOT EXISTS(SELECT 1 FROM player_sanctions s WHERE s.player_id=pl.id AND s.revoked_at IS NULL AND s.start_at<=clock_timestamp() AND (s.end_at IS NULL OR s.end_at>clock_timestamp())) FOR SHARE OF m,g`, matchID, serverID, playerID, s.heartbeatTTL.Microseconds()).Scan(&ely)
	if errors.Is(err, pgx.ErrNoRows) {
		return uuid.Nil, ErrDenied
	}
	if err != nil {
		return uuid.Nil, err
	}
	id, err := uuid.Parse(ely)
	if err != nil || id == uuid.Nil {
		return uuid.Nil, ErrDenied
	}
	// A wrong token must not destroy the legitimate participant's permit.
	// Compare and delete the stored digest in one Redis operation.
	const consume = `if redis.call('GET',KEYS[1]) == ARGV[1] then return redis.call('DEL',KEYS[1]) else return 0 end`
	consumed, err := s.redis.Eval(ctx, consume, []string{key(matchID, playerID)}, hash(token)).Int()
	if err != nil {
		return uuid.Nil, err
	}
	if consumed != 1 {
		return uuid.Nil, ErrDenied
	}
	// Atomic with the match/identity recheck. The event callback requires
	// this receipt, not merely the possession of a trusted server credential.
	if _, err = tx.Exec(ctx, `INSERT INTO match_admissions(match_id,player_id,server_id,ely_uuid)
	VALUES($1,$2,$3,$4)
	ON CONFLICT(match_id,player_id) DO UPDATE
	SET server_id=EXCLUDED.server_id,ely_uuid=EXCLUDED.ely_uuid,verified_at=clock_timestamp()`,
		matchID, playerID, serverID, id); err != nil {
		return uuid.Nil, err
	}
	if err = tx.Commit(ctx); err != nil {
		return uuid.Nil, err
	}
	return id, nil
}
