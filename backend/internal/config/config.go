package config

import (
	"fmt"
	"net"
	"net/netip"
	"net/url"
	"os"
	"strconv"
	"strings"
	"time"

	"github.com/farin-works/luminants/backend/internal/netpolicy"
	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/redis/go-redis/v9"
)

// Config contains the server's externally supplied infrastructure and policy.
// No authentication secret is ever given a built-in production default.
type Config struct {
	DatabaseURL         string
	RedisURL            string
	HTTPAddr            string
	AppEnv              string
	SessionTTL          time.Duration
	SessionProofTTL     time.Duration
	ChallengeTTL        time.Duration
	ServerAPIKey        string
	MetricsToken        string
	TrustedProxyCIDRs   []netip.Prefix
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
	DevBotsEnabled      bool
	DevBotToken         string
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

// Reject obvious placeholder and repeated-character credentials. Operators
// must still generate secrets with a cryptographic random generator.
func strongSecret(value string) bool {
	if len(value) < 32 || len(value) > 256 || strings.TrimSpace(value) != value {
		return false
	}
	seen := map[byte]bool{}
	for i := range len(value) {
		seen[value[i]] = true
	}
	lower := strings.ToLower(value)
	return len(seen) >= 8 && !strings.Contains(lower, "change-me") && !strings.Contains(lower, "changeme") && !strings.Contains(lower, "local-development-only") && !strings.Contains(lower, "replace-with")
}

func Load() (Config, error) {
	c := Config{
		DatabaseURL:     env("DATABASE_URL", os.Getenv("POSTGRES_DSN")),
		RedisURL:        env("REDIS_URL", "redis://localhost:6379/0"),
		HTTPAddr:        env("HTTP_ADDR", ":8080"),
		AppEnv:          env("APP_ENV", "development"),
		ServerAPIKey:    os.Getenv("SERVER_API_KEY"),
		MetricsToken:    os.Getenv("METRICS_TOKEN"),
		ElyBySessionURL: env("ELYBY_SESSION_URL", "https://authserver.ely.by"),
	}
	if c.DatabaseURL == "" {
		return Config{}, fmt.Errorf("DATABASE_URL required")
	}
	if c.AppEnv != "development" && c.AppEnv != "test" && c.AppEnv != "production" {
		return Config{}, fmt.Errorf("invalid APP_ENV")
	}
	if c.AppEnv == "production" && !strongSecret(c.ServerAPIKey) {
		return Config{}, fmt.Errorf("SERVER_API_KEY must be a non-default secret of at least 32 bytes in production")
	}
	if c.MetricsToken != "" && !strongSecret(c.MetricsToken) {
		return Config{}, fmt.Errorf("METRICS_TOKEN must be a non-default secret of at least 32 bytes")
	}
	if c.MetricsToken != "" && c.MetricsToken == c.ServerAPIKey {
		return Config{}, fmt.Errorf("METRICS_TOKEN must differ from SERVER_API_KEY")
	}
	var err error
	c.TrustedProxyCIDRs, err = netpolicy.ParseTrustedProxies(os.Getenv("TRUSTED_PROXY_CIDRS"))
	if err != nil {
		return Config{}, err
	}
	endpoint, err := url.Parse(c.ElyBySessionURL)
	if err != nil || endpoint.Host == "" || (endpoint.Scheme != "http" && endpoint.Scheme != "https") || endpoint.User != nil || endpoint.RawQuery != "" || endpoint.Fragment != "" {
		return Config{}, fmt.Errorf("invalid ELYBY_SESSION_URL")
	}
	if c.AppEnv == "production" {
		if err := productionStorage(c); err != nil {
			return Config{}, err
		}
	}
	// A dev endpoint requires an explicit test environment, loopback-only
	// listener, second opt-in and a dedicated credential. Production cannot
	// activate it by accidentally inheriting one environment variable.
	if os.Getenv("DEV_BOTS_ENABLED") == "true" {
		host, _, splitErr := net.SplitHostPort(c.HTTPAddr)
		ip := net.ParseIP(host)
		if c.AppEnv != "test" || splitErr != nil || ip == nil || !ip.IsLoopback() {
			return Config{}, fmt.Errorf("dev bots require APP_ENV=test and loopback-only HTTP_ADDR")
		}
		c.DevBotToken = os.Getenv("DEV_BOT_TOKEN")
		if !strongSecret(c.DevBotToken) || c.DevBotToken == c.ServerAPIKey || c.DevBotToken == c.MetricsToken {
			return Config{}, fmt.Errorf("DEV_BOT_TOKEN must be a separate strong secret")
		}
		c.DevBotsEnabled = true
	} else if value := os.Getenv("DEV_BOTS_ENABLED"); value != "" && value != "false" {
		return Config{}, fmt.Errorf("invalid DEV_BOTS_ENABLED flag")
	}
	if endpoint.Scheme != "https" && c.AppEnv == "production" {
		return Config{}, fmt.Errorf("ELYBY_SESSION_URL requires HTTPS in production")
	}
	if c.SessionTTL, err = duration("SESSION_TTL", "15m"); err != nil {
		return Config{}, err
	}
	if c.SessionProofTTL, err = duration("SESSION_PROOF_TTL", "24h"); err != nil {
		return Config{}, err
	}
	if c.SessionTTL > c.SessionProofTTL || c.SessionProofTTL > 24*time.Hour || c.SessionTTL > time.Hour {
		return Config{}, fmt.Errorf("session TTL must be at most 1h and proof TTL at most 24h, session TTL must not exceed proof TTL")
	}
	if c.ChallengeTTL, err = duration("AUTH_CHALLENGE_TTL", "30s"); err != nil {
		return Config{}, err
	}
	if c.ChallengeTTL > 2*time.Minute {
		return Config{}, fmt.Errorf("AUTH_CHALLENGE_TTL must be at most 2m")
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

// Production credentials and server identity must be verified, not merely encrypted.
func productionStorage(c Config) error {
	u, err := url.Parse(c.DatabaseURL)
	if err != nil || u.User == nil || u.Host == "" || (u.Scheme != "postgres" && u.Scheme != "postgresql") || u.Query().Get("sslmode") != "verify-full" {
		return fmt.Errorf("production DATABASE_URL requires authenticated PostgreSQL with sslmode=verify-full")
	}
	pw, ok := u.User.Password()
	if !ok || !strongSecret(pw) {
		return fmt.Errorf("production database password must be a non-default secret")
	}
	db, err := pgxpool.ParseConfig(c.DatabaseURL)
	if err != nil || db.ConnConfig.TLSConfig == nil || db.ConnConfig.TLSConfig.InsecureSkipVerify {
		return fmt.Errorf("production PostgreSQL TLS verification required")
	}
	// pgx URL query parameters override userinfo. Check the password actually
	// used for authentication, not only the one visible in the URL authority.
	if !strongSecret(db.ConnConfig.Password) {
		return fmt.Errorf("production effective PostgreSQL password must be a non-default secret")
	}
	for _, fallback := range db.ConnConfig.Fallbacks {
		if fallback.TLSConfig == nil || fallback.TLSConfig.InsecureSkipVerify {
			return fmt.Errorf("production PostgreSQL fallback must verify TLS")
		}
	}
	r, err := redis.ParseURL(c.RedisURL)
	if err != nil || r.TLSConfig == nil || r.TLSConfig.InsecureSkipVerify || !strongSecret(r.Password) {
		return fmt.Errorf("production REDIS_URL requires rediss with verified TLS and a non-default password")
	}
	return nil
}
