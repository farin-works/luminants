package gameservers

import (
	"context"
	"crypto/rand"
	"crypto/sha256"
	"encoding/base64"
	"encoding/json"
	"errors"
	"github.com/farin-works/luminants/backend/internal/matches"
	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
	"strings"
	"time"
)

var ErrUnauthorized = errors.New("invalid server credential")
var ErrInvalidRevocation = errors.New("invalid server revocation request")

// Even a trusted game server can be compromised. Bound the number and size of
// its persisted events independently of HTTP request admission limits.
const maxEventsPerMatch = 128
const maxEventPayloadBytes = 16 << 10

type Service struct {
	db           *pgxpool.Pool
	heartbeatTTL time.Duration
}

func New(db *pgxpool.Pool) *Service { return &Service{db: db, heartbeatTTL: 30 * time.Second} }

// SetHeartbeatTTL must be called before concurrent requests begin, matching
// the timeout used by the match service and offline-server maintenance sweep.
func (s *Service) SetHeartbeatTTL(ttl time.Duration) {
	if ttl > 0 {
		s.heartbeatTTL = ttl
	}
}
func credential() (string, error) {
	var b [32]byte
	if _, e := rand.Read(b[:]); e != nil {
		return "", e
	}
	return base64.RawURLEncoding.EncodeToString(b[:]), nil
}
func hash(token string) []byte { h := sha256.Sum256([]byte(token)); return h[:] }
func (s *Service) Register(ctx context.Context, region, address string, modes []string, capacity int) (uuid.UUID, string, error) {
	if strings.TrimSpace(region) == "" || len(region) > 48 || strings.TrimSpace(address) == "" || len(address) > 256 || len(modes) == 0 || len(modes) > 32 || capacity < 1 || capacity > 128 {
		return uuid.Nil, "", errors.New("invalid server configuration")
	}
	token, e := credential()
	if e != nil {
		return uuid.Nil, "", e
	}
	var id uuid.UUID
	e = s.db.QueryRow(ctx, "INSERT INTO game_servers(credential_hash,region,address,supported_modes,capacity) VALUES($1,$2,$3,$4,$5) RETURNING id", hash(token), region, address, modes, capacity).Scan(&id)
	if e != nil {
		return uuid.Nil, "", e
	}
	return id, token, nil
}
func (s *Service) Authenticate(ctx context.Context, token string) (uuid.UUID, error) {
	b, e := base64.RawURLEncoding.DecodeString(token)
	if e != nil || len(b) != 32 {
		return uuid.Nil, ErrUnauthorized
	}
	var id uuid.UUID
	e = s.db.QueryRow(ctx, "SELECT id FROM game_servers WHERE credential_hash=$1 AND revoked_at IS NULL", hash(token)).Scan(&id)
	if errors.Is(e, pgx.ErrNoRows) {
		return uuid.Nil, ErrUnauthorized
	}
	return id, e
}

// Revoke is for trusted local operator use only. It deliberately has no HTTP
// route; operator identity and reason are required for the durable audit row.
// It locks ONLY the server row, so match callbacks that acquire the match row
// before the server row cannot deadlock with credential revocation.
// Repeated calls are idempotent and do not write duplicate audit entries.
func (s *Service) Revoke(ctx context.Context, server uuid.UUID, operator, reason string) error {
	if server == uuid.Nil || strings.TrimSpace(operator) == "" || len(operator) > 128 || strings.TrimSpace(reason) == "" || len(reason) > 2048 {
		return ErrInvalidRevocation
	}
	ctx, cancel := context.WithTimeout(ctx, 10*time.Second)
	defer cancel()
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer func() {
		cleanup, stop := context.WithTimeout(context.WithoutCancel(ctx), 3*time.Second)
		defer stop()
		_ = tx.Rollback(cleanup)
	}()
	var revokedAt *time.Time
	if err := tx.QueryRow(ctx, "SELECT revoked_at FROM game_servers WHERE id=$1 FOR UPDATE", server).Scan(&revokedAt); err != nil {
		return err
	}
	if revokedAt != nil {
		return tx.Commit(ctx)
	}
	if _, err := tx.Exec(ctx, "UPDATE game_servers SET revoked_at=clock_timestamp(),status='OFFLINE' WHERE id=$1", server); err != nil {
		return err
	}
	if _, err := tx.Exec(ctx, `INSERT INTO admin_audit_log(action,target_type,target_id,details)
	VALUES('SERVER_CREDENTIAL_REVOKED','GAME_SERVER',$1,jsonb_build_object('operator',$2::text,'reason',$3::text))`, server.String(), operator, reason); err != nil {
		return err
	}
	return tx.Commit(ctx)
}

func (s *Service) Heartbeat(ctx context.Context, server uuid.UUID) error {
	tag, e := s.db.Exec(ctx, "UPDATE game_servers SET last_heartbeat=now(),status=CASE WHEN status='DRAINING' THEN status ELSE 'ONLINE' END WHERE id=$1 AND revoked_at IS NULL", server)
	if e != nil {
		return e
	}
	if tag.RowsAffected() != 1 {
		return ErrUnauthorized
	}
	return nil
}
func (s *Service) AddArena(ctx context.Context, server uuid.UUID, mode, name string) (uuid.UUID, error) {
	return s.AddArenaScoped(ctx, server, mode, name, false)
}

// AddArenaScoped creates or returns an existing named slot without changing its
// readiness. Test slots can only be selected by scoped development matches.
func (s *Service) AddArenaScoped(ctx context.Context, server uuid.UUID, mode, name string, test bool) (uuid.UUID, error) {
	if strings.TrimSpace(name) == "" || len(name) > 64 || strings.TrimSpace(mode) == "" || len(mode) > 64 {
		return uuid.Nil, matches.ErrConflict
	}
	var id uuid.UUID
	e := s.db.QueryRow(ctx, `INSERT INTO arenas(server_id,mode_id,name,status,is_test)
	SELECT g.id,$2,$3,'DISABLED',$4 FROM game_servers g WHERE g.id=$1 AND g.revoked_at IS NULL
	AND $2=ANY(g.supported_modes) FOR SHARE OF g
	ON CONFLICT(server_id,mode_id,name) DO UPDATE SET name=EXCLUDED.name
	WHERE arenas.is_test=EXCLUDED.is_test
	RETURNING id`, server, mode, name, test).Scan(&id)
	return id, e
}

// SetArenaReady is the server's explicit proof that a slot has a prepared,
// validated game world. A reserved or occupied slot cannot be re-advertised
// until its reservation is released and cleanup completes.
func (s *Service) SetArenaReady(ctx context.Context, server, arena uuid.UUID, ready bool) error {
	status := "DISABLED"
	if ready {
		status = "AVAILABLE"
	}
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	// The scheduler locks game_servers and arenas in that order. Locking the
	// same rows here prevents readiness racing a just-created reservation:
	// each query uses a fresh READ COMMITTED snapshot after prior locks settle.
	var id uuid.UUID
	if err = tx.QueryRow(ctx, `SELECT id FROM game_servers WHERE id=$1 AND revoked_at IS NULL FOR SHARE`, server).Scan(&id); err != nil {
		if errors.Is(err, pgx.ErrNoRows) {
			return ErrUnauthorized
		}
		return err
	}
	var current string
	err = tx.QueryRow(ctx, `SELECT status FROM arenas WHERE id=$1 AND server_id=$2 FOR UPDATE`, arena, server).Scan(&current)
	if errors.Is(err, pgx.ErrNoRows) {
		return matches.ErrConflict
	}
	if err != nil {
		return err
	}
	if current != "DISABLED" && current != "AVAILABLE" {
		return matches.ErrConflict
	}
	var reserved bool
	if err = tx.QueryRow(ctx, `SELECT EXISTS(SELECT 1 FROM arena_reservations WHERE arena_id=$1 AND released_at IS NULL)`, arena).Scan(&reserved); err != nil {
		return err
	}
	if reserved {
		return matches.ErrConflict
	}
	tag, err := tx.Exec(ctx, "UPDATE arenas SET status=$2 WHERE id=$1", arena, status)
	if err != nil {
		return err
	}
	if tag.RowsAffected() != 1 {
		return matches.ErrConflict
	}
	return tx.Commit(ctx)
}

// Drain prevents new allocations while preserving already assigned matches.
func (s *Service) Drain(ctx context.Context, server uuid.UUID) error {
	tag, err := s.db.Exec(ctx, `UPDATE game_servers SET status='DRAINING' WHERE id=$1 AND revoked_at IS NULL
	AND status IN ('ONLINE','DRAINING')`, server)
	if err != nil {
		return err
	}
	if tag.RowsAffected() != 1 {
		return ErrUnauthorized
	}
	return nil
}

// Resume reactivates a previously drained, persisted server identity without
// issuing new credentials. Existing arena slots must still be confirmed READY
// separately before matchmaking can allocate to them.
func (s *Service) Resume(ctx context.Context, server uuid.UUID) error {
	tag, err := s.db.Exec(ctx, `UPDATE game_servers
	SET status='ONLINE',last_heartbeat=clock_timestamp()
	WHERE id=$1 AND revoked_at IS NULL AND status IN ('OFFLINE','DRAINING','ONLINE')`, server)
	if err != nil {
		return err
	}
	if tag.RowsAffected() != 1 {
		return ErrUnauthorized
	}
	return nil
}

// MatchOpponent scopes the result to the assigned server and actual participants.
func (s *Service) MatchOpponent(ctx context.Context, match, server, player uuid.UUID) pgx.Row {
	return s.db.QueryRow(ctx, `SELECT p.player_id FROM match_participants p
	JOIN matches m ON m.id=p.match_id JOIN game_servers g ON g.id=m.game_server_id AND g.revoked_at IS NULL
	WHERE m.id=$1 AND m.game_server_id=$2 AND p.player_id<>$3
	AND EXISTS(SELECT 1 FROM match_participants WHERE match_id=$1 AND player_id=$3)`, match, server, player)
}

// RecordMatchEvent validates server assignment and serializes events with match transitions.
func (s *Service) RecordMatchEvent(ctx context.Context, match, server, player, eventID uuid.UUID, kind string, data map[string]any) error {
	if eventID == uuid.Nil {
		return matches.ErrConflict
	}
	if kind != "match.player_connected" && kind != "match.round_finished" && kind != "match.player_disconnected" {
		return matches.ErrConflict
	}
	ctx, cancel := context.WithTimeout(ctx, 10*time.Second)
	defer cancel()
	payload, e := json.Marshal(map[string]any{"playerId": player, "data": data})
	if e != nil {
		return e
	}
	if len(payload) > maxEventPayloadBytes {
		return matches.ErrConflict
	}
	tx, e := s.db.Begin(ctx)
	if e != nil {
		return e
	}
	defer func() {
		rollbackCtx, stop := context.WithTimeout(context.WithoutCancel(ctx), 3*time.Second)
		defer stop()
		_ = tx.Rollback(rollbackCtx)
	}()
	var status string
	var assigned *uuid.UUID
	e = tx.QueryRow(ctx, "SELECT status,game_server_id FROM matches WHERE id=$1 FOR UPDATE", match).Scan(&status, &assigned)
	if e != nil {
		return e
	}
	if assigned == nil || *assigned != server {
		return matches.ErrForbidden
	}
	// Match row is already locked; lock the assigned server next. Revoke's
	// server-only UPDATE cannot commit across this authorization boundary.
	var live bool
	e = tx.QueryRow(ctx, `SELECT revoked_at IS NULL AND status IN ('ONLINE','DRAINING')
	AND last_heartbeat>clock_timestamp()-$2*interval '1 second'
	FROM game_servers WHERE id=$1 FOR SHARE`, server, s.heartbeatTTL.Seconds()).Scan(&live)
	if errors.Is(e, pgx.ErrNoRows) {
		return matches.ErrForbidden
	}
	if e != nil {
		return e
	}
	if !live {
		return matches.ErrForbidden
	}
	if kind == "match.player_connected" && player == uuid.Nil {
		return matches.ErrConflict
	}
	if player != uuid.Nil {
		var ok bool
		e = tx.QueryRow(ctx, "SELECT EXISTS(SELECT 1 FROM match_participants WHERE match_id=$1 AND player_id=$2 AND accepted_at IS NOT NULL)", match, player).Scan(&ok)
		if e != nil {
			return e
		}
		if !ok {
			return matches.ErrForbidden
		}
	}
	if kind == "match.player_connected" {
		var admitted bool
		e = tx.QueryRow(ctx, `SELECT EXISTS (
			SELECT 1 FROM match_participants mp
			JOIN players p ON p.id=mp.player_id
			JOIN matches m ON m.id=mp.match_id
			WHERE mp.match_id=$1 AND mp.player_id=$2 AND (
				(m.scope='TEST' AND p.is_synthetic)
				OR (NOT p.is_synthetic AND EXISTS(
				  SELECT 1 FROM match_admissions a WHERE a.match_id=mp.match_id
				    AND a.player_id=mp.player_id AND a.server_id=$3))
			))`, match, player, server).Scan(&admitted)
		if e != nil {
			return e
		}
		if !admitted {
			return matches.ErrForbidden
		}
	}
	var same bool
	e = tx.QueryRow(ctx, "SELECT match_id=$2 AND event_type=$3 AND payload=$4::jsonb FROM match_events WHERE id=$1", eventID, match, kind, payload).Scan(&same)
	if e == nil {
		if !same {
			return matches.ErrConflict
		}
		return tx.Commit(ctx)
	}
	if !errors.Is(e, pgx.ErrNoRows) {
		return e
	}
	if kind == "match.player_connected" {
		if status != "WAITING_FOR_PLAYERS" {
			return matches.ErrConflict
		}
	} else if status != "PLAYING" {
		return matches.ErrConflict
	}
	var emitted int
	e = tx.QueryRow(ctx, `SELECT count(*) FROM match_events WHERE match_id=$1
AND event_type IN ('match.player_connected','match.round_finished','match.player_disconnected')`, match).Scan(&emitted)
	if e != nil {
		return e
	}
	if emitted >= maxEventsPerMatch {
		return matches.ErrConflict
	}
	tag, e := tx.Exec(ctx, "INSERT INTO match_events(id,match_id,event_type,payload) VALUES($1,$2,$3,$4) ON CONFLICT(id) DO NOTHING", eventID, match, kind, payload)
	if e != nil {
		return e
	}
	if tag.RowsAffected() != 1 {
		return matches.ErrConflict
	}
	return tx.Commit(ctx)
}

// AssignmentParticipant identifies the authenticated Minecraft account and
// the platform player. ElyUUID is nil if no Ely.by identity is linked.
type AssignmentParticipant struct {
	PlayerID  uuid.UUID  `json:"playerId"`
	ElyUUID   *uuid.UUID `json:"elyUuid"`
	Nickname  string     `json:"nickname"`
	Synthetic bool       `json:"synthetic"`
	Behavior  *string    `json:"behavior,omitempty"`
}
type Assignment struct {
	MatchID      uuid.UUID               `json:"matchId"`
	ModeID       string                  `json:"modeId"`
	Status       string                  `json:"status"`
	ArenaID      uuid.UUID               `json:"arenaId"`
	ArenaName    string                  `json:"arenaName"`
	BestOf       int                     `json:"bestOf"`
	TestMatch    bool                    `json:"testMatch"`
	Participants []AssignmentParticipant `json:"participants"`
}

// Assignments returns only active reservations owned by the authenticated
// server. One ordered query obtains the assignments and all participants.
func (s *Service) Assignments(ctx context.Context, server uuid.UUID) ([]Assignment, error) {
	rows, e := s.db.Query(ctx, `SELECT m.id,m.mode_id,m.status,a.id,a.name,g.best_of,p.id,i.provider_user_id,p.nickname,p.is_synthetic,b.behavior,m.scope='TEST'
 FROM matches m JOIN game_modes g ON g.id=m.mode_id
 JOIN arena_reservations r ON r.match_id=m.id AND r.released_at IS NULL
 JOIN arenas a ON a.id=r.arena_id AND a.server_id=m.game_server_id
 JOIN match_participants mp ON mp.match_id=m.id
 JOIN players p ON p.id=mp.player_id
	 JOIN game_servers gs ON gs.id=m.game_server_id AND gs.revoked_at IS NULL
 LEFT JOIN LATERAL (SELECT provider_user_id FROM auth_identities WHERE player_id=p.id AND provider='ely.by' ORDER BY created_at,id LIMIT 1) i ON true
 LEFT JOIN dev_test_bots b ON b.player_id=p.id
 WHERE m.game_server_id=$1 AND m.status IN ('AWAITING_ACCEPTANCE','PREPARING','WAITING_FOR_PLAYERS','PLAYING','FINALIZING')
 ORDER BY m.created_at,m.id,p.id`, server)
	if e != nil {
		return nil, e
	}
	defer rows.Close()
	result := []Assignment{}
	for rows.Next() {
		var a Assignment
		var p AssignmentParticipant
		var identity *string
		if e = rows.Scan(&a.MatchID, &a.ModeID, &a.Status, &a.ArenaID, &a.ArenaName, &a.BestOf, &p.PlayerID, &identity, &p.Nickname, &p.Synthetic, &p.Behavior, &a.TestMatch); e != nil {
			return nil, e
		}
		if identity != nil {
			id, e := uuid.Parse(*identity)
			if e != nil {
				return nil, e
			}
			p.ElyUUID = &id
		}
		if len(result) == 0 || result[len(result)-1].MatchID != a.MatchID {
			result = append(result, a)
		}
		result[len(result)-1].Participants = append(result[len(result)-1].Participants, p)
	}
	return result, rows.Err()
}
