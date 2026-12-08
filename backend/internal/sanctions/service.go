package sanctions

import (
	"context"
	"errors"
	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
	"strings"
	"time"
)

type Service struct{ db *pgxpool.Pool }

func New(db *pgxpool.Pool) *Service { return &Service{db} }
func (s *Service) Active(ctx context.Context, player uuid.UUID) (bool, error) {
	var active bool
	e := s.db.QueryRow(ctx, "SELECT EXISTS(SELECT 1 FROM player_sanctions WHERE player_id=$1 AND revoked_at IS NULL AND start_at<=now() AND (end_at IS NULL OR end_at>now()))", player).Scan(&active)
	return active, e
}

var ErrInvalid = errors.New("invalid sanction")

// Apply blocks a player and revokes every active session in the same transaction.
// A nil until denotes an indefinite sanction.
func (s *Service) Apply(ctx context.Context, player uuid.UUID, kind, reason string, until *time.Time) (uuid.UUID, error) {
	if player == uuid.Nil || strings.TrimSpace(kind) == "" || len(kind) > 64 || len(reason) > 2048 || (until != nil && !until.After(time.Now())) {
		return uuid.Nil, ErrInvalid
	}
	ctx, cancel := context.WithTimeout(ctx, 10*time.Second)
	defer cancel()
	tx, e := s.db.Begin(ctx)
	if e != nil {
		return uuid.Nil, e
	}
	defer func() {
		rollbackCtx, stop := context.WithTimeout(context.WithoutCancel(ctx), 3*time.Second)
		defer stop()
		_ = tx.Rollback(rollbackCtx)
	}()
	var locked uuid.UUID
	if e = tx.QueryRow(ctx, "SELECT id FROM players WHERE id=$1 FOR UPDATE", player).Scan(&locked); e != nil {
		return uuid.Nil, e
	}
	var id uuid.UUID
	if e = tx.QueryRow(ctx, "INSERT INTO player_sanctions(player_id,type,reason,end_at) VALUES($1,$2,$3,$4) RETURNING id", player, kind, reason, until).Scan(&id); e != nil {
		return uuid.Nil, e
	}
	if _, e = tx.Exec(ctx, "UPDATE auth_sessions SET revoked_at=now() WHERE player_id=$1 AND revoked_at IS NULL", player); e != nil {
		return uuid.Nil, e
	}
	if _, e = tx.Exec(ctx, "INSERT INTO admin_audit_log(action,target_type,target_id,details) VALUES('SANCTION_APPLY','PLAYER',$1,jsonb_build_object('sanctionId',$2::uuid,'type',$3::text))", player.String(), id, kind); e != nil {
		return uuid.Nil, e
	}
	if e = tx.Commit(ctx); e != nil {
		return uuid.Nil, e
	}
	return id, nil
}

// Revoke removes a sanction without reactivating previously revoked sessions.
func (s *Service) Revoke(ctx context.Context, id uuid.UUID) error {
	ctx, cancel := context.WithTimeout(ctx, 10*time.Second)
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
	var player uuid.UUID
	e = tx.QueryRow(ctx, "UPDATE player_sanctions SET revoked_at=now() WHERE id=$1 AND revoked_at IS NULL RETURNING player_id", id).Scan(&player)
	if errors.Is(e, pgx.ErrNoRows) {
		var exists bool
		if e = tx.QueryRow(ctx, "SELECT EXISTS(SELECT 1 FROM player_sanctions WHERE id=$1 AND revoked_at IS NOT NULL)", id).Scan(&exists); e != nil {
			return e
		}
		if !exists {
			return pgx.ErrNoRows
		}
		return tx.Commit(ctx)
	}
	if e != nil {
		return e
	}
	if _, e = tx.Exec(ctx, "INSERT INTO admin_audit_log(action,target_type,target_id,details) VALUES('SANCTION_REVOKE','PLAYER',$1,jsonb_build_object('sanctionId',$2::uuid))", player.String(), id); e != nil {
		return e
	}
	return tx.Commit(ctx)
}
