package persistence

import (
	"context"
	"os"
	"testing"
	"time"

	"github.com/farin-works/luminants/backend/internal/config"
	"github.com/google/uuid"
)

func TestPostgresRedisConnection(t *testing.T) {
	dsn, redisURL := os.Getenv("TEST_DATABASE_URL"), os.Getenv("TEST_REDIS_URL")
	if dsn == "" || redisURL == "" {
		t.Skip("set TEST_DATABASE_URL and TEST_REDIS_URL")
	}
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()
	s, err := Open(ctx, config.Config{DatabaseURL: dsn, RedisURL: redisURL})
	if err != nil {
		t.Fatal(err)
	}
	defer s.Close()
	if err := s.Ping(ctx); err != nil {
		t.Fatal(err)
	}
	var one int
	if err := s.DB.QueryRow(ctx, "SELECT 1").Scan(&one); err != nil || one != 1 {
		t.Fatalf("postgres query: %d %v", one, err)
	}
	key := "luminants:test:persistence:" + uuid.NewString()
	if err := s.Redis.Set(ctx, key, "ok", time.Minute).Err(); err != nil {
		t.Fatal(err)
	}
	defer s.Redis.Del(ctx, key)
	if got, err := s.Redis.Get(ctx, key).Result(); err != nil || got != "ok" {
		t.Fatalf("redis round trip: %q %v", got, err)
	}
}
