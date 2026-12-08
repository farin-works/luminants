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
	dbConfig, err := pgxpool.ParseConfig(c.DatabaseURL)
	if err != nil {
		return nil, fmt.Errorf("invalid postgres connection configuration")
	}
	// Avoid overwhelming PostgreSQL on large development or production hosts.
	if dbConfig.MaxConns > 32 {
		dbConfig.MaxConns = 32
	}
	if dbConfig.MinConns > dbConfig.MaxConns || dbConfig.MinIdleConns > dbConfig.MaxConns {
		return nil, fmt.Errorf("invalid postgres minimum pool size")
	}
	dbConfig.ConnConfig.ConnectTimeout = 5 * time.Second
	if dbConfig.ConnConfig.RuntimeParams == nil {
		dbConfig.ConnConfig.RuntimeParams = map[string]string{}
	}
	dbConfig.ConnConfig.RuntimeParams["statement_timeout"] = "8000"
	dbConfig.ConnConfig.RuntimeParams["idle_in_transaction_session_timeout"] = "15000"
	db, err := pgxpool.NewWithConfig(ctx, dbConfig)
	if err != nil {
		return nil, fmt.Errorf("invalid postgres connection configuration")
	}
	s := &Store{DB: db}
	if err = db.Ping(ctx); err != nil {
		s.Close()
		return nil, fmt.Errorf("postgres connection failed")
	}
	opts, err := redis.ParseURL(c.RedisURL)
	if err != nil {
		s.Close()
		return nil, fmt.Errorf("invalid redis connection configuration")
	}
	opts.DialTimeout = 3 * time.Second
	opts.ReadTimeout = 3 * time.Second
	opts.WriteTimeout = 3 * time.Second
	opts.PoolTimeout = 3 * time.Second
	if opts.PoolSize == 0 || opts.PoolSize > 32 {
		opts.PoolSize = 32
	}
	opts.MaxActiveConns = 32
	opts.ContextTimeoutEnabled = true
	s.Redis = redis.NewClient(opts)
	if err = s.Redis.Ping(ctx).Err(); err != nil {
		s.Close()
		return nil, fmt.Errorf("redis connection failed")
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
