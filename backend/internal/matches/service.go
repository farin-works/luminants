package matches

import (
	"context"
	"errors"
	"github.com/farin-works/luminants/backend/internal/ratings"
	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgconn"
	"github.com/jackc/pgx/v5/pgxpool"
	"time"
)

var ErrConflict = errors.New("match state conflict")
var ErrForbidden = errors.New("match access denied")
var ErrNoArena = errors.New("no available arena")

type Service struct {
	db                                       *pgxpool.Pool
	acceptTimeout, joinTimeout, heartbeatTTL time.Duration
	ratingPolicy                             ratings.Policy
}

func New(db *pgxpool.Pool) *Service {
	return &Service{db: db, acceptTimeout: 15 * time.Second, joinTimeout: 30 * time.Second, heartbeatTTL: 30 * time.Second, ratingPolicy: ratings.Policy{InitialElo: 1000, HighK: 24, HighThreshold: 2000}}
}

type Match struct {
	ID             uuid.UUID  `json:"id"`
	ModeID         string     `json:"modeId"`
	SeasonID       uuid.UUID  `json:"seasonId"`
	Status         string     `json:"status"`
	ServerID       *uuid.UUID `json:"serverId,omitempty"`
	WinnerID       *uuid.UUID `json:"winnerId,omitempty"`
	FinishReason   *string    `json:"finishReason,omitempty"`
	AcceptDeadline *time.Time `json:"acceptDeadline,omitempty"`
	CreatedAt      time.Time  `json:"createdAt"`
	Scope          string     `json:"scope"`
}

const fields = "m.id,m.mode_id,m.season_id,m.status,m.game_server_id,m.winner_id,m.finish_reason,m.accept_deadline,m.created_at,m.scope"

func scan(row pgx.Row) (m Match, err error) {
	err = row.Scan(&m.ID, &m.ModeID, &m.SeasonID, &m.Status, &m.ServerID, &m.WinnerID, &m.FinishReason, &m.AcceptDeadline, &m.CreatedAt, &m.Scope)
	return
}
func (s *Service) transact(ctx context.Context, fn func(pgx.Tx) error) error {
	ctx, cancel := context.WithTimeout(ctx, 15*time.Second)
	defer cancel()
	tx, e := s.db.Begin(ctx)
	if e != nil {
		return e
	}
	defer func() {
		rollbackCtx, stop := context.WithTimeout(context.WithoutCancel(ctx), 3*time.Second)
		defer stop()
		_ = tx.Rollback(rollbackCtx)
	}()
	if e = fn(tx); e != nil {
		return e
	}
	return tx.Commit(ctx)
}
func event(ctx context.Context, tx pgx.Tx, id uuid.UUID, kind string) error {
	_, e := tx.Exec(ctx, "INSERT INTO match_events(match_id,event_type) VALUES($1,$2)", id, kind)
	if e != nil {
		return e
	}
	_, e = tx.Exec(ctx, "INSERT INTO outbox_events(event_type,payload) VALUES($2,jsonb_build_object('matchId',$1::uuid))", id, kind)
	return e
}
func (s *Service) Create(ctx context.Context, mode string, season, a, b uuid.UUID, region string) (Match, error) {
	return s.create(ctx, mode, season, a, b, region, uuid.Nil, uuid.Nil, 0, "RANKED")
}

// CreateTest follows the same authoritative assignment/acceptance pipeline as
// rated matches but reserves only dedicated test arenas and skips Elo.
// Caller must be a trusted, locally authenticated development service.
func (s *Service) CreateTest(ctx context.Context, mode string, season, real, synthetic uuid.UUID, region string) (Match, error) {
	return s.create(ctx, mode, season, real, synthetic, region, uuid.Nil, uuid.Nil, 0, "TEST")
}

// CreateQueued durably consumes queue tickets in the same transaction as match creation.
func (s *Service) CreateQueued(ctx context.Context, mode string, season, a, b uuid.UUID, region string, ticketA, ticketB uuid.UUID, cooldown ...time.Duration) (Match, error) {
	if ticketA == uuid.Nil || ticketB == uuid.Nil || ticketA == ticketB {
		return Match{}, ErrConflict
	}
	var wait time.Duration
	if len(cooldown) > 0 {
		wait = cooldown[0]
	}
	return s.create(ctx, mode, season, a, b, region, ticketA, ticketB, wait, "RANKED")
}
func (s *Service) create(ctx context.Context, mode string, season, a, b uuid.UUID, region string, ticketA, ticketB uuid.UUID, cooldown time.Duration, scope string) (m Match, e error) {
	if a == b || a == uuid.Nil || b == uuid.Nil {
		return m, ErrConflict
	}
	if scope != "RANKED" && scope != "TEST" {
		return m, ErrConflict
	}
	e = s.transact(ctx, func(tx pgx.Tx) error {
		// Stable player locks serialize all match creation across queues and processes.
		rows, e := tx.Query(ctx, "SELECT id,is_synthetic FROM players WHERE id IN ($1,$2) AND account_status='ACTIVE' ORDER BY id FOR UPDATE", a, b)
		if e != nil {
			return e
		}
		count := 0
		syntheticCount := 0
		for rows.Next() {
			var id uuid.UUID
			var synthetic bool
			if e = rows.Scan(&id, &synthetic); e != nil {
				rows.Close()
				return e
			}
			count++
			if synthetic {
				syntheticCount++
			}
		}
		e = rows.Err()
		rows.Close()
		if e != nil {
			return e
		}
		if count != 2 || (scope == "RANKED" && syntheticCount != 0) || (scope == "TEST" && syntheticCount != 1) {
			return ErrForbidden
		}
		if scope == "TEST" {
			var valid bool
			e = tx.QueryRow(ctx, `SELECT EXISTS(SELECT 1 FROM dev_test_bots
				WHERE player_id=$1 AND mode_id=$2 AND region=$3 AND expires_at>now())`, b, mode, region).Scan(&valid)
			if e != nil {
				return e
			}
			if !valid {
				return ErrForbidden
			}
		}
		if ticketA != uuid.Nil {
			var used bool
			e = tx.QueryRow(ctx, `SELECT EXISTS(SELECT 1 FROM consumed_queue_tickets WHERE ticket IN ($1,$2))`, ticketA, ticketB).Scan(&used)
			if e != nil {
				return e
			}
			if used {
				return ErrConflict
			}
		}
		var busy bool
		e = tx.QueryRow(ctx, `SELECT EXISTS(SELECT 1 FROM match_participants p JOIN matches m ON m.id=p.match_id WHERE p.player_id IN ($1,$2) AND m.status IN ('CREATED','AWAITING_ACCEPTANCE','PREPARING','WAITING_FOR_PLAYERS','PLAYING','FINALIZING')) OR EXISTS(SELECT 1 FROM player_sanctions WHERE player_id IN ($1,$2) AND revoked_at IS NULL AND start_at<=now() AND (end_at IS NULL OR end_at>now()))`, a, b).Scan(&busy)
		if e != nil {
			return e
		}
		if busy {
			return ErrConflict
		}
		if cooldown > 0 {
			recent, e := recentOpponent(ctx, tx, mode, region, a, b, cooldown)
			if e != nil {
				return e
			}
			if recent {
				return ErrConflict
			}
		}
		var id uuid.UUID
		e = tx.QueryRow(ctx, `INSERT INTO matches(mode_id,season_id,status,accept_deadline,scope) SELECT g.id,s.id,'AWAITING_ACCEPTANCE',now()+$3*interval '1 second',$4 FROM game_modes g CROSS JOIN seasons s WHERE g.id=$1 AND g.enabled AND s.id=$2 AND s.status='ACTIVE' AND s.starts_at<=now() AND (s.ends_at IS NULL OR s.ends_at>now()) RETURNING id`, mode, season, s.acceptTimeout.Seconds(), scope).Scan(&id)
		if e != nil {
			return e
		}
		_, e = tx.Exec(ctx, "INSERT INTO match_participants(match_id,player_id) VALUES($1,$2),($1,$3)", id, a, b)
		if e != nil {
			return e
		}
		var arena, server uuid.UUID
		e = tx.QueryRow(ctx, `SELECT a.id,g.id FROM arenas a JOIN game_servers g ON g.id=a.server_id WHERE a.mode_id=$1 AND a.status='AVAILABLE' AND a.is_test=$4 AND g.revoked_at IS NULL AND g.status='ONLINE' AND g.last_heartbeat>now()-$3*interval '1 second' AND g.region=$2 AND $1=ANY(g.supported_modes) AND (SELECT count(*) FROM arena_reservations r JOIN arenas ar ON ar.id=r.arena_id WHERE ar.server_id=g.id AND r.released_at IS NULL)<g.capacity ORDER BY g.id,a.id LIMIT 1 FOR UPDATE OF g,a SKIP LOCKED`, mode, region, s.heartbeatTTL.Seconds(), scope == "TEST").Scan(&arena, &server)
		if errors.Is(e, pgx.ErrNoRows) {
			return ErrNoArena
		}
		if e != nil {
			return e
		}
		var capacityOK bool
		e = tx.QueryRow(ctx, `SELECT (SELECT count(*) FROM arena_reservations r JOIN arenas a ON a.id=r.arena_id WHERE a.server_id=g.id AND r.released_at IS NULL)<g.capacity FROM game_servers g WHERE g.id=$1`, server).Scan(&capacityOK)
		if e != nil {
			return e
		}
		if !capacityOK {
			return ErrNoArena
		}
		_, e = tx.Exec(ctx, "INSERT INTO arena_reservations(match_id,arena_id,expires_at) VALUES($1,$2,now()+$3*interval '1 second')", id, arena, (s.acceptTimeout + s.joinTimeout).Seconds())
		if e != nil {
			return e
		}
		_, e = tx.Exec(ctx, "UPDATE arenas SET status='RESERVED' WHERE id=$1", arena)
		if e != nil {
			return e
		}
		_, e = tx.Exec(ctx, "UPDATE matches SET game_server_id=$2 WHERE id=$1", id, server)
		if e != nil {
			return e
		}
		m, e = scan(tx.QueryRow(ctx, "SELECT "+fields+" FROM matches m WHERE id=$1", id))
		if e != nil {
			return e
		}
		if ticketA != uuid.Nil {
			_, e = tx.Exec(ctx, "INSERT INTO consumed_queue_tickets(ticket,match_id) VALUES($1,$3),($2,$3)", ticketA, ticketB, id)
			if e != nil {
				return e
			}
			_, e = tx.Exec(ctx, `INSERT INTO match_events(match_id,event_type,payload) VALUES($1,'MATCH_QUEUE_TICKETS',jsonb_build_object('ticketA',$2::text,'ticketB',$3::text))`, id, ticketA.String(), ticketB.String())
			if e != nil {
				return e
			}
		}
		return event(ctx, tx, id, "MATCH_CREATED")
	})
	if e != nil {
		var pgErr *pgconn.PgError
		if errors.As(e, &pgErr) && pgErr.Code == "23505" && pgErr.ConstraintName == "consumed_queue_tickets_pkey" {
			return Match{}, ErrConflict
		}
		return Match{}, e
	}
	return
}
func lock(ctx context.Context, tx pgx.Tx, id uuid.UUID) (Match, error) {
	return scan(tx.QueryRow(ctx, "SELECT "+fields+" FROM matches m WHERE id=$1 FOR UPDATE", id))
}
func participant(ctx context.Context, tx pgx.Tx, id, player uuid.UUID) error {
	var ok bool
	e := tx.QueryRow(ctx, "SELECT EXISTS(SELECT 1 FROM match_participants WHERE match_id=$1 AND player_id=$2)", id, player).Scan(&ok)
	if e != nil {
		return e
	}
	if !ok {
		return ErrForbidden
	}
	return nil
}

// DRAINING servers can finish their already assigned matches; stale, offline,
// or revoked servers cannot create authoritative gameplay transitions. Every
// match callback first locks the match row and then takes a shared server row
// lock so credential revocation cannot race its authorization decision.
func (s *Service) liveServer(ctx context.Context, tx pgx.Tx, server uuid.UUID) error {
	var live bool
	err := tx.QueryRow(ctx, `SELECT revoked_at IS NULL AND status IN ('ONLINE','DRAINING')
	AND last_heartbeat>clock_timestamp()-$2*interval '1 second'
	FROM game_servers WHERE id=$1 FOR SHARE`, server, s.heartbeatTTL.Seconds()).Scan(&live)
	if errors.Is(err, pgx.ErrNoRows) {
		return ErrForbidden
	}
	if err != nil {
		return err
	}
	if !live {
		return ErrForbidden
	}
	return nil
}
func release(ctx context.Context, tx pgx.Tx, id uuid.UUID) error {
	// The server must unload/reset and revalidate before marking the slot ready.
	_, e := tx.Exec(ctx, `WITH released AS (UPDATE arena_reservations SET released_at=now() WHERE match_id=$1 AND released_at IS NULL RETURNING arena_id) UPDATE arenas SET status='DISABLED' WHERE id IN (SELECT arena_id FROM released) AND status IN ('RESERVED','OCCUPIED')`, id)
	return e
}
func (s *Service) Accept(ctx context.Context, id, player uuid.UUID) error {
	return s.transact(ctx, func(tx pgx.Tx) error {
		m, e := lock(ctx, tx, id)
		if e != nil {
			return e
		}
		if e = participant(ctx, tx, id, player); e != nil {
			return e
		}
		if m.Status == "WAITING_FOR_PLAYERS" {
			return nil
		}
		if m.Status != "AWAITING_ACCEPTANCE" || m.AcceptDeadline == nil || !time.Now().Before(*m.AcceptDeadline) {
			return ErrConflict
		}
		_, e = tx.Exec(ctx, "UPDATE match_participants SET accepted_at=COALESCE(accepted_at,now()) WHERE match_id=$1 AND player_id=$2", id, player)
		if e != nil {
			return e
		}
		var n int
		e = tx.QueryRow(ctx, "SELECT count(*) FROM match_participants WHERE match_id=$1 AND accepted_at IS NOT NULL", id).Scan(&n)
		if e != nil {
			return e
		}
		if n != 2 {
			return nil
		}
		if _, e = tx.Exec(ctx, "UPDATE arena_reservations SET expires_at=now()+$2*interval '1 second' WHERE match_id=$1 AND released_at IS NULL", id, s.joinTimeout.Seconds()); e != nil {
			return e
		}
		_, e = tx.Exec(ctx, "UPDATE matches SET status='WAITING_FOR_PLAYERS' WHERE id=$1", id)
		if e != nil {
			return e
		}
		return event(ctx, tx, id, "MATCH_READY")
	})
}
func cancel(ctx context.Context, tx pgx.Tx, id uuid.UUID, reason string) error {
	_, e := tx.Exec(ctx, "UPDATE matches SET status='CANCELLED',finish_reason=$2,finished_at=now() WHERE id=$1", id, reason)
	if e != nil {
		return e
	}
	if _, e = tx.Exec(ctx, "UPDATE match_participants SET result='CANCELLED' WHERE match_id=$1", id); e != nil {
		return e
	}
	if e = release(ctx, tx, id); e != nil {
		return e
	}
	return event(ctx, tx, id, "MATCH_CANCELLED")
}
func (s *Service) Decline(ctx context.Context, id, player uuid.UUID) error {
	return s.transact(ctx, func(tx pgx.Tx) error {
		m, e := lock(ctx, tx, id)
		if e != nil {
			return e
		}
		if e = participant(ctx, tx, id, player); e != nil {
			return e
		}
		if m.Status != "AWAITING_ACCEPTANCE" {
			return ErrConflict
		}
		return cancel(ctx, tx, id, "MATCH_CANCELLED")
	})
}
func (s *Service) Start(ctx context.Context, id, server uuid.UUID) error {
	return s.transact(ctx, func(tx pgx.Tx) error {
		m, e := lock(ctx, tx, id)
		if e != nil {
			return e
		}
		if m.ServerID == nil || *m.ServerID != server {
			return ErrForbidden
		}
		if e = s.liveServer(ctx, tx, server); e != nil {
			return e
		}
		if m.Status == "PLAYING" {
			return nil
		}
		if m.Status != "WAITING_FOR_PLAYERS" {
			return ErrConflict
		}
		var connected int
		e = tx.QueryRow(ctx, `SELECT count(*) FROM match_participants p WHERE p.match_id=$1 AND p.accepted_at IS NOT NULL AND EXISTS(SELECT 1 FROM match_events e WHERE e.match_id=p.match_id AND e.event_type='match.player_connected' AND e.payload->>'playerId'=p.player_id::text)`, id).Scan(&connected)
		if e != nil {
			return e
		}
		if connected != 2 {
			return ErrConflict
		}
		tag, e := tx.Exec(ctx, `UPDATE arenas SET status='OCCUPIED' WHERE id=(SELECT arena_id FROM arena_reservations WHERE match_id=$1 AND released_at IS NULL AND expires_at>now()) AND status='RESERVED'`, id)
		if e != nil {
			return e
		}
		if tag.RowsAffected() != 1 {
			return ErrConflict
		}
		_, e = tx.Exec(ctx, "UPDATE matches SET status='PLAYING',started_at=now() WHERE id=$1", id)
		if e != nil {
			return e
		}
		return event(ctx, tx, id, "MATCH_STARTED")
	})
}
func validReason(reason string) bool {
	return reason == "NORMAL" || reason == "PLAYER_DISCONNECTED" || reason == "PLAYER_KICKED" || reason == "PLAYER_FORFEITED"
}
func (s *Service) Finish(ctx context.Context, id, server, winner uuid.UUID, reason string) error {
	return s.transact(ctx, func(tx pgx.Tx) error {
		m, e := lock(ctx, tx, id)
		if e != nil {
			return e
		}
		if m.ServerID == nil || *m.ServerID != server {
			return ErrForbidden
		}
		if e = s.liveServer(ctx, tx, server); e != nil {
			return e
		}
		if !validReason(reason) {
			return ErrConflict
		}
		if m.Status == "FINISHED" {
			if m.WinnerID != nil && *m.WinnerID == winner && m.FinishReason != nil && *m.FinishReason == reason {
				return nil
			}
			return ErrConflict
		}
		if m.Status != "PLAYING" {
			return ErrConflict
		}
		if e = participant(ctx, tx, id, winner); e != nil {
			return e
		}
		policy := s.ratingPolicy
		var modeK int
		if e = tx.QueryRow(ctx, "SELECT k_factor FROM game_modes WHERE id=$1", m.ModeID).Scan(&modeK); e != nil {
			return e
		}
		// A mode's explicit K takes priority. The seeded default K=32 may
		// be overridden by RATING_DEFAULT_K without rewriting mode rows.
		if modeK != 32 || policy.DefaultK <= 0 {
			policy.DefaultK = modeK
		}
		if m.Scope == "RANKED" {
			if e = ratings.ApplyResult(ctx, tx, id, winner, policy); e != nil {
				return e
			}
		} else {
			if _, e = tx.Exec(ctx, "UPDATE match_participants SET result=CASE WHEN player_id=$2 THEN 'WIN' ELSE 'LOSS' END WHERE match_id=$1", id, winner); e != nil {
				return e
			}
		}
		if reason != "NORMAL" {
			if _, e = tx.Exec(ctx, "UPDATE match_participants SET result=CASE WHEN player_id=$2 THEN 'TECHNICAL_WIN' ELSE 'TECHNICAL_LOSS' END WHERE match_id=$1", id, winner); e != nil {
				return e
			}
		}
		_, e = tx.Exec(ctx, "UPDATE matches SET status='FINISHED',winner_id=$2,finish_reason=$3,finished_at=now() WHERE id=$1", id, winner, reason)
		if e != nil {
			return e
		}
		if e = release(ctx, tx, id); e != nil {
			return e
		}
		return event(ctx, tx, id, "MATCH_FINISHED")
	})
}
func (s *Service) Get(ctx context.Context, id, player uuid.UUID) (Match, error) {
	return scan(s.db.QueryRow(ctx, "SELECT "+fields+" FROM matches m JOIN match_participants p ON p.match_id=m.id WHERE m.id=$1 AND p.player_id=$2", id, player))
}
func (s *Service) History(ctx context.Context, player uuid.UUID, limit int) ([]Match, error) {
	if limit < 1 || limit > 100 {
		limit = 50
	}
	rows, e := s.db.Query(ctx, "SELECT "+fields+" FROM matches m JOIN match_participants p ON p.match_id=m.id WHERE p.player_id=$1 AND m.scope='RANKED' ORDER BY m.created_at DESC,m.id DESC LIMIT $2", player, limit)
	if e != nil {
		return nil, e
	}
	defer rows.Close()
	result := []Match{}
	for rows.Next() {
		m, e := scan(rows)
		if e != nil {
			return nil, e
		}
		result = append(result, m)
	}
	return result, rows.Err()
}
func (s *Service) Expire(ctx context.Context) error {
	return s.transact(ctx, func(tx pgx.Tx) error {
		rows, e := tx.Query(ctx, `SELECT m.id FROM matches m WHERE (m.status='AWAITING_ACCEPTANCE' AND m.accept_deadline<=now()) OR (m.status='WAITING_FOR_PLAYERS' AND EXISTS(SELECT 1 FROM arena_reservations r WHERE r.match_id=m.id AND r.expires_at<=now() AND r.released_at IS NULL)) ORDER BY m.id LIMIT 100 FOR UPDATE SKIP LOCKED`)
		if e != nil {
			return e
		}
		var ids []uuid.UUID
		for rows.Next() {
			var id uuid.UUID
			if e = rows.Scan(&id); e != nil {
				rows.Close()
				return e
			}
			ids = append(ids, id)
		}
		e = rows.Err()
		rows.Close()
		if e != nil {
			return e
		}
		for _, id := range ids {
			if e = cancel(ctx, tx, id, "MATCH_CANCELLED"); e != nil {
				return e
			}
		}
		return nil
	})
}

// Fail records an infrastructure failure without changing Elo.
func (s *Service) Fail(ctx context.Context, id, server uuid.UUID) error {
	return s.transact(ctx, func(tx pgx.Tx) error {
		m, e := lock(ctx, tx, id)
		if e != nil {
			return e
		}
		if m.ServerID == nil || *m.ServerID != server {
			return ErrForbidden
		}
		if e = s.liveServer(ctx, tx, server); e != nil {
			return e
		}
		if m.Status == "TECHNICAL_FAILURE" {
			return nil
		}
		if m.Status != "WAITING_FOR_PLAYERS" && m.Status != "PLAYING" && m.Status != "PREPARING" {
			return ErrConflict
		}
		return fail(ctx, tx, id)
	})
}
func fail(ctx context.Context, tx pgx.Tx, id uuid.UUID) error {
	_, e := tx.Exec(ctx, "UPDATE matches SET status='TECHNICAL_FAILURE',finish_reason='SERVER_FAILURE',finished_at=now() WHERE id=$1", id)
	if e != nil {
		return e
	}
	_, e = tx.Exec(ctx, "UPDATE match_participants SET result='CANCELLED' WHERE match_id=$1", id)
	if e != nil {
		return e
	}
	if e = release(ctx, tx, id); e != nil {
		return e
	}
	return event(ctx, tx, id, "MATCH_TECHNICAL_FAILURE")
}

// SetTimeouts configures policy before the service is used concurrently.
func (s *Service) SetTimeouts(accept, join, heartbeat time.Duration) {
	if accept > 0 {
		s.acceptTimeout = accept
	}
	if join > 0 {
		s.joinTimeout = join
	}
	if heartbeat > 0 {
		s.heartbeatTTL = heartbeat
	}
}

// Available checks whether a match can currently reserve an arena in this region.
func (s *Service) Available(ctx context.Context, mode, region string) (bool, error) {
	var available bool
	e := s.db.QueryRow(ctx, `SELECT EXISTS(SELECT 1 FROM arenas a JOIN game_servers g ON g.id=a.server_id WHERE a.mode_id=$1 AND a.status='AVAILABLE' AND a.is_test=false AND g.revoked_at IS NULL AND g.status='ONLINE' AND g.last_heartbeat>now()-$3*interval '1 second' AND g.region=$2 AND $1=ANY(g.supported_modes) AND (SELECT count(*) FROM arena_reservations r JOIN arenas ar ON ar.id=r.arena_id WHERE ar.server_id=g.id AND r.released_at IS NULL)<g.capacity)`, mode, region, s.heartbeatTTL.Seconds()).Scan(&available)
	return available, e
}

// SetRatingPolicy configures the high-rating adjustment before concurrent use.
func (s *Service) SetRatingPolicy(highK, threshold int) {
	if highK > 0 {
		s.ratingPolicy.HighK = highK
	}
	if threshold > 0 {
		s.ratingPolicy.HighThreshold = threshold
	}
}
func (s *Service) SetInitialElo(elo int) {
	if elo > 0 {
		s.ratingPolicy.InitialElo = elo
	}
}

func (s *Service) SetDefaultK(k int) {
	if k > 0 {
		s.ratingPolicy.DefaultK = k
	}
}
func (s *Service) InitialElo() int { return s.ratingPolicy.InitialElo }

// RecentOpponent checks completed matches in the same mode and server region.
func (s *Service) RecentOpponent(ctx context.Context, mode, region string, a, b uuid.UUID, cooldown time.Duration) (bool, error) {
	return recentOpponent(ctx, s.db, mode, region, a, b, cooldown)
}

type rowQuerier interface {
	QueryRow(context.Context, string, ...any) pgx.Row
}

func recentOpponent(ctx context.Context, q rowQuerier, mode, region string, a, b uuid.UUID, cooldown time.Duration) (bool, error) {
	if cooldown <= 0 {
		return false, nil
	}
	var recent bool
	e := q.QueryRow(ctx, `SELECT EXISTS(SELECT 1 FROM matches m JOIN game_servers g ON g.id=m.game_server_id JOIN match_participants a ON a.match_id=m.id AND a.player_id=$3 JOIN match_participants b ON b.match_id=m.id AND b.player_id=$4 WHERE m.mode_id=$1 AND g.region=$2 AND m.status='FINISHED' AND m.finished_at>clock_timestamp()-$5*interval '1 second')`, mode, region, a, b, cooldown.Seconds()).Scan(&recent)
	return recent, e
}

// FailIfServerOffline rechecks a maintenance candidate under both row locks.
// A recovered heartbeat or already terminal match makes the operation a no-op.
func (s *Service) FailIfServerOffline(ctx context.Context, id, server uuid.UUID, staleTTL time.Duration) error {
	if staleTTL <= 0 {
		return ErrConflict
	}
	return s.transact(ctx, func(tx pgx.Tx) error {
		m, e := lock(ctx, tx, id)
		if e != nil {
			return e
		}
		if m.ServerID == nil || *m.ServerID != server {
			return ErrForbidden
		}
		switch m.Status {
		case "AWAITING_ACCEPTANCE", "PREPARING", "WAITING_FOR_PLAYERS", "PLAYING":
		default:
			return nil
		}
		// Lock first, then evaluate against the latest committed row and actual
		// database time, including time spent waiting for a concurrent heartbeat.
		var lockedServer uuid.UUID
		if e = tx.QueryRow(ctx, "SELECT id FROM game_servers WHERE id=$1 FOR UPDATE", server).Scan(&lockedServer); e != nil {
			return e
		}
		var offline bool
		e = tx.QueryRow(ctx, `SELECT revoked_at IS NOT NULL OR status='OFFLINE' OR last_heartbeat IS NULL OR last_heartbeat<=clock_timestamp()-$2*interval '1 second' FROM game_servers WHERE id=$1`, server, staleTTL.Seconds()).Scan(&offline)
		if e != nil {
			return e
		}
		if !offline {
			return nil
		}
		return fail(ctx, tx, id)
	})
}
