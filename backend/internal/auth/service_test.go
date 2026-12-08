package auth

import (
	"context"
	"errors"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/farin-works/luminants/backend/internal/sessions"
	"github.com/redis/go-redis/v9"
)

// A small atomic Redis substitute exercises the actual single-use semantics
// without requiring a database or a shared Redis service for unit tests.
type challengeStore struct {
	redis.UniversalClient
	mu       sync.Mutex
	username string
	consumed bool
}

func (s *challengeStore) GetDel(ctx context.Context, _ string) *redis.StringCmd {
	cmd := redis.NewStringCmd(ctx)
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.consumed {
		cmd.SetErr(redis.Nil)
	} else {
		s.consumed = true
		cmd.SetVal(s.username)
	}
	return cmd
}

func TestVerifyRejectsConcurrentChallengeReplay(t *testing.T) {
	var upstream atomic.Int32
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		upstream.Add(1)
		w.WriteHeader(http.StatusNoContent)
	}))
	t.Cleanup(server.Close)
	store := &challengeStore{username: "Steve"}
	svc := NewService(store, nil, nil, NewElyClient(server.URL, server.Client()), time.Minute)
	id := strings.Repeat("a", 40)
	const total = 16
	results := make(chan error, total)
	for range total {
		go func() {
			_, err := svc.Verify(t.Context(), id)
			results <- err
		}()
	}
	rejected, replayed := 0, 0
	for range total {
		switch err := <-results; {
		case errors.Is(err, ErrProofRejected):
			rejected++
		case errors.Is(err, ErrInvalidChallenge):
			replayed++
		default:
			t.Fatalf("unexpected verification outcome: %v", err)
		}
	}
	if rejected != 1 || replayed != total-1 || upstream.Load() != 1 {
		t.Fatalf("challenge replayed: proof calls=%d, rejected=%d, replayed=%d", upstream.Load(), rejected, replayed)
	}
}

func TestVerifyProviderRespectsCallerDeadlineWithCustomHTTPClient(t *testing.T) {
	server := httptest.NewServer(http.HandlerFunc(func(_ http.ResponseWriter, r *http.Request) {
		<-r.Context().Done()
	}))
	t.Cleanup(server.Close)
	svc := NewService(&challengeStore{username: "Steve"}, nil, nil, NewElyClient(server.URL, server.Client()), time.Minute)
	ctx, cancel := context.WithTimeout(t.Context(), 50*time.Millisecond)
	defer cancel()
	_, err := svc.Verify(ctx, strings.Repeat("b", 40))
	if !errors.Is(err, context.DeadlineExceeded) {
		t.Fatalf("unbounded provider call: %v", err)
	}
}

func TestVerifyAndReproofRejectsInvalidSessionBeforeConsumingChallenge(t *testing.T) {
	store := &challengeStore{username: "Steve"}
	svc := NewService(store, nil, sessions.NewService(nil, time.Hour, time.Hour), nil, time.Minute)
	_, err := svc.VerifyAndReproof(t.Context(), strings.Repeat("c", 40), "invalid-session")
	if !errors.Is(err, sessions.ErrUnauthorized) || store.consumed {
		t.Fatalf("invalid session consumed proof: err=%v consumed=%t", err, store.consumed)
	}
}
