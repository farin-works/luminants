package integration_test

import (
	"os"
	"strings"
	"testing"
)

func TestMigrationRollback(t *testing.T) {
	// database() creates a private schema and applies the initial migration.
	db := database(t)
	ctx := t.Context()
	read := func(name string) (string, string) {
		t.Helper()
		file, err := os.ReadFile("../../migrations/" + name)
		must(t, err)
		up, down, ok := strings.Cut(string(file), "-- +goose Down")
		if !ok {
			t.Fatalf("missing down section: %s", name)
		}
		return up, down
	}
	for _, name := range []string{"00002_integrity.sql", "00004_match_queue_integrity.sql", "00005_server_credential_revocation.sql", "00006_arena_readiness.sql", "00007_test_match_scope.sql", "00008_admission_receipts.sql"} {
		up, _ := read(name)
		_, err := db.Exec(ctx, up)
		must(t, err)
	}
	for _, name := range []string{"00008_admission_receipts.sql", "00007_test_match_scope.sql", "00006_arena_readiness.sql", "00005_server_credential_revocation.sql", "00004_match_queue_integrity.sql", "00002_integrity.sql", "00003_session_proof.sql", "00001_initial.sql"} {
		_, down := read(name)
		_, err := db.Exec(ctx, down)
		must(t, err)
	}
	var remaining int
	must(t, db.QueryRow(ctx, `SELECT count(*) FROM information_schema.tables WHERE table_schema=current_schema() AND table_name='players'`).Scan(&remaining))
	if remaining != 0 {
		t.Fatal("initial migration did not drop players table")
	}
}
