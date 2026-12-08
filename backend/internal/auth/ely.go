package auth

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"strings"
	"time"

	"github.com/google/uuid"
)

const DefaultHasJoinedURL = "https://authserver.ely.by/session/hasJoined"

var ErrProofRejected = errors.New("ely.by proof rejected")

type Profile struct {
	ID   uuid.UUID
	Name string
}
type ElyClient struct {
	endpoint string
	client   *http.Client
}

func NewElyClient(endpoint string, client *http.Client) *ElyClient {
	if endpoint == "" {
		endpoint = DefaultHasJoinedURL
	}
	if client == nil {
		client = &http.Client{Timeout: 5 * time.Second}
	}
	copyClient := *client
	copyClient.CheckRedirect = func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }
	return &ElyClient{endpoint, &copyClient}
}
func (e *ElyClient) HasJoined(ctx context.Context, username, serverID string) (Profile, error) {
	u, err := url.Parse(e.endpoint)
	if err != nil {
		return Profile{}, err
	}
	q := u.Query()
	q.Set("username", username)
	q.Set("serverId", serverID)
	u.RawQuery = q.Encode()
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, u.String(), nil)
	if err != nil {
		return Profile{}, err
	}
	res, err := e.client.Do(req)
	if err != nil {
		return Profile{}, fmt.Errorf("ely.by unavailable: %w", err)
	}
	defer func() { _ = res.Body.Close() }()
	if res.StatusCode == http.StatusNoContent || res.StatusCode == http.StatusNotFound {
		return Profile{}, ErrProofRejected
	}
	if res.StatusCode != http.StatusOK {
		return Profile{}, fmt.Errorf("ely.by returned HTTP %d", res.StatusCode)
	}
	var body struct {
		ID   string `json:"id"`
		Name string `json:"name"`
	}
	dec := json.NewDecoder(io.LimitReader(res.Body, 1<<20))
	if err = dec.Decode(&body); err != nil {
		return Profile{}, ErrProofRejected
	}
	if err = dec.Decode(new(any)); err != io.EOF {
		return Profile{}, ErrProofRejected
	}
	id, err := uuid.Parse(body.ID)
	if err != nil || id == uuid.Nil || !usernamePattern.MatchString(body.Name) || !strings.EqualFold(body.Name, username) {
		return Profile{}, ErrProofRejected
	}
	return Profile{ID: id, Name: body.Name}, nil
}
