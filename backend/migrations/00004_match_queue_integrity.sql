-- +goose Up
-- PostgreSQL, rather than an expiring Redis lease or an unindexed JSON scan,
-- is authoritative for whether a queue ticket has already formed a match.
CREATE TABLE consumed_queue_tickets (
    ticket uuid PRIMARY KEY,
    match_id uuid NOT NULL REFERENCES matches(id)
);
CREATE INDEX consumed_queue_tickets_match_idx ON consumed_queue_tickets(match_id);

-- Preserve the single-use guarantee for tickets created before this migration.
-- An already-duplicated historical ticket will stop the migration so operators
-- can investigate the affected matches before enabling the new invariant.
INSERT INTO consumed_queue_tickets(ticket, match_id)
SELECT (e.payload->>'ticketA')::uuid, e.match_id
FROM match_events e WHERE e.event_type='MATCH_QUEUE_TICKETS'
UNION ALL
SELECT (e.payload->>'ticketB')::uuid, e.match_id
FROM match_events e WHERE e.event_type='MATCH_QUEUE_TICKETS';

-- Durable match replay reads order by (created_at,id) across participants.
CREATE INDEX match_events_replay_cursor_idx ON match_events(created_at,id,match_id)
WHERE event_type<>'MATCH_QUEUE_TICKETS';

-- +goose Down
DROP INDEX match_events_replay_cursor_idx;
DROP TABLE consumed_queue_tickets;
