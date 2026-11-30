package persistence

import (
	"context"
	"fmt"
	"time"

	"github.com/farin-works/luminants/backend/internal/config"
	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/redis/go-redis/v9"
)

type Store struct {
	DB    *pgxpool.Pool
	Redis *redis.Client
}

func Open(ctx context.Context, c config.Config) (*Store, error) {
	ctx, cancel := context.WithTimeout(ctx, 15*time.Second)
	defer cancel()
	db, err := pgxpool.New(ctx, c.DatabaseURL)
	if err != nil {
		return nil, fmt.Errorf("invalid postgres connection configuration")
	}
	s := &Store{DB: db}
	if err = db.Ping(ctx); err != nil {
		s.Close()
		return nil, fmt.Errorf("postgres ping: %w", err)
	}
	opts, err := redis.ParseURL(c.RedisURL)
	if err != nil {
		s.Close()
		return nil, fmt.Errorf("invalid redis connection configuration")
	}
	s.Redis = redis.NewClient(opts)
	if err = s.Redis.Ping(ctx).Err(); err != nil {
		s.Close()
		return nil, fmt.Errorf("redis ping: %w", err)
	}
	return s, nil
}
func (s *Store) Close() {
	if s.Redis != nil {
		_ = s.Redis.Close()
	}
	if s.DB != nil {
		s.DB.Close()
	}
}
func (s *Store) Ping(ctx context.Context) error {
	if err := s.DB.Ping(ctx); err != nil {
		return err
	}
	return s.Redis.Ping(ctx).Err()
}
