package auth

import (
	"context"
	"crypto/rand"
	"encoding/hex"
	"errors"
	"regexp"
	"time"

	"github.com/farin-works/luminants/backend/internal/players"
	"github.com/farin-works/luminants/backend/internal/sessions"
	"github.com/redis/go-redis/v9"
)

var ErrInvalidChallenge = errors.New("invalid or expired challenge")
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
	return Result{Player: p, Session: token}, nil
}
