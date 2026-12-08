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
	"github.com/farin-works/luminants/backend/internal/netpolicy"
	"github.com/farin-works/luminants/backend/internal/sessions"
	"github.com/google/uuid"
	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/redis/go-redis/v9"
)

const maxMessageSize = 16 * 1024

type Gateway struct {
	Auth        *auth.Service
	Session     *sessions.Service
	Queue       *matchmaking.Service
	Matches     *matches.Service
	DB          *pgxpool.Pool
	Logger      *slog.Logger
	Presence    redis.UniversalClient
	active      atomic.Int64
	closing     atomic.Bool
	peers       sync.Map // active *websocket.Conn
	MaxConns    int64
	admissionMu sync.Mutex
	perIP       map[string]int
	MaxPerIP    int
	ClientIP    func(*http.Request) string
	authSlots   chan struct{}
}

func New(a *auth.Service, sess *sessions.Service, q *matchmaking.Service, m *matches.Service, db *pgxpool.Pool, logger *slog.Logger) *Gateway {
	return &Gateway{Auth: a, Session: sess, Queue: q, Matches: m, DB: db, Logger: logger, MaxConns: 2000, MaxPerIP: 32, perIP: make(map[string]int), authSlots: make(chan struct{}, 32)}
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
	identity      atomic.Pointer[identity] // immutable player/token pair
	remoteIP      string
	challengeID   string // read loop only
	attempts      atomic.Int32
	presenceToken string
	gate          *Gateway
}

type identity struct {
	player uuid.UUID
	token  string
}

// reserve bounds both total and per-source upgraded connections. IPv6 /64
// prefixes share a budget so interface-ID rotation cannot evade admission.
func (g *Gateway) reserve(addr string) bool {
	addr = netpolicy.BudgetKey(addr)
	g.admissionMu.Lock()
	defer g.admissionMu.Unlock()
	if g.closing.Load() || g.active.Load() >= g.MaxConns || g.perIP[addr] >= g.MaxPerIP {
		return false
	}
	if g.perIP == nil {
		g.perIP = make(map[string]int)
	}
	g.perIP[addr]++
	g.active.Add(1)
	return true
}
func (g *Gateway) release(addr string) {
	addr = netpolicy.BudgetKey(addr)
	g.admissionMu.Lock()
	defer g.admissionMu.Unlock()
	g.active.Add(-1)
	if g.perIP[addr] <= 1 {
		delete(g.perIP, addr)
	} else {
		g.perIP[addr]--
	}
}

// Close terminates upgraded sockets, which are not drained by http.Server.Shutdown.
func (g *Gateway) Close() {
	g.closing.Store(true)
	g.peers.Range(func(key, _ any) bool {
		_ = key.(*websocket.Conn).CloseNow()
		return true
	})
}

func (g *Gateway) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	if g.closing.Load() {
		http.Error(w, "server shutting down", http.StatusServiceUnavailable)
		return
	}
	addr := netpolicy.ClientIP(r, nil)
	if g.ClientIP != nil {
		addr = g.ClientIP(r)
	}
	addr = netpolicy.BudgetKey(addr)
	if !g.reserve(addr) {
		http.Error(w, "realtime connection limit reached", http.StatusServiceUnavailable)
		return
	}
	defer g.release(addr)
	conn, err := websocket.Accept(w, r, &websocket.AcceptOptions{CompressionMode: websocket.CompressionDisabled})
	if err != nil {
		return
	}
	conn.SetReadLimit(maxMessageSize)
	g.peers.Store(conn, struct{}{})
	defer g.peers.Delete(conn)
	defer func() { _ = conn.CloseNow() }()
	if g.closing.Load() {
		return
	}
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	p := &peer{conn: conn, gate: g, remoteIP: addr}
	p.presenceToken = uuid.NewString()
	var workers sync.WaitGroup
	defer func() { cancel(); workers.Wait(); p.leavePresence() }()
	workers.Go(func() { p.pulse(ctx, cancel) })
	workers.Go(func() { p.stream(ctx, cancel) })
	authDeadline := time.Now().Add(60 * time.Second)
	windowStarted := time.Now()
	windowRequests := 0
	for {
		readCtx := ctx
		readCancel := func() {}
		if p.identity.Load() == nil {
			readCtx, readCancel = context.WithDeadline(ctx, authDeadline)
		}
		kind, raw, err := conn.Read(readCtx)
		readCancel()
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
		opCtx, opCancel := context.WithTimeout(ctx, 10*time.Second)
		err = p.dispatch(opCtx, msg)
		opCancel()
		if err != nil {
			if ctx.Err() != nil {
				return
			}
			g.Logger.Debug("realtime request rejected")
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
	binding := p.identity.Load()
	if binding == nil {
		return uuid.Nil, sessions.ErrUnauthorized
	}
	verified, err := p.gate.Session.Validate(ctx, binding.token)
	if err != nil || verified != binding.player {
		return uuid.Nil, sessions.ErrUnauthorized
	}
	return binding.player, nil
}

func (p *peer) dispatch(ctx context.Context, msg Envelope) error {
	// Authentication is a one-time transition per socket. A refreshed token
	// is presented on a new connection, as required by the Fabric contract.
	switch msg.Type {
	case "auth.challenge", "auth.verify", "auth.resume":
		if p.identity.Load() != nil {
			return sessions.ErrUnauthorized
		}
		if p.attempts.Add(1) > 10 {
			return errors.New("authentication attempt limit exceeded")
		}
		// A source limit survives reconnects and cannot be charged to a victim's username.
		if p.gate.Presence != nil {
			const limiter = `local n=redis.call('INCR',KEYS[1]); if n==1 then redis.call('PEXPIRE',KEYS[1],60000) end; return n`
			n, err := p.gate.Presence.Eval(ctx, limiter, []string{"rate:ws:auth:" + p.remoteIP}).Int64()
			if err != nil || n > 60 {
				return errors.New("authentication rate limit exceeded")
			}
		}
		if p.gate.authSlots != nil {
			select {
			case p.gate.authSlots <- struct{}{}:
				defer func() { <-p.gate.authSlots }()
			default:
				return errors.New("authentication capacity exhausted")
			}
		}
	}
	switch msg.Type {
	case "ping":
		return p.send(ctx, "pong", msg.RequestID, map[string]any{})
	case "auth.challenge":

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
		p.challengeID = challenge.ID
		return p.send(ctx, "auth.challenge", msg.RequestID, challenge)
	case "auth.verify":
		var v struct {
			ChallengeID string `json:"challengeId"`
		}
		if err := p.readData(msg.Data, &v); err != nil {
			return err
		}
		if p.challengeID == "" || p.challengeID != v.ChallengeID {
			return sessions.ErrUnauthorized
		}
		p.challengeID = ""
		result, err := p.gate.Auth.Verify(ctx, v.ChallengeID)
		if err != nil {
			return err
		}
		p.identity.Store(&identity{player: result.Player.ID, token: result.Session.Token})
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
		p.identity.Store(&identity{player: id, token: v.Token})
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
	rows, err := p.gate.DB.Query(ctx, `SELECT m.id,m.status,m.mode_id,m.game_server_id,m.accept_deadline,p.accepted_at IS NOT NULL
	FROM matches m JOIN match_participants p ON p.match_id=m.id
	WHERE p.player_id=$1 AND m.status IN ('CREATED','AWAITING_ACCEPTANCE','PREPARING','WAITING_FOR_PLAYERS','PLAYING','FINALIZING')
	ORDER BY m.created_at DESC LIMIT 1`, id)
	if err != nil {
		return err
	}
	var match any
	for rows.Next() {
		var matchID uuid.UUID
		var status, mode string
		var server *uuid.UUID
		var deadline *time.Time
		var selfAccepted bool
		if err := rows.Scan(&matchID, &status, &mode, &server, &deadline, &selfAccepted); err != nil {
			rows.Close()
			return err
		}
		match = map[string]any{"matchId": matchID, "status": status, "modeId": mode, "serverId": server, "acceptDeadline": deadline, "selfAccepted": selfAccepted}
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
			if p.identity.Load() != nil {
				checkCtx, checkCancel := context.WithTimeout(ctx, 5*time.Second)
				_, authErr := p.requirePlayer(checkCtx)
				checkCancel()
				if authErr != nil {
					p.failure(ctx, "", "SESSION_EXPIRED", "session no longer valid")
					cancel()
					return
				}
				presenceCtx, presenceCancel := context.WithTimeout(ctx, 5*time.Second)
				presenceErr := p.updatePresence(presenceCtx)
				presenceCancel()
				if presenceErr != nil {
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
	binding := p.identity.Load()
	if binding == nil {
		return nil
	}
	player := binding.player
	return p.gate.Presence.Set(ctx, "presence:"+player.String(), p.presenceToken, 45*time.Second).Err()
}

func (p *peer) leavePresence() {
	if p.gate.Presence == nil {
		return
	}
	binding := p.identity.Load()
	if binding == nil {
		return
	}
	player := binding.player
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
			if p.identity.Load() == nil {
				continue
			}
			authCtx, authCancel := context.WithTimeout(ctx, 5*time.Second)
			id, authErr := p.requirePlayer(authCtx)
			authCancel()
			if authErr != nil {
				p.failure(ctx, "", "SESSION_EXPIRED", "session no longer valid")
				cancel()
				return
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
			if len(batch) > 0 {
				authCtx, authCancel := context.WithTimeout(ctx, 5*time.Second)
				_, authErr := p.requirePlayer(authCtx)
				authCancel()
				if authErr != nil {
					cancel()
					return
				}
			}
			batchCtx, batchCancel := context.WithTimeout(ctx, 5*time.Second)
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
				if err := p.sendWithID(batchCtx, name, "", event.id.String(), map[string]any{"matchId": event.matchID}); err != nil {
					batchCancel()
					cancel()
					return
				}
				cursorTime, cursorID = event.at, event.id
			}
			batchCancel()
		}
	}
}
