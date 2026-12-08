package transport

import (
	"context"
	"crypto/subtle"
	"encoding/json"
	"errors"
	"io"
	"log/slog"
	"net/http"
	"strconv"
	"strings"
	"sync/atomic"
	"time"

	"github.com/farin-works/luminants/backend/internal/config"
	"github.com/farin-works/luminants/backend/internal/connectpermits"
	"github.com/farin-works/luminants/backend/internal/leaderboards"
	"github.com/farin-works/luminants/backend/internal/netpolicy"
	"github.com/farin-works/luminants/backend/internal/persistence"
	"github.com/farin-works/luminants/backend/internal/ratings"
	"github.com/farin-works/luminants/backend/internal/sessions"
	"github.com/go-chi/chi/v5"
	"github.com/go-chi/chi/v5/middleware"
	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"
)

// Authenticator verifies an opaque Luminants session, never a client-supplied UUID.
type Authenticator interface {
	Authenticate(context.Context, string) (uuid.UUID, error)
	Refresh(context.Context, string) (sessions.Session, error)
	Logout(context.Context, string) error
}

type Handler struct {
	Store        *persistence.Store
	Config       config.Config
	Sessions     Authenticator
	Logger       *slog.Logger
	Ratings      *ratings.Service
	Leaders      *leaderboards.Service
	Permits      *connectpermits.Service
	Realtime     http.Handler
	Internal     http.Handler
	DevBots      *DevAPI
	Requests     atomic.Uint64
	Errors       atomic.Uint64
	ReadyCheck   func(context.Context) error
	requestSlots chan struct{}
}

func New(store *persistence.Store, cfg config.Config, sessions Authenticator, logger *slog.Logger) *Handler {
	return &Handler{Store: store, Config: cfg, Sessions: sessions, Logger: logger,
		Ratings: ratings.New(store.DB, ratings.PolicyFromConfig(cfg)), Leaders: leaderboards.New(store.DB), requestSlots: make(chan struct{}, 256)}
}

func (h *Handler) Router() http.Handler {
	r := chi.NewRouter()
	r.Use(middleware.Recoverer, middleware.RequestID)
	r.Use(h.measure, h.boundRequest)
	r.Get("/health/live", func(w http.ResponseWriter, _ *http.Request) { JSON(w, 200, map[string]string{"status": "ok"}) })
	r.Get("/health/ready", h.ready)
	r.Get("/metrics", h.metrics)
	r.Route("/v1", func(r chi.Router) {
		r.Use(h.rateLimit("public", 150, time.Minute))
		r.Get("/modes", h.modes)
		r.Get("/seasons/current", h.currentSeason)
		r.Get("/me", h.me)
		r.Patch("/me/preferences", h.updatePreferences)
		r.Get("/players/{id}", h.player)
		r.Get("/players/{id}/ratings", h.playerRatings)
		r.Get("/players/{id}/matches", h.playerMatches)
		r.Get("/leaderboards/{mode}", h.leaderboard)
		r.Get("/leaderboards/{mode}/players/{playerId}/position", h.position)
		r.Get("/matches/{id}", h.match)
		r.Post("/matches/{id}/connect-permit", h.connectPermit)
		r.Get("/realtime", h.realtime)
		r.Post("/sessions/refresh", h.sessionRefresh)
		r.Post("/sessions/revoke", h.sessionRevoke)
	})
	if h.DevBots != nil && h.Config.DevBotsEnabled && h.Config.AppEnv == "test" {
		r.Mount("/internal/dev", h.rateLimit("dev", 40, time.Minute)(h.DevBots.Routes()))
	}
	if h.Internal != nil {
		r.Mount("/internal", h.rateLimit("internal", 100, time.Minute)(h.Internal))
	}
	return r
}

func (h *Handler) position(w http.ResponseWriter, r *http.Request) {
	id, err := uuid.Parse(chi.URLParam(r, "playerId"))
	if err != nil {
		Fail(w, 400, "INVALID_PLAYER", "invalid player UUID")
		return
	}
	season, err := h.activeSeason(r.Context())
	if err != nil {
		Fail(w, 503, "SEASON_UNAVAILABLE", "active season unavailable")
		return
	}
	mode := chi.URLParam(r, "mode")
	position, err := h.Leaders.Position(r.Context(), mode, season, id)
	if errors.Is(err, pgx.ErrNoRows) {
		Fail(w, 404, "POSITION_NOT_FOUND", "no ranked position")
		return
	}
	if err != nil {
		Fail(w, 503, "STORAGE_ERROR", "leaderboard position unavailable")
		return
	}
	JSON(w, 200, map[string]any{"modeId": mode, "seasonId": season, "playerId": id, "position": position})
}

func (h *Handler) connectPermit(w http.ResponseWriter, r *http.Request) {
	id, err := h.authorized(r)
	if err != nil {
		Fail(w, 401, "UNAUTHORIZED", "valid session required")
		return
	}
	matchID, ok := matchUUID(w, r)
	if !ok {
		return
	}
	if h.Permits == nil {
		Fail(w, 503, "NOT_READY", "permits unavailable")
		return
	}
	permit, err := h.Permits.Issue(r.Context(), matchID, id)
	if errors.Is(err, connectpermits.ErrDenied) {
		Fail(w, 409, "PERMIT_DENIED", "not ready or not a participant")
		return
	}
	if err != nil {
		Fail(w, 503, "STORAGE_ERROR", "permit unavailable")
		return
	}
	JSON(w, 200, permit)
}

func (h *Handler) sessionRefresh(w http.ResponseWriter, r *http.Request) {
	token := bearer(r)
	if token == "" || h.Sessions == nil {
		Fail(w, 401, "UNAUTHORIZED", "valid session required")
		return
	}
	s, err := h.Sessions.Refresh(r.Context(), token)
	if err != nil {
		Fail(w, 401, "UNAUTHORIZED", "session expired or revoked")
		return
	}
	JSON(w, 200, s)
}

func (h *Handler) sessionRevoke(w http.ResponseWriter, r *http.Request) {
	token := bearer(r)
	if token == "" || h.Sessions == nil {
		Fail(w, 401, "UNAUTHORIZED", "valid session required")
		return
	}
	if err := h.Sessions.Logout(r.Context(), token); err != nil {
		Fail(w, 401, "UNAUTHORIZED", "invalid session")
		return
	}
	w.WriteHeader(204)
}

func (h *Handler) realtime(w http.ResponseWriter, r *http.Request) {
	if h.Realtime == nil {
		Fail(w, 503, "NOT_READY", "realtime unavailable")
		return
	}
	h.Realtime.ServeHTTP(w, r)
}

func (h *Handler) measure(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		h.Requests.Add(1)
		start := time.Now()
		recorded := middleware.NewWrapResponseWriter(w, r.ProtoMajor)
		next.ServeHTTP(recorded, r)
		if recorded.Status() >= 400 {
			h.Errors.Add(1)
		}
		h.Logger.Debug("request", "method", r.Method, "route", chi.RouteContext(r.Context()).RoutePattern(), "status", recorded.Status(), "elapsed_ms", time.Since(start).Milliseconds())
	})
}

// HTTP requests have independent concurrency and deadlines; upgraded sockets
// are bounded by the realtime gateway and use their own lifecycle deadlines.
func (h *Handler) boundRequest(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("X-Content-Type-Options", "nosniff")
		w.Header().Set("Cache-Control", "no-store")
		if r.Method == http.MethodGet && r.URL.Path == "/v1/realtime" && strings.EqualFold(r.Header.Get("Upgrade"), "websocket") {
			next.ServeHTTP(w, r)
			return
		}
		if h.requestSlots != nil {
			select {
			case h.requestSlots <- struct{}{}:
				defer func() { <-h.requestSlots }()
			default:
				Fail(w, 503, "BUSY", "request capacity exhausted")
				return
			}
		}
		ctx, cancel := context.WithTimeout(r.Context(), 10*time.Second)
		defer cancel()
		next.ServeHTTP(w, r.WithContext(ctx))
	})
}

func (h *Handler) rateLimit(scope string, count int64, window time.Duration) func(http.Handler) http.Handler {
	const lua = `local n=redis.call('INCR',KEYS[1]); if n==1 then redis.call('PEXPIRE',KEYS[1],ARGV[1]) end; return n`
	return func(next http.Handler) http.Handler {
		return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			addr := netpolicy.ClientIP(r, h.Config.TrustedProxyCIDRs)
			key := "rate:api:" + scope + ":" + netpolicy.BudgetKey(addr)
			ctx, cancel := context.WithTimeout(r.Context(), 2*time.Second)
			n, err := h.Store.Redis.Eval(ctx, lua, []string{key}, window.Milliseconds()).Int64()
			cancel()
			if err != nil {
				Fail(w, http.StatusServiceUnavailable, "DEPENDENCY_UNAVAILABLE", "rate limit storage unavailable")
				return
			}
			if n > count {
				Fail(w, http.StatusTooManyRequests, "RATE_LIMITED", "request limit exceeded")
				return
			}
			next.ServeHTTP(w, r)
		})
	}
}

func (h *Handler) ready(w http.ResponseWriter, r *http.Request) {
	ctx, cancel := context.WithTimeout(r.Context(), 2*time.Second)
	defer cancel()
	if err := h.Store.Ping(ctx); err != nil {
		Fail(w, 503, "NOT_READY", "dependencies unavailable")
		return
	}
	if h.ReadyCheck != nil && h.ReadyCheck(ctx) != nil {
		Fail(w, 503, "NOT_READY", "service not ready")
		return
	}
	JSON(w, 200, map[string]string{"status": "ready"})
}

func (h *Handler) metrics(w http.ResponseWriter, r *http.Request) {
	if h.Config.AppEnv == "production" {
		if h.Config.MetricsToken == "" {
			http.NotFound(w, r)
			return
		}
		if subtle.ConstantTimeCompare([]byte(bearer(r)), []byte(h.Config.MetricsToken)) != 1 {
			Fail(w, 401, "UNAUTHORIZED", "metrics credential required")
			return
		}
	}
	w.Header().Set("Content-Type", "text/plain; version=0.0.4")
	_, _ = io.WriteString(w, "# HELP luminants_http_requests_total HTTP requests received.\n# TYPE luminants_http_requests_total counter\nluminants_http_requests_total "+strconv.FormatUint(h.Requests.Load(), 10)+"\n"+
		"# HELP luminants_http_errors_total HTTP errors tracked.\n# TYPE luminants_http_errors_total counter\nluminants_http_errors_total "+strconv.FormatUint(h.Errors.Load(), 10)+"\n")
}

func JSON(w http.ResponseWriter, status int, data any) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(data)
}

func Fail(w http.ResponseWriter, status int, code, message string) {
	JSON(w, status, map[string]any{"error": map[string]string{"code": code, "message": message}})
}

func Decode(w http.ResponseWriter, r *http.Request, target any) bool {
	r.Body = http.MaxBytesReader(w, r.Body, 16*1024)
	d := json.NewDecoder(r.Body)
	d.DisallowUnknownFields()
	if err := d.Decode(target); err != nil {
		var size *http.MaxBytesError
		if errors.As(err, &size) {
			Fail(w, 413, "BODY_TOO_LARGE", "request body exceeds 16 KiB")
			return false
		}
		Fail(w, 400, "INVALID_JSON", "invalid request body")
		return false
	}
	var extra any
	if err := d.Decode(&extra); !errors.Is(err, io.EOF) {
		var size *http.MaxBytesError
		if errors.As(err, &size) {
			Fail(w, 413, "BODY_TOO_LARGE", "request body exceeds 16 KiB")
			return false
		}
		Fail(w, 400, "INVALID_JSON", "only one JSON document allowed")
		return false
	}
	return true
}

func (h *Handler) authorized(r *http.Request) (uuid.UUID, error) {
	if h.Sessions == nil {
		return uuid.Nil, errors.New("sessions disabled")
	}
	parts := strings.Fields(r.Header.Get("Authorization"))
	if len(parts) != 2 || !strings.EqualFold(parts[0], "Bearer") {
		return uuid.Nil, errors.New("bearer token required")
	}
	return h.Sessions.Authenticate(r.Context(), parts[1])
}

func (h *Handler) me(w http.ResponseWriter, r *http.Request) {
	id, err := h.authorized(r)
	if err != nil {
		Fail(w, 401, "UNAUTHORIZED", "valid session required")
		return
	}
	h.fetchPlayer(w, r, id)
}

func (h *Handler) updatePreferences(w http.ResponseWriter, r *http.Request) {
	id, err := h.authorized(r)
	if err != nil {
		Fail(w, 401, "UNAUTHORIZED", "valid session required")
		return
	}
	var body struct {
		CountryCode string `json:"countryCode"`
	}
	if !Decode(w, r, &body) {
		return
	}
	if len(body.CountryCode) != 2 || body.CountryCode[0] < 'A' || body.CountryCode[0] > 'Z' || body.CountryCode[1] < 'A' || body.CountryCode[1] > 'Z' {
		Fail(w, 400, "INVALID_COUNTRY", "countryCode must be two uppercase letters")
		return
	}
	_, err = h.Store.DB.Exec(r.Context(), `UPDATE players SET country_code=$1,updated_at=now() WHERE id=$2 AND account_status='ACTIVE'`, body.CountryCode, id)
	if err != nil {
		Fail(w, 503, "STORAGE_ERROR", "preferences not updated")
		return
	}
	h.fetchPlayer(w, r, id)
}

func (h *Handler) player(w http.ResponseWriter, r *http.Request) {
	id, err := uuid.Parse(chi.URLParam(r, "id"))
	if err != nil {
		Fail(w, 400, "INVALID_PLAYER", "invalid player UUID")
		return
	}
	h.fetchPlayer(w, r, id)
}

func (h *Handler) fetchPlayer(w http.ResponseWriter, r *http.Request, id uuid.UUID) {
	var nickname, status string
	var country *string
	var created time.Time
	if err := h.Store.DB.QueryRow(r.Context(), `SELECT nickname,country_code,account_status,created_at FROM players WHERE id=$1`, id).Scan(&nickname, &country, &status, &created); err != nil {
		Fail(w, 404, "PLAYER_NOT_FOUND", "player not found")
		return
	}
	JSON(w, 200, map[string]any{"playerId": id, "nickname": nickname, "countryCode": country, "accountStatus": status, "createdAt": created})
}

func (h *Handler) modes(w http.ResponseWriter, r *http.Request) {
	rows, err := h.Store.DB.Query(r.Context(), `SELECT id,name,best_of,enabled FROM game_modes ORDER BY id`)
	if err != nil {
		Fail(w, 503, "STORAGE_ERROR", "modes unavailable")
		return
	}
	defer rows.Close()
	result := make([]map[string]any, 0)
	for rows.Next() {
		var id, name string
		var best int
		var enabled bool
		if err := rows.Scan(&id, &name, &best, &enabled); err != nil {
			Fail(w, 503, "STORAGE_ERROR", "modes unavailable")
			return
		}
		result = append(result, map[string]any{"id": id, "name": name, "bestOf": best, "enabled": enabled})
	}
	if rows.Err() != nil {
		Fail(w, 503, "STORAGE_ERROR", "modes unavailable")
		return
	}
	JSON(w, 200, map[string]any{"items": result})
}

func (h *Handler) activeSeason(ctx context.Context) (uuid.UUID, error) {
	var id uuid.UUID
	err := h.Store.DB.QueryRow(ctx, `SELECT id FROM seasons WHERE status='ACTIVE' AND starts_at <= now() AND (ends_at IS NULL OR ends_at>now()) LIMIT 1`).Scan(&id)
	return id, err
}

func (h *Handler) currentSeason(w http.ResponseWriter, r *http.Request) {
	var id uuid.UUID
	var name string
	var start time.Time
	var end *time.Time
	if err := h.Store.DB.QueryRow(r.Context(), `SELECT id,name,starts_at,ends_at FROM seasons WHERE status='ACTIVE' AND starts_at<=now() AND (ends_at IS NULL OR ends_at>now()) LIMIT 1`).Scan(&id, &name, &start, &end); err != nil {
		Fail(w, 503, "SEASON_UNAVAILABLE", "no active season")
		return
	}
	JSON(w, 200, map[string]any{"seasonId": id, "name": name, "startsAt": start, "endsAt": end})
}

func pagination(r *http.Request, fallback, maximum int) (int, int, bool) {
	limit, offset := fallback, 0
	if s := r.URL.Query().Get("limit"); s != "" {
		v, err := strconv.Atoi(s)
		if err != nil {
			return 0, 0, false
		}
		limit = v
	}
	if s := r.URL.Query().Get("offset"); s != "" {
		v, err := strconv.Atoi(s)
		if err != nil {
			return 0, 0, false
		}
		offset = v
	}
	return limit, offset, limit >= 1 && limit <= maximum && offset >= 0 && offset <= 10000
}

func (h *Handler) leaderboard(w http.ResponseWriter, r *http.Request) {
	limit, offset, valid := pagination(r, 30, 100)
	if !valid {
		Fail(w, 400, "INVALID_PAGINATION", "limit or offset invalid")
		return
	}
	season, err := h.activeSeason(r.Context())
	if err != nil {
		Fail(w, 503, "SEASON_UNAVAILABLE", "active season unavailable")
		return
	}
	mode := chi.URLParam(r, "mode")
	entries, err := h.Leaders.List(r.Context(), mode, season, limit, offset, h.Config.TopLimit)
	if err != nil {
		Fail(w, 503, "STORAGE_ERROR", "leaderboard unavailable")
		return
	}
	JSON(w, 200, map[string]any{"modeId": mode, "seasonId": season, "items": entries, "limit": limit, "offset": offset})
}

func (h *Handler) playerRatings(w http.ResponseWriter, r *http.Request) {
	id, err := uuid.Parse(chi.URLParam(r, "id"))
	if err != nil {
		Fail(w, 400, "INVALID_PLAYER", "invalid player UUID")
		return
	}
	season, err := h.activeSeason(r.Context())
	if err != nil {
		Fail(w, 503, "SEASON_UNAVAILABLE", "active season unavailable")
		return
	}
	rows, err := h.Store.DB.Query(r.Context(), `SELECT id FROM game_modes ORDER BY id`)
	if err != nil {
		Fail(w, 503, "STORAGE_ERROR", "ratings unavailable")
		return
	}
	var modes []string
	for rows.Next() {
		var mode string
		if err := rows.Scan(&mode); err != nil {
			rows.Close()
			Fail(w, 503, "STORAGE_ERROR", "ratings unavailable")
			return
		}
		modes = append(modes, mode)
	}
	err = rows.Err()
	rows.Close()
	if err != nil {
		Fail(w, 503, "STORAGE_ERROR", "ratings unavailable")
		return
	}
	items := make([]ratings.Rating, 0, len(modes))
	for _, mode := range modes {
		rating, err := h.Ratings.Get(r.Context(), id, mode, season, h.Config.TopLimit)
		if err != nil {
			Fail(w, 404, "PLAYER_NOT_FOUND", "player or rating unavailable")
			return
		}
		items = append(items, rating)
	}
	JSON(w, 200, map[string]any{"seasonId": season, "items": items})
}

func (h *Handler) playerMatches(w http.ResponseWriter, r *http.Request) {
	id, err := uuid.Parse(chi.URLParam(r, "id"))
	if err != nil {
		Fail(w, 400, "INVALID_PLAYER", "invalid player UUID")
		return
	}
	mode := r.URL.Query().Get("mode")
	if mode == "" || len(mode) > 64 {
		Fail(w, 400, "INVALID_MODE", "mode is required")
		return
	}
	limit, offset, valid := pagination(r, h.Config.MatchHistoryLimit, h.Config.MatchHistoryLimit)
	if !valid {
		Fail(w, 400, "INVALID_PAGINATION", "invalid limit or offset")
		return
	}
	rows, err := h.Store.DB.Query(r.Context(), `
		SELECT m.id,m.mode_id,m.season_id,p.result,m.winner_id,m.finish_reason,
		       p.elo_before,p.elo_after,COALESCE(p.elo_after-p.elo_before,0),
		       m.started_at,m.finished_at,other.player_id,op.nickname,
		       EXTRACT(EPOCH FROM (m.finished_at-m.started_at))::integer
		FROM match_participants p
		JOIN matches m ON m.id=p.match_id
		JOIN match_participants other ON other.match_id=m.id AND other.player_id<>p.player_id
		JOIN players op ON op.id=other.player_id
		WHERE p.player_id=$1 AND m.mode_id=$2 AND m.scope='RANKED' AND m.status IN ('FINISHED','CANCELLED','TECHNICAL_FAILURE')
		ORDER BY m.finished_at DESC NULLS LAST,m.id DESC LIMIT $3 OFFSET $4`, id, mode, limit, offset)
	if err != nil {
		Fail(w, 503, "STORAGE_ERROR", "match history unavailable")
		return
	}
	defer rows.Close()
	items := make([]map[string]any, 0)
	for rows.Next() {
		var matchID, seasonID, opponentID uuid.UUID
		var modeID, opponentName string
		var result, finishReason *string
		var winner *uuid.UUID
		var eloBefore, eloAfter, duration *int
		var delta int
		var started, finished *time.Time
		if err := rows.Scan(&matchID, &modeID, &seasonID, &result, &winner, &finishReason, &eloBefore, &eloAfter, &delta, &started, &finished, &opponentID, &opponentName, &duration); err != nil {
			Fail(w, 503, "STORAGE_ERROR", "match history unavailable")
			return
		}
		items = append(items, map[string]any{"matchId": matchID, "mode": modeID, "seasonId": seasonID, "result": result, "winnerId": winner, "opponent": map[string]any{"playerId": opponentID, "nickname": opponentName}, "eloBefore": eloBefore, "eloAfter": eloAfter, "eloDelta": delta, "durationSeconds": duration, "startedAt": started, "finishedAt": finished, "finishReason": finishReason})
	}
	if rows.Err() != nil {
		Fail(w, 503, "STORAGE_ERROR", "match history unavailable")
		return
	}
	JSON(w, 200, map[string]any{"items": items, "limit": limit, "offset": offset})
}

func (h *Handler) match(w http.ResponseWriter, r *http.Request) {
	id, err := uuid.Parse(chi.URLParam(r, "id"))
	if err != nil {
		Fail(w, 400, "INVALID_MATCH", "invalid match UUID")
		return
	}
	playerID, err := h.authorized(r)
	if err != nil {
		Fail(w, 401, "UNAUTHORIZED", "valid session required")
		return
	}
	var mode, status, scope string
	var season uuid.UUID
	var winner, server *uuid.UUID
	var reason *string
	var created time.Time
	var started, finished *time.Time
	err = h.Store.DB.QueryRow(r.Context(), `SELECT m.mode_id,m.season_id,m.status,m.winner_id,m.game_server_id,m.finish_reason,m.created_at,m.scope,m.started_at,m.finished_at
		FROM matches m JOIN match_participants p ON p.match_id=m.id AND p.player_id=$2 WHERE m.id=$1`, id, playerID).Scan(&mode, &season, &status, &winner, &server, &reason, &created, &scope, &started, &finished)
	if errors.Is(err, pgx.ErrNoRows) {
		Fail(w, 404, "MATCH_NOT_FOUND", "match not found")
		return
	}
	if err != nil {
		Fail(w, 503, "STORAGE_ERROR", "match unavailable")
		return
	}
	rows, err := h.Store.DB.Query(r.Context(), `SELECT mp.player_id,p.nickname,mp.result,mp.elo_before,mp.elo_after,p.is_synthetic
	FROM match_participants mp JOIN players p ON p.id=mp.player_id WHERE mp.match_id=$1 ORDER BY mp.player_id`, id)
	if err != nil {
		Fail(w, 503, "STORAGE_ERROR", "match participants unavailable")
		return
	}
	participants := make([]map[string]any, 0, 2)
	var selfBefore, selfAfter *int
	for rows.Next() {
		var pid uuid.UUID
		var nickname string
		var result *string
		var before, after *int
		var synthetic bool
		if err = rows.Scan(&pid, &nickname, &result, &before, &after, &synthetic); err != nil {
			break
		}
		participants = append(participants, map[string]any{"playerId": pid, "nickname": nickname, "result": result, "eloBefore": before, "eloAfter": after, "synthetic": synthetic})
		if pid == playerID {
			selfBefore, selfAfter = before, after
		}
	}
	if err == nil {
		err = rows.Err()
	}
	rows.Close()
	if err != nil {
		Fail(w, 503, "STORAGE_ERROR", "match participants unavailable")
		return
	}
	var duration *int
	if started != nil && finished != nil {
		d := int(finished.Sub(*started).Seconds())
		if d >= 0 {
			duration = &d
		}
	}
	var rounds int
	err = h.Store.DB.QueryRow(r.Context(), `SELECT count(*) FROM match_events WHERE match_id=$1 AND event_type='match.round_finished'`, id).Scan(&rounds)
	if err != nil {
		Fail(w, 503, "STORAGE_ERROR", "match events unavailable")
		return
	}
	// Round scores are optional because older or infrastructure-failed matches
	// may have no trustworthy final round event. Never invent them from winner
	// or Elo. Invalid server event data must not make a match unreadable.
	var scoreA, scoreB *int
	var lastRound json.RawMessage
	err = h.Store.DB.QueryRow(r.Context(), `SELECT payload FROM match_events
	WHERE match_id=$1 AND event_type='match.round_finished'
	ORDER BY created_at DESC,id DESC LIMIT 1`, id).Scan(&lastRound)
	if err == nil {
		var score struct {
			A *int `json:"scoreA"`
			B *int `json:"scoreB"`
		}
		if json.Unmarshal(lastRound, &score) == nil && score.A != nil && score.B != nil &&
			*score.A >= 0 && *score.A <= 100 && *score.B >= 0 && *score.B <= 100 {
			scoreA, scoreB = score.A, score.B
		}
	} else if !errors.Is(err, pgx.ErrNoRows) {
		Fail(w, 503, "STORAGE_ERROR", "match scores unavailable")
		return
	}
	reply := map[string]any{"matchId": id, "modeId": mode, "seasonId": season, "status": status,
		"winnerId": winner, "serverId": server, "finishReason": reason, "createdAt": created,
		"startedAt": started, "finishedAt": finished, "durationSeconds": duration, "roundsPlayed": rounds,
		"scoreA": scoreA, "scoreB": scoreB,
		"testMatch": scope == "TEST", "participants": participants, "eloBefore": selfBefore, "eloAfter": selfAfter}
	if selfBefore != nil && selfAfter != nil {
		reply["eloDelta"] = *selfAfter - *selfBefore
	}
	// A rating view is authoritative for the CURRENT tier/calibration if the
	// given match still produced the player's latest rating. Historical tiers
	// are intentionally omitted because a past leaderboard rank isn't stored.
	if scope == "RANKED" && status == "FINISHED" && selfAfter != nil {
		rating, rateErr := h.Ratings.Get(r.Context(), playerID, mode, season, h.Config.TopLimit)
		if rateErr == nil && rating.Elo == *selfAfter {
			reply["tier"] = rating.Tier
			progress := rating.MatchesPlayed
			if progress > ratings.CalibrationMatches {
				progress = ratings.CalibrationMatches
			}
			reply["calibrationProgress"] = progress
		}
	}
	JSON(w, 200, reply)
}
