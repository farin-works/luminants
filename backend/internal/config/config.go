package config

import (
	"fmt"
	"net/url"
	"os"
	"strconv"
	"time"
)

// Config contains the server's externally supplied infrastructure and policy.
// No authentication secret is ever given a built-in production default.
type Config struct {
	DatabaseURL         string
	RedisURL            string
	HTTPAddr            string
	AppEnv              string
	SessionTTL          time.Duration
	ChallengeTTL        time.Duration
	ServerAPIKey        string
	TopLimit            int
	MatchAcceptTimeout  time.Duration
	MatchJoinTimeout    time.Duration
	QueueTTL            time.Duration
	RematchCooldown     time.Duration
	ServerHeartbeatTTL  time.Duration
	DefaultElo          int
	RatingDefaultK      int
	RatingHighEloK      int
	RatingHighThreshold int
	ElyBySessionURL     string
	MatchHistoryLimit   int
}

func env(name, fallback string) string {
	if v := os.Getenv(name); v != "" {
		return v
	}
	return fallback
}

func duration(name, fallback string) (time.Duration, error) {
	v, err := time.ParseDuration(env(name, fallback))
	if err != nil || v <= 0 {
		return 0, fmt.Errorf("%s must be a positive duration", name)
	}
	return v, nil
}

func optionalDuration(name, fallback string) (time.Duration, error) {
	v, err := time.ParseDuration(env(name, fallback))
	if err != nil || v < 0 {
		return 0, fmt.Errorf("%s must be a non-negative duration", name)
	}
	return v, nil
}

func positiveInt(name, fallback string, min, max int) (int, error) {
	v, err := strconv.Atoi(env(name, fallback))
	if err != nil || v < min || v > max {
		return 0, fmt.Errorf("%s must be between %d and %d", name, min, max)
	}
	return v, nil
}

func Load() (Config, error) {
	c := Config{
		DatabaseURL:     env("DATABASE_URL", os.Getenv("POSTGRES_DSN")),
		RedisURL:        env("REDIS_URL", "redis://localhost:6379/0"),
		HTTPAddr:        env("HTTP_ADDR", ":8080"),
		AppEnv:          env("APP_ENV", "development"),
		ServerAPIKey:    os.Getenv("SERVER_API_KEY"),
		ElyBySessionURL: env("ELYBY_SESSION_URL", "https://authserver.ely.by"),
	}
	if c.DatabaseURL == "" {
		return Config{}, fmt.Errorf("DATABASE_URL required")
	}
	if c.AppEnv != "development" && c.AppEnv != "test" && c.AppEnv != "production" {
		return Config{}, fmt.Errorf("invalid APP_ENV")
	}
	if c.AppEnv == "production" && len(c.ServerAPIKey) < 32 {
		return Config{}, fmt.Errorf("SERVER_API_KEY must be at least 32 bytes in production")
	}
	endpoint, err := url.Parse(c.ElyBySessionURL)
	if err != nil || endpoint.Host == "" || (endpoint.Scheme != "http" && endpoint.Scheme != "https") || endpoint.User != nil || endpoint.RawQuery != "" || endpoint.Fragment != "" {
		return Config{}, fmt.Errorf("invalid ELYBY_SESSION_URL")
	}
	if endpoint.Scheme != "https" && c.AppEnv == "production" {
		return Config{}, fmt.Errorf("ELYBY_SESSION_URL requires HTTPS in production")
	}
	if c.SessionTTL, err = duration("SESSION_TTL", "15m"); err != nil {
		return Config{}, err
	}
	if c.ChallengeTTL, err = duration("AUTH_CHALLENGE_TTL", "30s"); err != nil {
		return Config{}, err
	}
	if c.MatchAcceptTimeout, err = duration("MATCH_ACCEPT_TIMEOUT", "15s"); err != nil {
		return Config{}, err
	}
	if c.MatchJoinTimeout, err = duration("MATCH_JOIN_TIMEOUT", "30s"); err != nil {
		return Config{}, err
	}
	if c.QueueTTL, err = duration("MATCH_QUEUE_TTL", "5m"); err != nil {
		return Config{}, err
	}
	if c.RematchCooldown, err = optionalDuration("MATCH_REMATCH_COOLDOWN", "60s"); err != nil {
		return Config{}, err
	}
	if c.ServerHeartbeatTTL, err = duration("SERVER_HEARTBEAT_TTL", "30s"); err != nil {
		return Config{}, err
	}
	if c.TopLimit, err = positiveInt("LUMINANT_TOP_LIMIT", "1000", 1, 1000); err != nil {
		return Config{}, err
	}
	if c.MatchHistoryLimit, err = positiveInt("MATCH_HISTORY_LIMIT", "30", 1, 100); err != nil {
		return Config{}, err
	}
	if c.DefaultElo, err = positiveInt("RATING_DEFAULT_ELO", "1000", 1, 100000); err != nil {
		return Config{}, err
	}
	if c.RatingDefaultK, err = positiveInt("RATING_DEFAULT_K", "32", 1, 200); err != nil {
		return Config{}, err
	}
	if c.RatingHighEloK, err = positiveInt("RATING_HIGH_ELO_K", "24", 1, 200); err != nil {
		return Config{}, err
	}
	if c.RatingHighThreshold, err = positiveInt("RATING_HIGH_ELO_THRESHOLD", "2000", 1, 100000); err != nil {
		return Config{}, err
	}
	return c, nil
}
