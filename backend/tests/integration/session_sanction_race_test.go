package integration_test

import (
	"context"
	"errors"
	"testing"
	"time"

	"github.com/farin-works/luminants/backend/internal/sessions"
	"github.com/google/uuid"
)

// Sanctions lock the player, revoke sessions, and commit together. A concurrent
// session creation/rotation must wait for that lock before checking sanctions.
// Otherwise the FK check can wait for an operator transaction while a stale
// statement snapshot creates a live session after the revocation committed.
func TestSessionOperationsSerializeWithSanctions(t *testing.T) {
	for _, operation := range []string{"issue", "refresh", "reproof"} {
		t.Run(operation, func(t *testing.T) {
			db := database(t)
			ctx := t.Context()
			var player uuid.UUID
			must(t, db.QueryRow(ctx, "INSERT INTO players(nickname) VALUES('sanction-race') RETURNING id").Scan(&player))
			ely := uuid.New()
			_, err := db.Exec(ctx, "INSERT INTO auth_identities(player_id,provider,provider_user_id) VALUES($1,'ely.by',$2)", player, ely.String())
			must(t, err)
			svc := sessions.NewService(db, 15*time.Minute, 24*time.Hour)
			old, err := svc.Issue(ctx, player)
			must(t, err)

			operatorTx, err := db.Begin(ctx)
			must(t, err)
			defer func() { _ = operatorTx.Rollback(context.WithoutCancel(ctx)) }()
			var locked uuid.UUID
			must(t, operatorTx.QueryRow(ctx, "SELECT id FROM players WHERE id=$1 FOR UPDATE", player).Scan(&locked))
			var sanction uuid.UUID
			must(t, operatorTx.QueryRow(ctx, "INSERT INTO player_sanctions(player_id,type,reason) VALUES($1,'SUSPEND','concurrency regression') RETURNING id", player).Scan(&sanction))

			result := make(chan error, 1)
			go func() {
				var callErr error
				switch operation {
				case "issue":
					_, callErr = svc.Issue(ctx, player)
				case "refresh":
					_, callErr = svc.Refresh(ctx, old.Token)
				case "reproof":
					_, callErr = svc.Reproof(ctx, old.Token, ely)
				}
				result <- callErr
			}()

			// Ensure the concurrent operation is actually blocked by the player
			// lock before committing the sanction. This exercises the race rather
			// than a merely sequential after-the-fact authorization check.
			deadline := time.Now().Add(4 * time.Second)
			for {
				var blocked bool
				must(t, db.QueryRow(ctx, `SELECT EXISTS(SELECT 1 FROM pg_stat_activity
					WHERE pid <> pg_backend_pid() AND datname = current_database()
					AND usename = current_user AND wait_event_type = 'Lock'
					AND (query LIKE '%auth_sessions%' OR query LIKE '%FOR SHARE%'))`).Scan(&blocked))
				if blocked {
					break
				}
				select {
				case early := <-result:
					t.Fatalf("operation bypassed operator's player lock: %v", early)
				default:
				}
				if time.Now().After(deadline) {
					t.Fatal("session operation did not reach player lock")
				}
				time.Sleep(10 * time.Millisecond)
			}
			_, err = operatorTx.Exec(ctx, "UPDATE auth_sessions SET revoked_at=now() WHERE player_id=$1 AND revoked_at IS NULL", player)
			must(t, err)
			must(t, operatorTx.Commit(ctx))

			select {
			case callErr := <-result:
				if !errors.Is(callErr, sessions.ErrUnauthorized) {
					t.Fatalf("session escaped sanction: %v", callErr)
				}
			case <-time.After(5 * time.Second):
				t.Fatal("session operation deadlocked with sanction")
			}
			_, err = db.Exec(ctx, "UPDATE player_sanctions SET revoked_at=now() WHERE id=$1", sanction)
			must(t, err)
			var active int
			must(t, db.QueryRow(ctx, "SELECT count(*) FROM auth_sessions WHERE player_id=$1 AND revoked_at IS NULL", player).Scan(&active))
			if active != 0 {
				t.Fatalf("%d session(s) survived after sanction was lifted", active)
			}
		})
	}
}
