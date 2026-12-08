package config

import (
	"net/url"
	"strings"
	"testing"
	"time"
)

func TestLoadPolicy(t *testing.T) {
	t.Setenv("DATABASE_URL", "postgres://localhost/test")
	t.Setenv("APP_ENV", "test")
	t.Setenv("ELYBY_SESSION_URL", "http://localhost:12345")
	t.Setenv("SESSION_TTL", "5m")
	t.Setenv("RATING_DEFAULT_ELO", "1200")
	t.Setenv("RATING_DEFAULT_K", "40")
	t.Setenv("RATING_HIGH_ELO_K", "20")
	t.Setenv("RATING_HIGH_ELO_THRESHOLD", "2100")
	t.Setenv("LUMINANT_TOP_LIMIT", "10")
	t.Setenv("MATCH_QUEUE_TTL", "8m")
	t.Setenv("MATCH_REMATCH_COOLDOWN", "0s")
	c, err := Load()
	if err != nil {
		t.Fatal(err)
	}
	if c.SessionTTL != 5*time.Minute || c.QueueTTL != 8*time.Minute || c.RematchCooldown != 0 || c.DefaultElo != 1200 || c.RatingDefaultK != 40 || c.RatingHighEloK != 20 || c.RatingHighThreshold != 2100 || c.TopLimit != 10 {
		t.Fatal("policy not loaded")
	}
	t.Setenv("LUMINANT_TOP_LIMIT", "1001")
	if _, err = Load(); err == nil {
		t.Fatal("invalid top limit accepted")
	}
	t.Setenv("LUMINANT_TOP_LIMIT", "10")
	t.Setenv("MATCH_QUEUE_TTL", "-2m")
	if _, err = Load(); err == nil {
		t.Fatal("negative queue TTL accepted")
	}
}

func TestProductionConfig(t *testing.T) {
	t.Setenv("DATABASE_URL", "postgres://localhost/test")
	t.Setenv("APP_ENV", "production")
	t.Setenv("SERVER_API_KEY", "")
	t.Setenv("ELYBY_SESSION_URL", "https://authserver.ely.by")
	if _, err := Load(); err == nil {
		t.Fatal("missing server key accepted")
	}
	t.Setenv("SERVER_API_KEY", "synthetic-test-key-0123456789-ABCDEFG")
	t.Setenv("DATABASE_URL", "postgres://test:"+url.QueryEscape("synthetic-test-db-0123456789-ABCDEFG")+"@localhost/test?sslmode=verify-full")
	t.Setenv("REDIS_URL", "rediss://:synthetic-test-redis-0123456789-ABCDEFG@localhost:6379/0")
	t.Setenv("ELYBY_SESSION_URL", "http://localhost")
	if _, err := Load(); err == nil {
		t.Fatal("insecure Ely.by URL accepted")
	}
	t.Setenv("ELYBY_SESSION_URL", "https://")
	if _, err := Load(); err == nil {
		t.Fatal("malformed Ely.by URL accepted")
	}
}

func TestProductionStorageAndProofPolicy(t *testing.T) {
	t.Setenv("APP_ENV", "production")
	t.Setenv("SERVER_API_KEY", "synthetic-test-key-0123456789-ABCDEFG")
	t.Setenv("DATABASE_URL", "postgres://test:synthetic-test-db-0123456789-ABCDEFG@localhost/test?sslmode=verify-full")
	t.Setenv("REDIS_URL", "rediss://:synthetic-test-redis-0123456789-ABCDEFG@localhost:6379/0")
	t.Setenv("ELYBY_SESSION_URL", "https://authserver.ely.by")
	t.Setenv("SESSION_TTL", "15m")
	t.Setenv("SESSION_PROOF_TTL", "24h")
	t.Setenv("METRICS_TOKEN", "")
	if _, err := Load(); err != nil {
		t.Fatal(err)
	}
	for _, tc := range []struct{ name, value string }{{"DATABASE_URL", "postgres://test:local-development-only@localhost/test?sslmode=disable"}, {"REDIS_URL", "redis://localhost:6379/0"}, {"SERVER_API_KEY", strings.Repeat("x", 32)}, {"SESSION_PROOF_TTL", "25h"}, {"TRUSTED_PROXY_CIDRS", "0.0.0.0/0"}} {
		t.Run(tc.name, func(t *testing.T) {
			t.Setenv(tc.name, tc.value)
			if _, err := Load(); err == nil {
				t.Fatal("unsafe configuration accepted")
			}
		})
	}
	t.Run("DatabasePasswordQueryOverride", func(t *testing.T) {
		// pgx treats URL query options as higher priority than URL userinfo.
		// A strong displayed password must not hide the weak password in use.
		t.Setenv("DATABASE_URL", "postgres://test:synthetic-test-db-0123456789-ABCDEFG@localhost/test?sslmode=verify-full&password=weak")
		if _, err := Load(); err == nil {
			t.Fatal("effective weak database password accepted")
		}
	})
}
