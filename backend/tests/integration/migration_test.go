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
	_, initialDown := read("00001_initial.sql")
	up, integrityDown := read("00002_integrity.sql")
	_, err := db.Exec(ctx, up)
	must(t, err)
	_, err = db.Exec(ctx, integrityDown)
	must(t, err)
	_, err = db.Exec(ctx, initialDown)
	must(t, err)
	var remaining int
	must(t, db.QueryRow(ctx, `SELECT count(*) FROM information_schema.tables WHERE table_schema=current_schema() AND table_name='players'`).Scan(&remaining))
	if remaining != 0 {
		t.Fatal("initial migration did not drop players table")
	}
}
