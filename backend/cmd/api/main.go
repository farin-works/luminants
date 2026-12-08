package main

import (
	"context"
	"database/sql"
	"errors"
	"flag"
	"fmt"
	"log/slog"
	"net"
	"net/http"
	"os"
	"os/signal"
	"strings"
	"syscall"
	"time"

	"github.com/farin-works/luminants/backend/internal/auth"
	"github.com/farin-works/luminants/backend/internal/config"
	"github.com/farin-works/luminants/backend/internal/connectpermits"
	"github.com/farin-works/luminants/backend/internal/devbots"
	"github.com/farin-works/luminants/backend/internal/gameservers"
	"github.com/farin-works/luminants/backend/internal/matches"
	"github.com/farin-works/luminants/backend/internal/matchmaking"
	"github.com/farin-works/luminants/backend/internal/netpolicy"
	"github.com/farin-works/luminants/backend/internal/persistence"
	"github.com/farin-works/luminants/backend/internal/players"
	"github.com/farin-works/luminants/backend/internal/realtime"
	"github.com/farin-works/luminants/backend/internal/sessions"
	"github.com/farin-works/luminants/backend/internal/transport"
	"github.com/google/uuid"
	_ "github.com/jackc/pgx/v5/stdlib"
	"github.com/pressly/goose/v3"
)

func main() {
	if err := run(); err != nil {
		slog.Error("api stopped", "error", err)
		os.Exit(1)
	}
}

func run() error {
	flag.Parse()
	if flag.NArg() == 1 && flag.Arg(0) == "healthcheck" {
		conn, err := net.DialTimeout("tcp", "127.0.0.1:8080", 2*time.Second)
		if err != nil {
			return err
		}
		_ = conn.Close()
		return nil
	}
	if flag.NArg() != 0 {
		return fmt.Errorf("unsupported command")
	}
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()
	cfg, err := config.Load()
	if err != nil {
		return err
	}
	logger := slog.New(slog.NewJSONHandler(os.Stdout, &slog.HandlerOptions{Level: slog.LevelInfo}))
	if err := migrate(ctx, cfg.DatabaseURL); err != nil {
		return fmt.Errorf("migrate database: %w", err)
	}
	store, err := persistence.Open(ctx, cfg)
	if err != nil {
		return err
	}
	defer store.Close()
	playersService := players.NewService(store.DB)
	sessionsService := sessions.NewService(store.DB, cfg.SessionTTL, cfg.SessionProofTTL)
	elyClient := auth.NewElyClient(strings.TrimRight(cfg.ElyBySessionURL, "/")+"/session/hasJoined", nil)
	authService := auth.NewService(store.Redis, playersService, sessionsService, elyClient, cfg.ChallengeTTL)
	matchService := matches.New(store.DB)
	matchService.SetTimeouts(cfg.MatchAcceptTimeout, cfg.MatchJoinTimeout, cfg.ServerHeartbeatTTL)
	matchService.SetInitialElo(cfg.DefaultElo)
	matchService.SetDefaultK(cfg.RatingDefaultK)
	matchService.SetRatingPolicy(cfg.RatingHighEloK, cfg.RatingHighThreshold)
	queueService := matchmaking.New(store.DB, store.Redis, matchService)
	queueService.SetQueueTTL(cfg.QueueTTL)
	queueService.SetRematchCooldown(cfg.RematchCooldown)
	serverService := gameservers.New(store.DB)
	serverService.SetHeartbeatTTL(cfg.ServerHeartbeatTTL)
	permitService := connectpermits.New(store.DB, store.Redis, cfg.MatchJoinTimeout, cfg.ServerHeartbeatTTL)
	handler := transport.New(store, cfg, sessionsService, logger)
	handler.Permits = permitService
	var devService *devbots.Service
	if cfg.DevBotsEnabled {
		devService = devbots.New(store.DB, matchService)
		handler.DevBots = &transport.DevAPI{Bots: devService, Token: cfg.DevBotToken}
	}
	gateway := realtime.New(authService, sessionsService, queueService, matchService, store.DB, logger)
	gateway.Presence = store.Redis
	gateway.ClientIP = func(r *http.Request) string { return netpolicy.ClientIP(r, cfg.TrustedProxyCIDRs) }
	handler.Realtime = gateway
	handler.Internal = (&transport.GameAPI{Servers: serverService, Matches: matchService, Config: cfg, Permits: permitService}).Routes()
	maintenanceCtx, maintenanceCancel := context.WithCancel(ctx)
	maintenanceDone := make(chan struct{})
	go func() {
		defer close(maintenanceDone)
		runMaintenance(maintenanceCtx, store, cfg, queueService, matchService, logger, devService)
	}()
	defer func() { maintenanceCancel(); <-maintenanceDone; gateway.Close() }()
	server := &http.Server{
		Addr: cfg.HTTPAddr, Handler: handler.Router(),
		ReadHeaderTimeout: 5 * time.Second, ReadTimeout: 15 * time.Second,
		IdleTimeout: 60 * time.Second, WriteTimeout: 20 * time.Second, MaxHeaderBytes: 16 * 1024,
	}
	result := make(chan error, 1)
	go func() { result <- server.ListenAndServe() }()
	logger.Info("luminants api started", "address", cfg.HTTPAddr)
	select {
	case err = <-result:
		if errors.Is(err, http.ErrServerClosed) {
			return nil
		}
		return err
	case <-ctx.Done():
		gateway.Close()
		shutdownCtx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
		defer cancel()
		if err := server.Shutdown(shutdownCtx); err != nil {
			return err
		}
		return nil
	}
}

func runMaintenance(ctx context.Context, store *persistence.Store, cfg config.Config, queue *matchmaking.Service, match *matches.Service, logger *slog.Logger, devServices ...*devbots.Service) {
	ticker := time.NewTicker(2 * time.Second)
	defer ticker.Stop()
	var cycle uint64
	for {
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
			cycle++
			workCtx, cancel := context.WithTimeout(ctx, 5*time.Second)
			if err := match.Expire(workCtx); err != nil {
				logger.Warn("match expiration check failed", "error", err)
			}
			if err := checkServers(workCtx, store, match, cfg.ServerHeartbeatTTL); err != nil {
				logger.Warn("server heartbeat sweep failed", "error", err)
			}
			if _, err := queue.MatchOnce(workCtx); err != nil {
				logger.Debug("matchmaking deferred", "error", err)
			}
			if len(devServices) > 0 && devServices[0] != nil {
				if _, err := devServices[0].MatchOnce(workCtx); err != nil {
					logger.Warn("isolated test matchmaking deferred", "error", err)
				}
			}
			if cycle%60 == 0 {
				if _, err := store.DB.Exec(workCtx, `DELETE FROM auth_sessions WHERE expires_at<=now() OR proof_expires_at<=now() OR (revoked_at IS NOT NULL AND revoked_at<now()-interval '1 day')`); err != nil {
					logger.Warn("session cleanup failed", "error", err)
				}
			}
			cancel()
		}
	}
}

// If Purpur stops heartbeating, terminate the impacted active matches as
// infrastructure failures. Never assign technical losses or Elo penalties.
func checkServers(ctx context.Context, store *persistence.Store, match *matches.Service, ttl time.Duration) error {
	if _, err := store.DB.Exec(ctx, `UPDATE game_servers SET status='OFFLINE'
		WHERE status IN ('ONLINE','DRAINING')
		AND (last_heartbeat IS NULL OR last_heartbeat<clock_timestamp()-$1*interval '1 second')`, ttl.Seconds()); err != nil {
		return err
	}
	rows, err := store.DB.Query(ctx, `SELECT m.id,m.game_server_id FROM matches m JOIN game_servers g ON g.id=m.game_server_id WHERE g.status='OFFLINE' AND m.status IN ('AWAITING_ACCEPTANCE','WAITING_FOR_PLAYERS','PLAYING','PREPARING') ORDER BY m.id LIMIT 100`)
	if err != nil {
		return err
	}
	type item struct{ matchID, serverID uuid.UUID }
	items := make([]item, 0)
	for rows.Next() {
		var i item
		if err := rows.Scan(&i.matchID, &i.serverID); err != nil {
			rows.Close()
			return err
		}
		items = append(items, i)
	}
	err = rows.Err()
	rows.Close()
	if err != nil {
		return err
	}
	for _, i := range items {
		if err := match.FailIfServerOffline(ctx, i.matchID, i.serverID, ttl); err != nil && !errors.Is(err, matches.ErrConflict) {
			return err
		}
	}
	return nil
}

func migrate(ctx context.Context, dsn string) error {
	db, err := sql.Open("pgx", dsn)
	if err != nil {
		return err
	}
	defer func() { _ = db.Close() }()
	ctx, cancel := context.WithTimeout(ctx, 45*time.Second)
	defer cancel()
	if err := db.PingContext(ctx); err != nil {
		return err
	}
	if err := goose.SetDialect("postgres"); err != nil {
		return err
	}
	return goose.UpContext(ctx, db, "migrations")
}
