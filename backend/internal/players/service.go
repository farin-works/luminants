package players

import (
	"context"
	"errors"
	"strings"
	"time"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
)

var ErrInactive = errors.New("player account inactive")
var ErrCountry = errors.New("invalid country code")

type Player struct {
	ID            uuid.UUID `json:"id"`
	Nickname      string    `json:"nickname"`
	CountryCode   *string   `json:"country_code"`
	AccountStatus string    `json:"account_status"`
	LastSeenAt    time.Time `json:"last_seen_at"`
}
type Sanction struct {
	ID      uuid.UUID  `json:"id"`
	Type    string     `json:"type"`
	Reason  string     `json:"reason"`
	StartAt time.Time  `json:"start_at"`
	EndAt   *time.Time `json:"end_at"`
}
type Service struct{ db *pgxpool.Pool }

func NewService(db *pgxpool.Pool) *Service { return &Service{db} }

const columns = "id,nickname,country_code,account_status,last_seen_at"

func scan(row pgx.Row) (p Player, err error) {
	err = row.Scan(&p.ID, &p.Nickname, &p.CountryCode, &p.AccountStatus, &p.LastSeenAt)
	return
}
func (s *Service) Get(ctx context.Context, id uuid.UUID) (Player, error) {
	return scan(s.db.QueryRow(ctx, "SELECT "+columns+" FROM players WHERE id=$1", id))
}

// ResolveElyIdentity serializes creation per provider identity, never links by nickname.
func (s *Service) ResolveElyIdentity(ctx context.Context, providerID uuid.UUID, nickname string) (Player, error) {
	tx, err := s.db.Begin(ctx)
	if err != nil {
		return Player{}, err
	}
	defer func() {
		cleanup, cancel := context.WithTimeout(context.WithoutCancel(ctx), 2*time.Second)
		defer cancel()
		_ = tx.Rollback(cleanup)
	}()
	if _, err = tx.Exec(ctx, "SELECT pg_advisory_xact_lock(hashtextextended($1,0))", "ely.by:"+providerID.String()); err != nil {
		return Player{}, err
	}
	var id uuid.UUID
	err = tx.QueryRow(ctx, "SELECT player_id FROM auth_identities WHERE provider='ely.by' AND provider_user_id=$1", providerID.String()).Scan(&id)
	if errors.Is(err, pgx.ErrNoRows) {
		if err = tx.QueryRow(ctx, "INSERT INTO players(nickname) VALUES($1) RETURNING id", nickname).Scan(&id); err != nil {
			return Player{}, err
		}
		if _, err = tx.Exec(ctx, "INSERT INTO auth_identities(player_id,provider,provider_user_id) VALUES($1,'ely.by',$2)", id, providerID.String()); err != nil {
			return Player{}, err
		}
	} else if err != nil {
		return Player{}, err
	}
	p, err := scan(tx.QueryRow(ctx, "UPDATE players SET nickname=$2,last_seen_at=now(),updated_at=now() WHERE id=$1 AND account_status='ACTIVE' RETURNING "+columns, id, nickname))
	if errors.Is(err, pgx.ErrNoRows) {
		return Player{}, ErrInactive
	}
	if err != nil {
		return Player{}, err
	}
	if err = tx.Commit(ctx); err != nil {
		return Player{}, err
	}
	return p, nil
}
func (s *Service) SetCountry(ctx context.Context, id uuid.UUID, country string) (Player, error) {
	country = strings.ToUpper(strings.TrimSpace(country))
	if country != "" && (len(country) != 2 || country[0] < 'A' || country[0] > 'Z' || country[1] < 'A' || country[1] > 'Z') {
		return Player{}, ErrCountry
	}
	return scan(s.db.QueryRow(ctx, "UPDATE players SET country_code=NULLIF($2,''),updated_at=now() WHERE id=$1 RETURNING "+columns, id, country))
}
func (s *Service) ActiveSanctions(ctx context.Context, id uuid.UUID) ([]Sanction, error) {
	rows, err := s.db.Query(ctx, "SELECT id,type,reason,start_at,end_at FROM player_sanctions WHERE player_id=$1 AND revoked_at IS NULL AND start_at<=now() AND (end_at IS NULL OR end_at>now()) ORDER BY start_at,id", id)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	out := []Sanction{}
	for rows.Next() {
		var v Sanction
		if err = rows.Scan(&v.ID, &v.Type, &v.Reason, &v.StartAt, &v.EndAt); err != nil {
			return nil, err
		}
		out = append(out, v)
	}
	return out, rows.Err()
}
