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
)

var ErrUnauthorized = errors.New("invalid server credential")

type Service struct{ db *pgxpool.Pool }

func New(db *pgxpool.Pool) *Service { return &Service{db} }
func credential() (string, error) {
	var b [32]byte
	if _, e := rand.Read(b[:]); e != nil {
		return "", e
	}
	return base64.RawURLEncoding.EncodeToString(b[:]), nil
}
func hash(token string) []byte { h := sha256.Sum256([]byte(token)); return h[:] }
func (s *Service) Register(ctx context.Context, region, address string, modes []string, capacity int) (uuid.UUID, string, error) {
	if strings.TrimSpace(region) == "" || strings.TrimSpace(address) == "" || len(modes) == 0 || capacity < 1 {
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
	e = s.db.QueryRow(ctx, "SELECT id FROM game_servers WHERE credential_hash=$1", hash(token)).Scan(&id)
	if errors.Is(e, pgx.ErrNoRows) {
		return uuid.Nil, ErrUnauthorized
	}
	return id, e
}
func (s *Service) Heartbeat(ctx context.Context, server uuid.UUID) error {
	tag, e := s.db.Exec(ctx, "UPDATE game_servers SET last_heartbeat=now(),status=CASE WHEN status='DRAINING' THEN status ELSE 'ONLINE' END WHERE id=$1", server)
	if e != nil {
		return e
	}
	if tag.RowsAffected() != 1 {
		return ErrUnauthorized
	}
	return nil
}
func (s *Service) AddArena(ctx context.Context, server uuid.UUID, mode, name string) (uuid.UUID, error) {
	var id uuid.UUID
	e := s.db.QueryRow(ctx, "INSERT INTO arenas(server_id,mode_id,name) SELECT id,$2,$3 FROM game_servers WHERE id=$1 AND $2=ANY(supported_modes) RETURNING id", server, mode, name).Scan(&id)
	return id, e
}

// MatchOpponent scopes the result to the assigned server and actual participants.
func (s *Service) MatchOpponent(ctx context.Context, match, server, player uuid.UUID) pgx.Row {
	return s.db.QueryRow(ctx, `SELECT p.player_id FROM match_participants p JOIN matches m ON m.id=p.match_id WHERE m.id=$1 AND m.game_server_id=$2 AND p.player_id<>$3 AND EXISTS(SELECT 1 FROM match_participants WHERE match_id=$1 AND player_id=$3)`, match, server, player)
}

// RecordMatchEvent validates server assignment and serializes events with match transitions.
func (s *Service) RecordMatchEvent(ctx context.Context, match, server, player, eventID uuid.UUID, kind string, data map[string]any) error {
	if eventID == uuid.Nil {
		return matches.ErrConflict
	}
	if kind != "match.player_connected" && kind != "match.round_finished" && kind != "match.player_disconnected" {
		return matches.ErrConflict
	}
	tx, e := s.db.Begin(ctx)
	if e != nil {
		return e
	}
	defer tx.Rollback(context.WithoutCancel(ctx))
	var status string
	var assigned *uuid.UUID
	e = tx.QueryRow(ctx, "SELECT status,game_server_id FROM matches WHERE id=$1 FOR UPDATE", match).Scan(&status, &assigned)
	if e != nil {
		return e
	}
	if assigned == nil || *assigned != server {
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
	payload, e := json.Marshal(map[string]any{"playerId": player, "data": data})
	if e != nil {
		return e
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
	PlayerID uuid.UUID  `json:"playerId"`
	ElyUUID  *uuid.UUID `json:"elyUuid"`
	Nickname string     `json:"nickname"`
}
type Assignment struct {
	MatchID      uuid.UUID               `json:"matchId"`
	ModeID       string                  `json:"modeId"`
	Status       string                  `json:"status"`
	ArenaID      uuid.UUID               `json:"arenaId"`
	ArenaName    string                  `json:"arenaName"`
	BestOf       int                     `json:"bestOf"`
	Participants []AssignmentParticipant `json:"participants"`
}

// Assignments returns only active reservations owned by the authenticated
// server. One ordered query obtains the assignments and all participants.
func (s *Service) Assignments(ctx context.Context, server uuid.UUID) ([]Assignment, error) {
	rows, e := s.db.Query(ctx, `SELECT m.id,m.mode_id,m.status,a.id,a.name,g.best_of,p.id,i.provider_user_id,p.nickname
 FROM matches m JOIN game_modes g ON g.id=m.mode_id
 JOIN arena_reservations r ON r.match_id=m.id AND r.released_at IS NULL
 JOIN arenas a ON a.id=r.arena_id AND a.server_id=m.game_server_id
 JOIN match_participants mp ON mp.match_id=m.id
 JOIN players p ON p.id=mp.player_id
 LEFT JOIN LATERAL (SELECT provider_user_id FROM auth_identities WHERE player_id=p.id AND provider='ely.by' ORDER BY created_at,id LIMIT 1) i ON true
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
		if e = rows.Scan(&a.MatchID, &a.ModeID, &a.Status, &a.ArenaID, &a.ArenaName, &a.BestOf, &p.PlayerID, &identity, &p.Nickname); e != nil {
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
