package auth

import (
	"context"
	"crypto/rand"
	"encoding/hex"
	"errors"
	"regexp"
	"strings"
	"time"

	"github.com/farin-works/luminants/backend/internal/players"
	"github.com/farin-works/luminants/backend/internal/sessions"
	"github.com/google/uuid"
	"github.com/redis/go-redis/v9"
)

var ErrInvalidChallenge = errors.New("invalid or expired challenge")
var ErrRateLimited = errors.New("too many Ely.by challenges")
var ErrInvalidUsername = errors.New("invalid Minecraft username")
var usernamePattern = regexp.MustCompile("^[A-Za-z0-9_]{1,16}$")
var challengePattern = regexp.MustCompile("^[0-9a-f]{40}$")

type Challenge struct {
	ID        string `json:"challenge_id"`
	ServerID  string `json:"server_id"`
	ExpiresIn int64  `json:"expires_in"`
}
type Result struct {
	Player  players.Player   `json:"player"`
	Session sessions.Session `json:"session"`
	ElyUUID uuid.UUID        `json:"ely_uuid"`
}
type Service struct {
	redis    redis.UniversalClient
	players  *players.Service
	sessions *sessions.Service
	ely      *ElyClient
	ttl      time.Duration
}

func NewService(r redis.UniversalClient, p *players.Service, s *sessions.Service, e *ElyClient, ttl time.Duration) *Service {
	return &Service{r, p, s, e, ttl}
}
func (s *Service) Challenge(ctx context.Context, username string) (Challenge, error) {
	if !usernamePattern.MatchString(username) {
		return Challenge{}, ErrInvalidUsername
	}
	if s.ttl <= 0 {
		return Challenge{}, errors.New("invalid challenge TTL")
	}
	// Limit challenge creation across WebSocket connections. Redis makes this
	// work with several backend instances and fail closed on Redis outages.
	const limiter = `local count=redis.call('INCR',KEYS[1]); if count==1 then redis.call('PEXPIRE',KEYS[1],60000) end; return count`
	attempts, err := s.redis.Eval(ctx, limiter, []string{"auth:challenge:limit:" + strings.ToLower(username)}).Int64()
	if err != nil {
		return Challenge{}, err
	}
	if attempts > 5 {
		return Challenge{}, ErrRateLimited
	}
	for range 3 {
		var b [20]byte
		if _, err := rand.Read(b[:]); err != nil {
			return Challenge{}, err
		}
		b[0] &= 0x7f
		if b[0] < 16 {
			b[0] |= 16
		}
		id := hex.EncodeToString(b[:])
		ok, err := s.redis.SetNX(ctx, "auth:challenge:"+id, username, s.ttl).Result()
		if err != nil {
			return Challenge{}, err
		}
		if ok {
			return Challenge{ID: id, ServerID: id, ExpiresIn: int64(s.ttl / time.Second)}, nil
		}
	}
	return Challenge{}, errors.New("challenge collision")
}
func (s *Service) Verify(ctx context.Context, id string) (Result, error) {
	if !challengePattern.MatchString(id) {
		return Result{}, ErrInvalidChallenge
	}
	username, err := s.redis.GetDel(ctx, "auth:challenge:"+id).Result()
	if errors.Is(err, redis.Nil) {
		return Result{}, ErrInvalidChallenge
	}
	if err != nil {
		return Result{}, err
	}
	profile, err := s.ely.HasJoined(ctx, username, id)
	if err != nil {
		return Result{}, err
	}
	p, err := s.players.ResolveElyIdentity(ctx, profile.ID, profile.Name)
	if err != nil {
		return Result{}, err
	}
	token, err := s.sessions.Issue(ctx, p.ID)
	if err != nil {
		return Result{}, err
	}
	return Result{Player: p, Session: token, ElyUUID: profile.ID}, nil
}
