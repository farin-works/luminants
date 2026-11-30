package integration_test

import (
	"net/http"
	"os"
	"testing"
	"time"

	"github.com/farin-works/luminants/backend/internal/auth"
	"github.com/google/uuid"
)

// TestLiveElyHasJoined is strictly opt-in: the tester must perform Ely.by
// session/join externally with a fresh, matching serverId immediately before
// running this test. Never transmit an Ely.by access token to this backend.
// This deliberately does not claim an arbitrary non-handshake join is valid;
// the real Fabric client must independently prove that assumption.
func TestLiveElyHasJoined(t *testing.T) {
	username := os.Getenv("ELYBY_LIVE_USERNAME")
	serverID := os.Getenv("ELYBY_LIVE_SERVER_ID")
	expected := os.Getenv("ELYBY_LIVE_EXPECTED_UUID")
	if username == "" || serverID == "" || expected == "" {
		t.Skip("ELYBY_LIVE_USERNAME, ELYBY_LIVE_SERVER_ID and ELYBY_LIVE_EXPECTED_UUID required")
	}
	identity, err := uuid.Parse(expected)
	if err != nil || identity == uuid.Nil {
		t.Fatal("invalid ELYBY_LIVE_EXPECTED_UUID")
	}
	endpoint := os.Getenv("ELYBY_LIVE_HASJOINED_URL")
	client := auth.NewElyClient(endpoint, &http.Client{Timeout: 8 * time.Second})
	profile, err := client.HasJoined(t.Context(), username, serverID)
	if err != nil {
		t.Fatalf("live Ely.by hasJoined rejected the external join: %v", err)
	}
	if profile.ID != identity {
		t.Fatalf("identity mismatch: expected %s, got %s", identity, profile.ID)
	}
}
