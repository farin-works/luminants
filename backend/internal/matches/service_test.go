package matches

import (
	"errors"
	"github.com/google/uuid"
	"testing"
)

func TestSelfMatchRejectedWithoutDatabase(t *testing.T) {
	s := New(nil)
	p := uuid.New()
	for _, pair := range [][2]uuid.UUID{{p, p}, {uuid.Nil, p}, {p, uuid.Nil}} {
		if _, e := s.Create(t.Context(), "sumo", uuid.New(), pair[0], pair[1], "eu"); !errors.Is(e, ErrConflict) {
			t.Fatalf("unexpected error %v", e)
		}
	}
}
func TestFinishReasons(t *testing.T) {
	for _, reason := range []string{"NORMAL", "PLAYER_DISCONNECTED", "PLAYER_KICKED", "PLAYER_FORFEITED"} {
		if !validReason(reason) {
			t.Errorf("rejected %s", reason)
		}
	}
	for _, reason := range []string{"", "SERVER_FAILURE", "MATCH_CANCELLED", "OTHER"} {
		if validReason(reason) {
			t.Errorf("accepted %s", reason)
		}
	}
}
