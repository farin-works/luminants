package realtime

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"net/http"
	"sync"
	"sync/atomic"
	"time"

	"github.com/coder/websocket"
	"github.com/farin-works/luminants/backend/internal/auth"
	"github.com/farin-works/luminants/backend/internal/matches"
	"github.com/farin-works/luminants/backend/internal/matchmaking"
	"github.com/farin-works/luminants/backend/internal/sessions"
	"github.com/google/uuid"
	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/redis/go-redis/v9"
)

const maxMessageSize = 16 * 1024

type Gateway struct {
	Auth     *auth.Service
	Session  *sessions.Service
	Queue    *matchmaking.Service
	Matches  *matches.Service
	DB       *pgxpool.Pool
	Logger   *slog.Logger
	Presence redis.UniversalClient
	active   atomic.Int64
	closing  atomic.Bool
	peers    sync.Map // active *websocket.Conn
	MaxConns int64
}

func New(a *auth.Service, sess *sessions.Service, q *matchmaking.Service, m *matches.Service, db *pgxpool.Pool, logger *slog.Logger) *Gateway {
	return &Gateway{Auth: a, Session: sess, Queue: q, Matches: m, DB: db, Logger: logger, MaxConns: 2000}
}

type Envelope struct {
	V         int             `json:"v"`
	EventID   string          `json:"eventId,omitempty"`
	RequestID string          `json:"requestId,omitempty"`
	Type      string          `json:"type"`
	Timestamp time.Time       `json:"timestamp,omitempty"`
	Data      json.RawMessage `json:"data,omitempty"`
}

type peer struct {
	conn          *websocket.Conn
	writeMu       sync.Mutex
	player        atomic.Value // uuid.UUID
	token         atomic.Value // opaque Luminants token, never logged
	attempts      atomic.Int32
	presenceToken string
	gate          *Gateway
}

// Close terminates upgraded sockets, which are not drained by http.Server.Shutdown.
func (g *Gateway) Close() {
	g.closing.Store(true)
	g.peers.Range(func(key, _ any) bool {
		_ = key.(*websocket.Conn).Close(websocket.StatusGoingAway, "server shutting down")
		return true
	})
}

func (g *Gateway) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	if g.closing.Load() {
		http.Error(w, "server shutting down", http.StatusServiceUnavailable)
		return
	}
	if g.active.Add(1) > g.MaxConns {
		g.active.Add(-1)
		http.Error(w, "realtime connection limit reached", http.StatusServiceUnavailable)
		return
	}
	defer g.active.Add(-1)
	conn, err := websocket.Accept(w, r, &websocket.AcceptOptions{CompressionMode: websocket.CompressionDisabled})
	if err != nil {
		return
	}
	conn.SetReadLimit(maxMessageSize)
	g.peers.Store(conn, struct{}{})
	defer g.peers.Delete(conn)
	defer conn.Close(websocket.StatusNormalClosure, "")
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	p := &peer{conn: conn, gate: g}
	p.presenceToken = uuid.NewString()
	p.player.Store(uuid.Nil)
	p.token.Store("")
	defer p.leavePresence()
	go p.pulse(ctx, cancel)
	go p.stream(ctx, cancel)
	windowStarted := time.Now()
	windowRequests := 0
	for {
		kind, raw, err := conn.Read(ctx)
		if err != nil {
			return
		}
		if time.Since(windowStarted) >= time.Minute {
			windowStarted = time.Now()
			windowRequests = 0
		}
		windowRequests++
		if windowRequests > 180 {
			p.failure(ctx, "", "RATE_LIMITED", "realtime message limit exceeded")
			return
		}
		if kind != websocket.MessageText {
			p.failure(ctx, "", "INVALID_MESSAGE", "text JSON messages required")
			continue
		}
		var msg Envelope
		if err := json.Unmarshal(raw, &msg); err != nil || msg.V != 1 || len(msg.Type) > 64 || len(msg.RequestID) > 128 || msg.Type == "" {
			p.failure(ctx, msg.RequestID, "INVALID_MESSAGE", "invalid protocol envelope")
			continue
		}
		if err := p.dispatch(ctx, msg); err != nil {
			if ctx.Err() != nil {
				return
			}
			g.Logger.Warn("realtime request failed", "type", msg.Type, "error", err)
			p.failure(ctx, msg.RequestID, "REQUEST_FAILED", "operation rejected")
		}
	}
}

func (p *peer) send(ctx context.Context, name, request string, payload any) error {
	return p.sendWithID(ctx, name, request, uuid.NewString(), payload)
}

func (p *peer) sendWithID(ctx context.Context, name, request, eventID string, payload any) error {
	data, err := json.Marshal(payload)
	if err != nil {
		return err
	}
	env := Envelope{V: 1, EventID: eventID, RequestID: request, Type: name, Timestamp: time.Now().UTC(), Data: data}
	raw, err := json.Marshal(env)
	if err != nil {
		return err
	}
	p.writeMu.Lock()
	defer p.writeMu.Unlock()
	wctx, cancel := context.WithTimeout(ctx, 5*time.Second)
	defer cancel()
	return p.conn.Write(wctx, websocket.MessageText, raw)
}

func (p *peer) failure(ctx context.Context, request, code, message string) {
	_ = p.send(ctx, "error", request, map[string]string{"code": code, "message": message})
}

func (p *peer) readData(raw json.RawMessage, target any) error {
	if len(raw) == 0 || len(raw) > maxMessageSize {
		return errors.New("missing or large data")
	}
	decoder := json.NewDecoder(bytes.NewReader(raw))
	decoder.DisallowUnknownFields()
	if err := decoder.Decode(target); err != nil {
		return err
	}
	var extra any
	if !errors.Is(decoder.Decode(&extra), io.EOF) {
		return errors.New("unexpected extra JSON data")
	}
	return nil
}

func (p *peer) requirePlayer(ctx context.Context) (uuid.UUID, error) {
	id := p.player.Load().(uuid.UUID)
	if id == uuid.Nil {
		return uuid.Nil, sessions.ErrUnauthorized
	}
	token := p.token.Load().(string)
	if token == "" {
		return uuid.Nil, sessions.ErrUnauthorized
	}
	verified, err := p.gate.Session.Authenticate(ctx, token)
	if err != nil || verified != id {
		p.player.Store(uuid.Nil)
		p.token.Store("")
		return uuid.Nil, sessions.ErrUnauthorized
	}
	return id, nil
}

func (p *peer) dispatch(ctx context.Context, msg Envelope) error {
	switch msg.Type {
	case "ping":
		return p.send(ctx, "pong", msg.RequestID, map[string]any{})
	case "auth.challenge":
		if p.attempts.Add(1) > 5 {
			return errors.New("challenge attempt limit exceeded")
		}
		var v struct {
			Username string `json:"username"`
		}
		if err := p.readData(msg.Data, &v); err != nil {
			return err
		}
		challenge, err := p.gate.Auth.Challenge(ctx, v.Username)
		if err != nil {
			return err
		}
		return p.send(ctx, "auth.challenge", msg.RequestID, challenge)
	case "auth.verify":
		var v struct {
			ChallengeID string `json:"challengeId"`
		}
		if err := p.readData(msg.Data, &v); err != nil {
			return err
		}
		result, err := p.gate.Auth.Verify(ctx, v.ChallengeID)
		if err != nil {
			return err
		}
		p.player.Store(result.Player.ID)
		p.token.Store(result.Session.Token)
		if err := p.updatePresence(ctx); err != nil {
			return err
		}
		if err := p.send(ctx, "auth.authenticated", msg.RequestID, result); err != nil {
			return err
		}
		return p.snapshot(ctx, "")
	case "auth.resume":
		var v struct {
			Token string `json:"token"`
		}
		if err := p.readData(msg.Data, &v); err != nil {
			return err
		}
		id, err := p.gate.Session.Authenticate(ctx, v.Token)
		if err != nil {
			return err
		}
		p.player.Store(id)
		p.token.Store(v.Token)
		if err := p.updatePresence(ctx); err != nil {
			return err
		}
		if err := p.send(ctx, "auth.resumed", msg.RequestID, map[string]any{"playerId": id}); err != nil {
			return err
		}
		return p.snapshot(ctx, "")
	case "session.snapshot":
		return p.snapshot(ctx, msg.RequestID)
	case "queue.join":
		player, err := p.requirePlayer(ctx)
		if err != nil {
			return err
		}
		var v struct {
			ModeID string `json:"modeId"`
			Region string `json:"region"`
		}
		if err := p.readData(msg.Data, &v); err != nil {
			return err
		}
		entry, err := p.gate.Queue.Join(ctx, player, v.ModeID, v.Region)
		if err != nil {
			return err
		}
		return p.send(ctx, "queue.joined", msg.RequestID, entry)
	case "queue.leave":
		player, err := p.requirePlayer(ctx)
		if err != nil {
			return err
		}
		if err := p.gate.Queue.Leave(ctx, player); err != nil {
			return err
		}
		return p.send(ctx, "queue.left", msg.RequestID, map[string]any{})
	case "match.accept", "match.decline":
		player, err := p.requirePlayer(ctx)
		if err != nil {
			return err
		}
		var v struct {
			MatchID string `json:"matchId"`
		}
		if err := p.readData(msg.Data, &v); err != nil {
			return err
		}
		id, err := uuid.Parse(v.MatchID)
		if err != nil {
			return err
		}
		if msg.Type == "match.accept" {
			err = p.gate.Matches.Accept(ctx, id, player)
		} else {
			err = p.gate.Matches.Decline(ctx, id, player)
		}
		if err != nil {
			return err
		}
		return p.snapshot(ctx, msg.RequestID)
	default:
		return fmt.Errorf("unrecognized message type %q", msg.Type)
	}
}

func (p *peer) snapshot(ctx context.Context, requestID string) error {
	id, err := p.requirePlayer(ctx)
	if err != nil {
		return err
	}
	queue, err := p.gate.Queue.Status(ctx, id)
	if err != nil {
		return err
	}
	rows, err := p.gate.DB.Query(ctx, `SELECT m.id,m.status,m.mode_id,m.game_server_id,m.accept_deadline FROM matches m JOIN match_participants p ON p.match_id=m.id WHERE p.player_id=$1 AND m.status IN ('CREATED','AWAITING_ACCEPTANCE','PREPARING','WAITING_FOR_PLAYERS','PLAYING','FINALIZING') ORDER BY m.created_at DESC LIMIT 1`, id)
	if err != nil {
		return err
	}
	var match any
	for rows.Next() {
		var matchID uuid.UUID
		var status, mode string
		var server *uuid.UUID
		var deadline *time.Time
		if err := rows.Scan(&matchID, &status, &mode, &server, &deadline); err != nil {
			rows.Close()
			return err
		}
		match = map[string]any{"matchId": matchID, "status": status, "modeId": mode, "serverId": server, "acceptDeadline": deadline}
	}
	err = rows.Err()
	rows.Close()
	if err != nil {
		return err
	}
	return p.send(ctx, "session.snapshot", requestID, map[string]any{"playerId": id, "queue": queue, "match": match, "state": "LOBBY_READY"})
}

func (p *peer) pulse(ctx context.Context, cancel context.CancelFunc) {
	ticker := time.NewTicker(20 * time.Second)
	defer ticker.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
			token := p.token.Load().(string)
			if token != "" {
				checkCtx, checkCancel := context.WithTimeout(ctx, 5*time.Second)
				_, authErr := p.gate.Session.Authenticate(checkCtx, token)
				checkCancel()
				if authErr != nil {
					p.failure(ctx, "", "SESSION_EXPIRED", "session no longer valid")
					cancel()
					return
				}
				if err := p.updatePresence(ctx); err != nil {
					cancel()
					return
				}
			}
			pingCtx, pingCancel := context.WithTimeout(ctx, 8*time.Second)
			err := p.conn.Ping(pingCtx)
			pingCancel()
			if err != nil {
				cancel()
				return
			}
		}
	}
}

func (p *peer) updatePresence(ctx context.Context) error {
	if p.gate.Presence == nil {
		return nil
	}
	player := p.player.Load().(uuid.UUID)
	if player == uuid.Nil {
		return nil
	}
	return p.gate.Presence.Set(ctx, "presence:"+player.String(), p.presenceToken, 45*time.Second).Err()
}

func (p *peer) leavePresence() {
	if p.gate.Presence == nil {
		return
	}
	player := p.player.Load().(uuid.UUID)
	if player == uuid.Nil {
		return
	}
	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
	defer cancel()
	const compareDelete = `if redis.call('GET',KEYS[1])==ARGV[1] then return redis.call('DEL',KEYS[1]) else return 0 end`
	_ = p.gate.Presence.Eval(ctx, compareDelete, []string{"presence:" + player.String()}, p.presenceToken).Err()
}

// stream replays match lifecycle events from durable PostgreSQL rows. Each
// event keeps its original id so clients can deduplicate after reconnection.
func (p *peer) stream(ctx context.Context, cancel context.CancelFunc) {
	ticker := time.NewTicker(2 * time.Second)
	defer ticker.Stop()
	var current uuid.UUID
	cursorTime := time.Now().Add(-30 * time.Minute).UTC()
	cursorID := uuid.Nil
	for {
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
			id := p.player.Load().(uuid.UUID)
			if id == uuid.Nil {
				continue
			}
			if id != current {
				current = id
				cursorTime = time.Now().Add(-30 * time.Minute).UTC()
				cursorID = uuid.Nil
			}
			queryCtx, queryCancel := context.WithTimeout(ctx, 5*time.Second)
			rows, err := p.gate.DB.Query(queryCtx, `SELECT e.id,e.event_type,e.match_id,e.created_at FROM match_events e JOIN match_participants p ON p.match_id=e.match_id WHERE p.player_id=$1 AND e.event_type<>'MATCH_QUEUE_TICKETS' AND (e.created_at,e.id)>($2,$3) ORDER BY e.created_at,e.id LIMIT 100`, id, cursorTime, cursorID)
			if err != nil {
				queryCancel()
				p.gate.Logger.Warn("event replay failed", "error", err)
				continue
			}
			type record struct {
				id      uuid.UUID
				kind    string
				matchID uuid.UUID
				at      time.Time
			}
			batch := make([]record, 0)
			for rows.Next() {
				var r record
				if rows.Scan(&r.id, &r.kind, &r.matchID, &r.at) != nil {
					break
				}
				batch = append(batch, r)
			}
			batchErr := rows.Err()
			rows.Close()
			queryCancel()
			if batchErr != nil {
				continue
			}
			for _, event := range batch {
				name := event.kind
				switch event.kind {
				case "MATCH_CREATED":
					name = "match.found"
				case "MATCH_READY":
					name = "match.ready"
				case "MATCH_STARTED":
					name = "match.started"
				case "MATCH_FINISHED":
					name = "match.finished"
				case "MATCH_CANCELLED":
					name = "match.cancelled"
				case "MATCH_TECHNICAL_FAILURE":
					name = "match.technical_failure"
				}
				if err := p.sendWithID(ctx, name, "", event.id.String(), map[string]any{"matchId": event.matchID}); err != nil {
					cancel()
					return
				}
				cursorTime, cursorID = event.at, event.id
			}
		}
	}
}
