-- name: GetPlayerRating :one
SELECT * FROM player_ratings WHERE player_id=$1 AND mode_id=$2 AND season_id=$3;

-- name: EnsurePlayerRating :exec
INSERT INTO player_ratings(player_id, mode_id, season_id, elo) VALUES ($1,$2,$3,$4) ON CONFLICT DO NOTHING;

-- name: ListModes :many
SELECT * FROM game_modes WHERE enabled ORDER BY id;

-- name: GetActiveSeason :one
SELECT * FROM seasons WHERE status='ACTIVE';

-- name: ListLeaderboard :many
SELECT row_number() OVER (ORDER BY r.elo DESC,r.player_id) AS rank, r.player_id,p.nickname,r.elo,r.matches_played,r.wins,r.losses
FROM player_ratings r JOIN players p ON p.id=r.player_id
WHERE r.mode_id=$1 AND r.season_id=$2 AND r.matches_played>=10 AND p.account_status='ACTIVE'
ORDER BY r.elo DESC,r.player_id LIMIT $3 OFFSET $4;

-- name: GetRatingView :one
SELECT COALESCE(r.elo,sqlc.arg(initial_elo)::int)::int AS elo, COALESCE(r.matches_played,0)::int AS matches_played,
       COALESCE(r.wins,0)::int AS wins, COALESCE(r.losses,0)::int AS losses,
       CASE WHEN r.matches_played>=10 AND target.account_status='ACTIVE' THEN (
           SELECT count(*)+1 FROM player_ratings p JOIN players u ON u.id=p.player_id
           WHERE p.mode_id=r.mode_id AND p.season_id=r.season_id AND p.matches_played>=10
             AND u.account_status='ACTIVE' AND (p.elo>r.elo OR (p.elo=r.elo AND p.player_id<r.player_id))
       ) ELSE 0 END::bigint AS rank
FROM players target CROSS JOIN game_modes gm CROSS JOIN seasons s
LEFT JOIN player_ratings r ON r.player_id=target.id AND r.mode_id=gm.id AND r.season_id=s.id
WHERE target.id=sqlc.arg(player_id) AND gm.id=sqlc.arg(mode_id) AND s.id=sqlc.arg(season_id);

-- name: LockMatchRatingContext :one
SELECT m.mode_id,m.season_id,g.k_factor FROM matches m JOIN game_modes g ON g.id=m.mode_id WHERE m.id=$1 FOR UPDATE OF m;

-- name: CountRatingTransactions :one
SELECT count(*) FROM rating_transactions WHERE match_id=$1;

-- name: ListMatchRatingParticipants :many
SELECT player_id FROM match_participants WHERE match_id=$1 ORDER BY player_id FOR UPDATE;

-- name: LockPlayerRating :one
SELECT elo FROM player_ratings WHERE player_id=$1 AND mode_id=$2 AND season_id=$3 FOR UPDATE;

-- name: UpdatePlayerRating :execrows
UPDATE player_ratings SET elo=sqlc.arg(elo),matches_played=matches_played+1,wins=wins+sqlc.arg(win),losses=losses+sqlc.arg(loss),updated_at=now()
WHERE player_id=sqlc.arg(player_id) AND mode_id=sqlc.arg(mode_id) AND season_id=sqlc.arg(season_id);

-- name: UpdateParticipantRating :execrows
UPDATE match_participants SET result=sqlc.arg(result),elo_before=sqlc.arg(elo_before),elo_after=sqlc.arg(elo_after)
WHERE match_id=sqlc.arg(match_id) AND player_id=sqlc.arg(player_id);

-- name: InsertRatingTransaction :exec
INSERT INTO rating_transactions(match_id,player_id,mode_id,season_id,elo_before,elo_after,delta)
VALUES($1,$2,$3,$4,$5,$6,$7);
