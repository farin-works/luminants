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
	"github.com/google/uuid"
	"github.com/redis/go-redis/v9"
)

var ErrInvalidChallenge = errors.New("invalid or expired challenge")
var ErrRateLimited = errors.New("too many Ely.by challenges")
var ErrInvalidUsername = errors.New("invalid Minecraft username")

const verificationTimeout = 10 * time.Second
const providerTimeout = 5 * time.Second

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
	// Caller admission is rate-limited by source IP at the transport boundary.
	// A public username is not a suitable rate-limit key: unauthenticated
	// requests could otherwise lock a victim out for the entire window.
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
	ctx, cancel := context.WithTimeout(ctx, verificationTimeout)
	defer cancel()
	profile, err := s.verifyProfile(ctx, id)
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

// VerifyAndReproof consumes a fresh, single-use Ely.by challenge and renews
// proof for the holder of an existing valid Luminants session. The verified
// provider identity must belong to the same player as the old session.
// Callers must not accept a client-provided Ely.by UUID as proof.
func (s *Service) VerifyAndReproof(ctx context.Context, id, token string) (Result, error) {
	ctx, cancel := context.WithTimeout(ctx, verificationTimeout)
	defer cancel()
	playerID, err := s.sessions.Authenticate(ctx, token)
	if err != nil {
		return Result{}, err
	}
	p, err := s.players.Get(ctx, playerID)
	if err != nil {
		return Result{}, err
	}
	profile, err := s.verifyProfile(ctx, id)
	if err != nil {
		return Result{}, err
	}
	rotated, err := s.sessions.Reproof(ctx, token, profile.ID)
	if err != nil {
		return Result{}, err
	}
	return Result{Player: p, Session: rotated, ElyUUID: profile.ID}, nil
}

// verifyProfile consumes a challenge before contacting Ely.by. Failed proofs
// cannot be retried with the same challenge, even across concurrent requests.
func (s *Service) verifyProfile(ctx context.Context, id string) (Profile, error) {
	if !challengePattern.MatchString(id) {
		return Profile{}, ErrInvalidChallenge
	}
	username, err := s.redis.GetDel(ctx, "auth:challenge:"+id).Result()
	if errors.Is(err, redis.Nil) {
		return Profile{}, ErrInvalidChallenge
	}
	if err != nil {
		return Profile{}, err
	}
	providerCtx, cancel := context.WithTimeout(ctx, providerTimeout)
	defer cancel()
	return s.ely.HasJoined(providerCtx, username, id)
}
