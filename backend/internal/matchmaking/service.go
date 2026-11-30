package matchmaking

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"time"

	"github.com/farin-works/luminants/backend/internal/matches"
	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/redis/go-redis/v9"
)

var ErrQueued = errors.New("already queued or pairing")
var ErrIneligible = errors.New("player not eligible")

type Entry struct {
	PlayerID uuid.UUID `json:"playerId"`
	ModeID   string    `json:"modeId"`
	Region   string    `json:"region"`
	SeasonID uuid.UUID `json:"seasonId"`
	Elo      int       `json:"elo"`
	JoinedAt time.Time `json:"joinedAt"`
	Ticket   uuid.UUID `json:"ticket"`
}
type Service struct {
	db              *pgxpool.Pool
	r               *redis.Client
	m               *matches.Service
	ttl             time.Duration
	rematchCooldown time.Duration
}

func New(db *pgxpool.Pool, r *redis.Client, m *matches.Service) *Service {
	return &Service{db: db, r: r, m: m, ttl: 5 * time.Minute, rematchCooldown: time.Minute}
}

// SetQueueTTL configures queue lifetime before the service starts.
func (s *Service) SetQueueTTL(ttl time.Duration) {
	if ttl > 0 {
		s.ttl = ttl
	}
}

// SetRematchCooldown configures the minimum repeat-opponent interval before startup.
// Zero disables the cooldown.
func (s *Service) SetRematchCooldown(d time.Duration) {
	if d >= 0 {
		s.rematchCooldown = d
	}
}

const entries = "luminants:{queue}:entries"
const ordered = "luminants:{queue}:ordered"
const claims = "luminants:{queue}:claims"
const expiry = "luminants:{queue}:expiry"

func keys() []string { return []string{entries, ordered, claims, expiry} }

// Redis TIME is used for leases and expiry across backend instances.
const luaHelpers = `
local t=redis.call('TIME')
local now=tonumber(t[1])*1000+math.floor(tonumber(t[2])/1000)
local function locked(id)
 local old=redis.call('HGET',KEYS[3],id)
 return old and tonumber(string.match(old,'^%d+'))>now
end
local function remove(id)
 redis.call('HDEL',KEYS[1],id)
 redis.call('ZREM',KEYS[2],id)
 redis.call('HDEL',KEYS[3],id)
 redis.call('ZREM',KEYS[4],id)
end
local function expired(id)
 local due=redis.call('ZSCORE',KEYS[4],id)
 return not due or tonumber(due)<=now
end
`

var joinScript = redis.NewScript(luaHelpers + `
local id=ARGV[1]
if locked(id) then return 0 end
if redis.call('HEXISTS',KEYS[1],id)==1 and not expired(id) then return 0 end
remove(id)
redis.call('HSET',KEYS[1],id,ARGV[2])
redis.call('ZADD',KEYS[2],now,id)
redis.call('ZADD',KEYS[4],now+tonumber(ARGV[3]),id)
return 1
`)
var leaveScript = redis.NewScript(luaHelpers + `
if locked(ARGV[1]) then return 0 end
remove(ARGV[1])
return 1
`)
var statusScript = redis.NewScript(luaHelpers + `
local id=ARGV[1]
if expired(id) and not locked(id) then remove(id);return nil end
return redis.call('HGET',KEYS[1],id)
`)
var removeIfScript = redis.NewScript(luaHelpers + `
if redis.call('HGET',KEYS[1],ARGV[1])==ARGV[2] and not locked(ARGV[1]) then remove(ARGV[1]) end
return 1
`)
var pruneScript = redis.NewScript(luaHelpers + `
local ids=redis.call('ZRANGEBYSCORE',KEYS[4],'-inf',now,'LIMIT',0,500)
for _,id in ipairs(ids) do
 if not locked(id) then remove(id) end
end
return #ids
`)

const eligibility = `SELECT s.id,COALESCE(r.elo,$3::integer) FROM players p CROSS JOIN game_modes g CROSS JOIN seasons s LEFT JOIN player_ratings r ON r.player_id=p.id AND r.mode_id=g.id AND r.season_id=s.id WHERE p.id=$1 AND p.account_status='ACTIVE' AND g.id=$2 AND g.enabled AND s.status='ACTIVE' AND NOT EXISTS(SELECT 1 FROM player_sanctions WHERE player_id=p.id AND revoked_at IS NULL AND start_at<=now() AND (end_at IS NULL OR end_at>now())) AND NOT EXISTS(SELECT 1 FROM match_participants mp JOIN matches m ON m.id=mp.match_id WHERE mp.player_id=p.id AND m.status IN ('CREATED','AWAITING_ACCEPTANCE','PREPARING','WAITING_FOR_PLAYERS','PLAYING','FINALIZING'))`

func (s *Service) eligible(ctx context.Context, player uuid.UUID, mode string) (uuid.UUID, int, error) {
	var season uuid.UUID
	var elo int
	e := s.db.QueryRow(ctx, eligibility, player, mode, s.m.InitialElo()).Scan(&season, &elo)
	if errors.Is(e, pgx.ErrNoRows) {
		e = ErrIneligible
	}
	return season, elo, e
}
func (s *Service) Join(ctx context.Context, player uuid.UUID, mode, region string) (Entry, error) {
	v := Entry{PlayerID: player, ModeID: mode, Region: region, JoinedAt: time.Now().UTC(), Ticket: uuid.New()}
	if player == uuid.Nil || mode == "" || region == "" {
		return v, ErrIneligible
	}
	// Clear an already consumed ticket before evaluating a new queue request.
	if prior, e := s.Status(ctx, player); e != nil {
		return v, e
	} else if prior != nil {
		return v, ErrQueued
	}
	var e error
	v.SeasonID, v.Elo, e = s.eligible(ctx, player, mode)
	if e != nil {
		return v, e
	}
	available, e := s.m.Available(ctx, mode, region)
	if e != nil {
		return v, e
	}
	if !available {
		return v, matches.ErrNoArena
	}
	data, e := json.Marshal(v)
	if e != nil {
		return v, e
	}
	n, e := joinScript.Run(ctx, s.r, keys(), player.String(), string(data), s.ttl.Milliseconds()).Int()
	if e != nil {
		return v, e
	}
	if n != 1 {
		return v, ErrQueued
	}
	return v, nil
}
func (s *Service) Leave(ctx context.Context, player uuid.UUID) error {
	n, e := leaveScript.Run(ctx, s.r, keys(), player.String()).Int()
	if e != nil {
		return e
	}
	if n == 0 {
		return ErrQueued
	}
	return nil
}
func (s *Service) valid(ctx context.Context, v Entry) (bool, error) {
	season, _, e := s.eligible(ctx, v.PlayerID, v.ModeID)
	if errors.Is(e, ErrIneligible) {
		return false, nil
	}
	if e != nil {
		return false, e
	}
	if season != v.SeasonID {
		return false, nil
	}
	var consumed bool
	e = s.db.QueryRow(ctx, `SELECT EXISTS(SELECT 1 FROM match_events WHERE event_type='MATCH_QUEUE_TICKETS' AND (payload->>'ticketA'=$1 OR payload->>'ticketB'=$1))`, v.Ticket.String()).Scan(&consumed)
	return !consumed, e
}
func (s *Service) Status(ctx context.Context, player uuid.UUID) (*Entry, error) {
	raw, e := statusScript.Run(ctx, s.r, keys(), player.String()).Text()
	if errors.Is(e, redis.Nil) {
		return nil, nil
	}
	if e != nil {
		return nil, e
	}
	var v Entry
	if e = json.Unmarshal([]byte(raw), &v); e != nil {
		return nil, e
	}
	ok, e := s.valid(ctx, v)
	if e != nil {
		return nil, e
	}
	if !ok {
		if e = removeIfScript.Run(ctx, s.r, keys(), player.String(), raw).Err(); e != nil {
			return nil, e
		}
		return nil, nil
	}
	return &v, nil
}
func compatible(a, b Entry, now time.Time) bool {
	if a.PlayerID == b.PlayerID || a.ModeID != b.ModeID || a.Region != b.Region || a.SeasonID != b.SeasonID {
		return false
	}
	wait := now.Sub(a.JoinedAt)
	if other := now.Sub(b.JoinedAt); other < wait {
		wait = other
	}
	if wait < 0 {
		wait = 0
	}
	spread := 100 + int(wait/(15*time.Second))*50
	if spread > 600 {
		spread = 600
	}
	diff := a.Elo - b.Elo
	if diff < 0 {
		diff = -diff
	}
	return diff <= spread
}

var claimScript = redis.NewScript(luaHelpers + `
for i=1,2 do
 local id=ARGV[i]
 if redis.call('HGET',KEYS[1],id)~=ARGV[i+2] or locked(id) or expired(id) then return '' end
end
local token=tostring(now+60000)..':'..ARGV[5]
for i=1,2 do redis.call('HSET',KEYS[3],ARGV[i],token) end
return token
`)
var completeScript = redis.NewScript(luaHelpers + `
for i=1,2 do
 local id=ARGV[i]
 if redis.call('HGET',KEYS[3],id)==ARGV[3] then
  redis.call('HDEL',KEYS[3],id)
  if ARGV[4]=='1' or expired(id) then remove(id) end
 end
end
return 1
`)

type candidate struct {
	entry Entry
	raw   string
}

func (s *Service) MatchOnce(ctx context.Context) (*matches.Match, error) {
	if e := pruneScript.Run(ctx, s.r, keys()).Err(); e != nil {
		return nil, e
	}
	// Group compatible entries by season/mode/region, retaining oldest-first order.
	// Snapshot size is bounded by the number of players currently queued.
	ids, e := s.r.ZRange(ctx, ordered, 0, -1).Result()
	if e != nil {
		return nil, e
	}
	candidates := map[string][]candidate{}
	now := time.Now()
	for start := 0; start < len(ids); start += 200 {
		end := min(start+200, len(ids))
		batch := ids[start:end]
		values, e := s.r.HMGet(ctx, entries, batch...).Result()
		if e != nil {
			return nil, e
		}
		for i, value := range values {
			raw, ok := value.(string)
			if !ok {
				continue
			}
			var a Entry
			if e = json.Unmarshal([]byte(raw), &a); e != nil {
				return nil, e
			}
			valid, e := s.valid(ctx, a)
			if e != nil {
				return nil, e
			}
			if !valid {
				if e = removeIfScript.Run(ctx, s.r, keys(), batch[i], raw).Err(); e != nil {
					return nil, e
				}
				continue
			}
			group := fmt.Sprintf("%s/%q/%q", a.SeasonID, a.ModeID, a.Region)
			for _, b := range candidates[group] {
				if !compatible(b.entry, a, now) {
					continue
				}
				recent, e := s.m.RecentOpponent(ctx, a.ModeID, a.Region, b.entry.PlayerID, a.PlayerID, s.rematchCooldown)
				if e != nil {
					return nil, e
				}
				if recent {
					continue
				}
				token, e := claimScript.Run(ctx, s.r, keys(), b.entry.PlayerID.String(), a.PlayerID.String(), b.raw, raw, uuid.NewString()).Text()
				if e != nil {
					return nil, e
				}
				if token == "" {
					continue
				}
				attemptCtx, stop := context.WithTimeout(ctx, 10*time.Second)
				m, e := s.m.CreateQueued(attemptCtx, a.ModeID, a.SeasonID, b.entry.PlayerID, a.PlayerID, a.Region, b.entry.Ticket, a.Ticket, s.rematchCooldown)
				stop()
				done := "0"
				if e == nil {
					done = "1"
				}
				cleanupCtx, cancel := context.WithTimeout(context.WithoutCancel(ctx), 5*time.Second)
				ce := completeScript.Run(cleanupCtx, s.r, keys(), b.entry.PlayerID.String(), a.PlayerID.String(), token, done).Err()
				cancel()
				if ce != nil {
					return nil, errors.Join(e, ce)
				}
				if errors.Is(e, matches.ErrNoArena) || errors.Is(e, matches.ErrConflict) || errors.Is(e, matches.ErrForbidden) || errors.Is(e, pgx.ErrNoRows) {
					continue
				}
				if e != nil {
					return nil, e
				}
				return &m, nil
			}
			candidates[group] = append(candidates[group], candidate{a, raw})
		}
	}
	return nil, nil
}
