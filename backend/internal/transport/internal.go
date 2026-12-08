package transport

import (
	"crypto/subtle"
	"errors"
	"net/http"
	"strings"

	"github.com/farin-works/luminants/backend/internal/config"
	"github.com/farin-works/luminants/backend/internal/connectpermits"
	"github.com/farin-works/luminants/backend/internal/gameservers"
	"github.com/farin-works/luminants/backend/internal/matches"
	"github.com/go-chi/chi/v5"
	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"
)

type GameAPI struct {
	Servers *gameservers.Service
	Matches *matches.Service
	Config  config.Config
	Permits *connectpermits.Service
}

func (g *GameAPI) Routes() http.Handler {
	r := chi.NewRouter()
	r.Post("/v1/servers/register", g.register)
	r.Post("/v1/servers/heartbeat", g.heartbeat)
	r.Post("/v1/servers/drain", g.drain)
	r.Post("/v1/servers/resume", g.resume)
	r.Get("/v1/servers/assignments", g.assignments)
	r.Post("/v1/servers/arenas", g.addArena)
	r.Post("/v1/servers/arenas/{arenaId}/readiness", g.arenaReadiness)
	r.Post("/v1/matches/{id}/player-connected", g.playerConnected)
	r.Post("/v1/matches/{id}/start", g.start)
	r.Post("/v1/matches/{id}/events", g.matchEvent)
	r.Post("/v1/matches/{id}/finish", g.finish)
	r.Post("/v1/matches/{id}/disconnect", g.disconnect)
	r.Post("/v1/matches/{id}/verify-permit", g.verifyPermit)
	r.Post("/v1/matches/{id}/server-failure", g.serverFailure)
	return r
}

func (g *GameAPI) assignments(w http.ResponseWriter, r *http.Request) {
	server, ok := g.authorize(w, r)
	if !ok {
		return
	}
	items, err := g.Servers.Assignments(r.Context(), server)
	if err != nil {
		Fail(w, 503, "STORAGE_ERROR", "assignments unavailable")
		return
	}
	JSON(w, 200, map[string]any{"items": items})
}

func (g *GameAPI) verifyPermit(w http.ResponseWriter, r *http.Request) {
	server, ok := g.authorize(w, r)
	if !ok {
		return
	}
	matchID, ok := matchUUID(w, r)
	if !ok {
		return
	}
	var body struct {
		PlayerID uuid.UUID `json:"playerId"`
		Token    string    `json:"token"`
	}
	if !Decode(w, r, &body) {
		return
	}
	if body.PlayerID == uuid.Nil || len(body.Token) > 128 || body.Token == "" {
		Fail(w, 400, "INVALID_PERMIT", "invalid permit")
		return
	}
	if g.Permits == nil {
		Fail(w, 503, "NOT_READY", "permits unavailable")
		return
	}
	elyID, err := g.Permits.Consume(r.Context(), matchID, server, body.PlayerID, body.Token)
	if errors.Is(err, connectpermits.ErrDenied) {
		Fail(w, 403, "PERMIT_DENIED", "permit rejected or already used")
		return
	}
	if err != nil {
		Fail(w, 503, "STORAGE_ERROR", "permit validation unavailable")
		return
	}
	JSON(w, 200, map[string]any{"playerId": body.PlayerID, "elyUuid": elyID, "verified": true})
}

func (g *GameAPI) serverFailure(w http.ResponseWriter, r *http.Request) {
	server, ok := g.authorize(w, r)
	if !ok {
		return
	}
	matchID, ok := matchUUID(w, r)
	if !ok {
		return
	}
	if err := g.Matches.Fail(r.Context(), matchID, server); err != nil {
		gameError(w, err)
		return
	}
	JSON(w, 200, map[string]any{"matchId": matchID, "status": "TECHNICAL_FAILURE"})
}

func bearer(r *http.Request) string {
	parts := strings.Fields(r.Header.Get("Authorization"))
	if len(parts) != 2 || !strings.EqualFold(parts[0], "Bearer") {
		return ""
	}
	return parts[1]
}

func (g *GameAPI) authorize(w http.ResponseWriter, r *http.Request) (uuid.UUID, bool) {
	token := bearer(r)
	if token == "" {
		Fail(w, 401, "UNAUTHORIZED", "game server credential required")
		return uuid.Nil, false
	}
	if g.Servers == nil {
		Fail(w, 503, "NOT_READY", "game server authentication unavailable")
		return uuid.Nil, false
	}
	id, err := g.Servers.Authenticate(r.Context(), token)
	if err != nil {
		Fail(w, 401, "UNAUTHORIZED", "invalid game server credential")
		return uuid.Nil, false
	}
	return id, true
}

func (g *GameAPI) register(w http.ResponseWriter, r *http.Request) {
	if len(g.Config.ServerAPIKey) < 32 {
		Fail(w, 503, "PROVISIONING_DISABLED", "set SERVER_API_KEY (32+ characters)")
		return
	}
	if subtle.ConstantTimeCompare([]byte(bearer(r)), []byte(g.Config.ServerAPIKey)) != 1 {
		Fail(w, 401, "UNAUTHORIZED", "bootstrap credential required")
		return
	}
	var body struct {
		Region         string   `json:"region"`
		Address        string   `json:"address"`
		SupportedModes []string `json:"supportedModes"`
		Capacity       int      `json:"capacity"`
	}
	if !Decode(w, r, &body) {
		return
	}
	if len(body.Region) > 48 || len(body.Address) > 256 || len(body.SupportedModes) > 32 || body.Capacity > 128 || body.Capacity < 1 {
		Fail(w, 400, "INVALID_SERVER", "server configuration exceeds bounds")
		return
	}
	id, token, err := g.Servers.Register(r.Context(), body.Region, body.Address, body.SupportedModes, body.Capacity)
	if err != nil {
		Fail(w, 400, "INVALID_SERVER", "registration failed")
		return
	}
	JSON(w, 201, map[string]any{"serverId": id, "credential": token})
}

func (g *GameAPI) heartbeat(w http.ResponseWriter, r *http.Request) {
	id, ok := g.authorize(w, r)
	if !ok {
		return
	}
	if err := g.Servers.Heartbeat(r.Context(), id); err != nil {
		Fail(w, 503, "HEARTBEAT_FAILED", "heartbeat not saved")
		return
	}
	JSON(w, 200, map[string]any{"serverId": id, "status": "ONLINE"})
}

func (g *GameAPI) drain(w http.ResponseWriter, r *http.Request) {
	id, ok := g.authorize(w, r)
	if !ok {
		return
	}
	if err := g.Servers.Drain(r.Context(), id); err != nil {
		Fail(w, 409, "DRAIN_FAILED", "game server cannot drain")
		return
	}
	JSON(w, 200, map[string]any{"serverId": id, "status": "DRAINING"})
}

func (g *GameAPI) resume(w http.ResponseWriter, r *http.Request) {
	id, ok := g.authorize(w, r)
	if !ok {
		return
	}
	if err := g.Servers.Resume(r.Context(), id); err != nil {
		Fail(w, 409, "RESUME_FAILED", "game server cannot resume")
		return
	}
	JSON(w, 200, map[string]any{"serverId": id, "status": "ONLINE"})
}

func (g *GameAPI) arenaReadiness(w http.ResponseWriter, r *http.Request) {
	server, ok := g.authorize(w, r)
	if !ok {
		return
	}
	id, err := uuid.Parse(chi.URLParam(r, "arenaId"))
	if err != nil || id == uuid.Nil {
		Fail(w, 400, "INVALID_ARENA", "invalid arena ID")
		return
	}
	var body struct {
		Ready *bool `json:"ready"`
	}
	if !Decode(w, r, &body) {
		return
	}
	if body.Ready == nil {
		Fail(w, 400, "INVALID_ARENA", "readiness required")
		return
	}
	if err := g.Servers.SetArenaReady(r.Context(), server, id, *body.Ready); err != nil {
		gameError(w, err)
		return
	}
	JSON(w, 200, map[string]any{"arenaId": id, "ready": *body.Ready})
}

func (g *GameAPI) addArena(w http.ResponseWriter, r *http.Request) {
	id, ok := g.authorize(w, r)
	if !ok {
		return
	}
	var body struct {
		ModeID string `json:"modeId"`
		Name   string `json:"name"`
		Test   bool   `json:"test"`
	}
	if !Decode(w, r, &body) {
		return
	}
	if len(body.ModeID) > 64 || len(body.Name) > 64 || body.ModeID == "" || strings.TrimSpace(body.Name) == "" {
		Fail(w, 400, "INVALID_ARENA", "invalid arena")
		return
	}
	arena, err := g.Servers.AddArenaScoped(r.Context(), id, body.ModeID, body.Name, body.Test)
	if err != nil {
		Fail(w, 400, "INVALID_ARENA", "arena could not be created")
		return
	}
	JSON(w, 201, map[string]any{"arenaId": arena, "serverId": id, "modeId": body.ModeID, "test": body.Test})
}

func matchUUID(w http.ResponseWriter, r *http.Request) (uuid.UUID, bool) {
	id, err := uuid.Parse(chi.URLParam(r, "id"))
	if err != nil {
		Fail(w, 400, "INVALID_MATCH", "invalid match ID")
		return uuid.Nil, false
	}
	return id, true
}

func gameError(w http.ResponseWriter, err error) {
	switch {
	case errors.Is(err, matches.ErrConflict):
		Fail(w, 409, "MATCH_CONFLICT", "invalid match state or conflicting result")
	case errors.Is(err, matches.ErrForbidden):
		Fail(w, 403, "MATCH_FORBIDDEN", "server is not assigned to match")
	case errors.Is(err, pgx.ErrNoRows):
		Fail(w, 404, "MATCH_NOT_FOUND", "match not found")
	default:
		Fail(w, 503, "MATCH_ERROR", "match operation unavailable")
	}
}

func (g *GameAPI) start(w http.ResponseWriter, r *http.Request) {
	server, ok := g.authorize(w, r)
	if !ok {
		return
	}
	id, ok := matchUUID(w, r)
	if !ok {
		return
	}
	if err := g.Matches.Start(r.Context(), id, server); err != nil {
		gameError(w, err)
		return
	}
	JSON(w, 200, map[string]string{"status": "PLAYING"})
}

func (g *GameAPI) finish(w http.ResponseWriter, r *http.Request) {
	server, ok := g.authorize(w, r)
	if !ok {
		return
	}
	id, ok := matchUUID(w, r)
	if !ok {
		return
	}
	var body struct {
		WinnerID uuid.UUID `json:"winnerId"`
		Reason   string    `json:"reason"`
		EventID  uuid.UUID `json:"eventId"`
	}
	if !Decode(w, r, &body) {
		return
	}
	if body.WinnerID == uuid.Nil || body.EventID == uuid.Nil {
		Fail(w, 400, "INVALID_RESULT", "winnerId and eventId required")
		return
	}
	if err := g.Matches.Finish(r.Context(), id, server, body.WinnerID, body.Reason); err != nil {
		gameError(w, err)
		return
	}
	JSON(w, 200, map[string]any{"matchId": id, "status": "FINISHED"})
}

// A disconnect is only a technical defeat when a trusted active Purpur server
// reports it. The active match row is locked by Finish to arbitrate races.
func (g *GameAPI) disconnect(w http.ResponseWriter, r *http.Request) {
	server, ok := g.authorize(w, r)
	if !ok {
		return
	}
	id, ok := matchUUID(w, r)
	if !ok {
		return
	}
	var body struct {
		PlayerID uuid.UUID `json:"playerId"`
		Reason   string    `json:"reason"`
		EventID  uuid.UUID `json:"eventId"`
	}
	if !Decode(w, r, &body) {
		return
	}
	if body.PlayerID == uuid.Nil || body.EventID == uuid.Nil || (body.Reason != "PLAYER_DISCONNECTED" && body.Reason != "PLAYER_KICKED" && body.Reason != "PLAYER_FORFEITED") {
		Fail(w, 400, "INVALID_EVENT", "invalid technical defeat event")
		return
	}
	var winner uuid.UUID
	err := g.Servers.MatchOpponent(r.Context(), id, server, body.PlayerID).Scan(&winner)
	if errors.Is(err, pgx.ErrNoRows) {
		Fail(w, 403, "MATCH_FORBIDDEN", "invalid server or participant")
		return
	}
	if err != nil {
		Fail(w, 503, "MATCH_ERROR", "match unavailable")
		return
	}
	if err := g.Matches.Finish(r.Context(), id, server, winner, body.Reason); err != nil {
		gameError(w, err)
		return
	}
	JSON(w, 200, map[string]any{"matchId": id, "status": "FINISHED", "winnerId": winner})
}

func (g *GameAPI) playerConnected(w http.ResponseWriter, r *http.Request) {
	server, ok := g.authorize(w, r)
	if !ok {
		return
	}
	id, ok := matchUUID(w, r)
	if !ok {
		return
	}
	var body struct {
		PlayerID uuid.UUID `json:"playerId"`
		EventID  uuid.UUID `json:"eventId"`
	}
	if !Decode(w, r, &body) {
		return
	}
	if body.PlayerID == uuid.Nil || body.EventID == uuid.Nil {
		Fail(w, 400, "INVALID_EVENT", "playerId and eventId required")
		return
	}
	if err := g.Servers.RecordMatchEvent(r.Context(), id, server, body.PlayerID, body.EventID, "match.player_connected", nil); err != nil {
		gameError(w, err)
		return
	}
	JSON(w, 200, map[string]string{"status": "recorded"})
}

func (g *GameAPI) matchEvent(w http.ResponseWriter, r *http.Request) {
	server, ok := g.authorize(w, r)
	if !ok {
		return
	}
	id, ok := matchUUID(w, r)
	if !ok {
		return
	}
	var body struct {
		PlayerID *uuid.UUID     `json:"playerId"`
		EventID  uuid.UUID      `json:"eventId"`
		Type     string         `json:"type"`
		Data     map[string]any `json:"data"`
	}
	if !Decode(w, r, &body) {
		return
	}
	if body.EventID == uuid.Nil || (body.Type != "match.round_finished" && body.Type != "match.player_disconnected") {
		Fail(w, 400, "INVALID_EVENT", "unsupported event type")
		return
	}
	player := uuid.Nil
	if body.PlayerID != nil {
		player = *body.PlayerID
	}
	if body.Type == "match.player_disconnected" && player == uuid.Nil {
		Fail(w, 400, "INVALID_EVENT", "playerId required for disconnect event")
		return
	}
	if err := g.Servers.RecordMatchEvent(r.Context(), id, server, player, body.EventID, body.Type, body.Data); err != nil {
		gameError(w, err)
		return
	}
	JSON(w, 200, map[string]string{"status": "recorded"})
}
