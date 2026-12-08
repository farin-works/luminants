package matchmaking

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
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
const playerGroups = "luminants:{queue}:player-groups"
const groupSchedule = "luminants:{queue}:group-schedule"
const groupCursors = "luminants:{queue}:group-cursors"
const groupSequence = "luminants:{queue}:group-sequence"
const queueWindow = 128
const matchAttemptBudget = 8

func keys() []string {
	return []string{entries, ordered, claims, expiry, playerGroups, groupSchedule, groupCursors, groupSequence}
}

func groupKey(v Entry) string {
	// JSON keeps the fields unambiguous, even when a region contains a separator.
	data, _ := json.Marshal([3]string{v.SeasonID.String(), v.ModeID, v.Region})
	h := sha256.Sum256(data)
	return "luminants:{queue}:group:" + hex.EncodeToString(h[:])
}

// Redis TIME is used for leases and expiry across backend instances.
const luaHelpers = `
local t=redis.call('TIME')
local now=tonumber(t[1])*1000+math.floor(tonumber(t[2])/1000)
local function locked(id)
 local old=redis.call('HGET',KEYS[3],id)
 return old and tonumber(string.match(old,'^%d+'))>now
end
local function remove(id)
	local group=redis.call('HGET',KEYS[5],id)
	if group then
	 redis.call('ZREM',group,id)
	 if redis.call('ZCARD',group)==0 then
	  redis.call('ZREM',KEYS[6],group)
	  redis.call('HDEL',KEYS[7],group)
	 end
	 redis.call('HDEL',KEYS[5],id)
	end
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
redis.call('HSET',KEYS[5],id,ARGV[4])
redis.call('ZADD',ARGV[4],now,id)
redis.call('ZADD',KEYS[6],'NX',0,ARGV[4])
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
var removeMissingScript = redis.NewScript(luaHelpers + `
if redis.call('HEXISTS',KEYS[1],ARGV[1])==0 and not locked(ARGV[1]) then remove(ARGV[1]) end
return 1
`)
var pruneScript = redis.NewScript(luaHelpers + `
local ids=redis.call('ZRANGEBYSCORE',KEYS[4],'-inf',now,'LIMIT',0,500)
for _,id in ipairs(ids) do
 if not locked(id) then remove(id) end
end
return #ids
`)

const eligibility = `SELECT s.id,COALESCE(r.elo,$3::integer) FROM players p CROSS JOIN game_modes g CROSS JOIN seasons s LEFT JOIN player_ratings r ON r.player_id=p.id AND r.mode_id=g.id AND r.season_id=s.id WHERE p.id=$1 AND p.account_status='ACTIVE' AND p.is_synthetic=false AND g.id=$2 AND g.enabled AND s.status='ACTIVE' AND s.starts_at<=now() AND (s.ends_at IS NULL OR s.ends_at>now()) AND NOT EXISTS(SELECT 1 FROM player_sanctions WHERE player_id=p.id AND revoked_at IS NULL AND start_at<=now() AND (end_at IS NULL OR end_at>now())) AND NOT EXISTS(SELECT 1 FROM match_participants mp JOIN matches m ON m.id=mp.match_id WHERE mp.player_id=p.id AND m.status IN ('CREATED','AWAITING_ACCEPTANCE','PREPARING','WAITING_FOR_PLAYERS','PLAYING','FINALIZING'))`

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
	if player == uuid.Nil || mode == "" || len(mode) > 64 || region == "" || len(region) > 64 {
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
	n, e := joinScript.Run(ctx, s.r, keys(), player.String(), string(data), s.ttl.Milliseconds(), groupKey(v)).Int()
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
	e = s.db.QueryRow(ctx, `SELECT EXISTS(SELECT 1 FROM consumed_queue_tickets WHERE ticket=$1)`, v.Ticket).Scan(&consumed)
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

// Schedule groups oldest-unchecked-first. Each invocation reads at most one
// bounded, overlapping window in one season/mode/region group. This lets a
// sparsely populated mode match even among thousands of unrelated tickets.
var scanGroupScript = redis.NewScript(luaHelpers + `
local first=redis.call('ZRANGE',KEYS[6],0,0)
if #first==0 then return {} end
local group=first[1]
local count=redis.call('ZCARD',group)
if count==0 then
 redis.call('ZREM',KEYS[6],group)
 redis.call('HDEL',KEYS[7],group)
 return {}
end
-- Redis TIME is millisecond-granular; use a monotonic sequence for fair ties.
redis.call('ZADD',KEYS[6],redis.call('INCR',KEYS[8]),group)
local window=tonumber(ARGV[1])
local offset=(tonumber(redis.call('HGET',KEYS[7],group)) or 0)%count
local ids=redis.call('ZRANGE',group,offset,offset+window-1)
if #ids<window then
 local rest=redis.call('ZRANGE',group,0,window-#ids-1)
 for _,id in ipairs(rest) do
  if #ids>=count then break end
  table.insert(ids,id)
 end
end
redis.call('HSET',KEYS[7],group,(offset+math.max(1,math.floor(window/2)))%count)
return ids
`)

type candidate struct {
	entry Entry
	raw   string
}

func orderedPair(a, b uuid.UUID) [2]uuid.UUID {
	if a.String() > b.String() {
		a, b = b, a
	}
	return [2]uuid.UUID{a, b}
}

// Fetch recent opponents once per bounded group window. CreateQueued also
// rechecks the cooldown under its player locks before committing a match.
func (s *Service) recentPairs(ctx context.Context, group []candidate) (map[[2]uuid.UUID]bool, error) {
	blocked := make(map[[2]uuid.UUID]bool)
	if s.rematchCooldown <= 0 || len(group) < 2 {
		return blocked, nil
	}
	ids := make([]uuid.UUID, 0, len(group))
	for _, c := range group {
		ids = append(ids, c.entry.PlayerID)
	}
	rows, err := s.db.Query(ctx, `SELECT a.player_id,b.player_id FROM matches m
JOIN game_servers g ON g.id=m.game_server_id
JOIN match_participants a ON a.match_id=m.id
JOIN match_participants b ON b.match_id=m.id AND a.player_id<b.player_id
WHERE m.mode_id=$1 AND g.region=$2 AND m.status='FINISHED'
AND m.finished_at>clock_timestamp()-$3*interval '1 second'
AND a.player_id=ANY($4::uuid[]) AND b.player_id=ANY($4::uuid[])`,
		group[0].entry.ModeID, group[0].entry.Region, s.rematchCooldown.Seconds(), ids)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	for rows.Next() {
		var a, b uuid.UUID
		if err := rows.Scan(&a, &b); err != nil {
			return nil, err
		}
		blocked[orderedPair(a, b)] = true
	}
	return blocked, rows.Err()
}

func (s *Service) MatchOnce(ctx context.Context) (*matches.Match, error) {
	if e := pruneScript.Run(ctx, s.r, keys()).Err(); e != nil {
		return nil, e
	}
	ids, e := scanGroupScript.Run(ctx, s.r, keys(), queueWindow).StringSlice()
	if e != nil {
		return nil, e
	}
	if len(ids) == 0 {
		return nil, nil
	}
	values, e := s.r.HMGet(ctx, entries, ids...).Result()
	if e != nil {
		return nil, e
	}
	candidates := make([]candidate, 0, len(ids))
	for i, value := range values {
		raw, ok := value.(string)
		if !ok {
			if e := removeMissingScript.Run(ctx, s.r, keys(), ids[i]).Err(); e != nil {
				return nil, e
			}
			continue
		}
		var a Entry
		if e := json.Unmarshal([]byte(raw), &a); e != nil {
			return nil, e
		}
		valid, e := s.valid(ctx, a)
		if e != nil {
			return nil, e
		}
		if !valid {
			if e := removeIfScript.Run(ctx, s.r, keys(), ids[i], raw).Err(); e != nil {
				return nil, e
			}
			continue
		}
		candidates = append(candidates, candidate{a, raw})
	}
	blocked, e := s.recentPairs(ctx, candidates)
	if e != nil {
		return nil, e
	}
	if len(candidates) > 1 {
		available, e := s.m.Available(ctx, candidates[0].entry.ModeID, candidates[0].entry.Region)
		if e != nil {
			return nil, e
		}
		if !available {
			return nil, nil
		}
	}
	now := time.Now()
	attempts := 0
	for i, a := range candidates {
		for j := 0; j < i; j++ {
			b := candidates[j]
			if !compatible(b.entry, a.entry, now) || blocked[orderedPair(b.entry.PlayerID, a.entry.PlayerID)] {
				continue
			}
			token, err := claimScript.Run(ctx, s.r, keys(), b.entry.PlayerID.String(), a.entry.PlayerID.String(), b.raw, a.raw, uuid.NewString()).Text()
			if err != nil {
				return nil, err
			}
			if token == "" {
				continue
			}
			attempts++
			attemptCtx, stop := context.WithTimeout(ctx, 10*time.Second)
			m, err := s.m.CreateQueued(attemptCtx, a.entry.ModeID, a.entry.SeasonID, b.entry.PlayerID, a.entry.PlayerID, a.entry.Region, b.entry.Ticket, a.entry.Ticket, s.rematchCooldown)
			stop()
			done := "0"
			if err == nil {
				done = "1"
			}
			cleanupCtx, cancel := context.WithTimeout(context.WithoutCancel(ctx), 5*time.Second)
			cleanupErr := completeScript.Run(cleanupCtx, s.r, keys(), b.entry.PlayerID.String(), a.entry.PlayerID.String(), token, done).Err()
			cancel()
			if cleanupErr != nil {
				return nil, errors.Join(err, cleanupErr)
			}
			if errors.Is(err, matches.ErrNoArena) || errors.Is(err, matches.ErrConflict) || errors.Is(err, matches.ErrForbidden) || errors.Is(err, pgx.ErrNoRows) {
				if attempts >= matchAttemptBudget {
					return nil, nil
				}
				continue
			}
			if err != nil {
				return nil, err
			}
			return &m, nil
		}
	}
	return nil, nil
}
