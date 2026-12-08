package transport

import (
	"crypto/subtle"
	"errors"
	"net"
	"net/http"

	"github.com/farin-works/luminants/backend/internal/devbots"
	"github.com/go-chi/chi/v5"
	"github.com/google/uuid"
)

// DevAPI is mounted only by the API process in a test environment bound
// exclusively to loopback. Its credential never overlaps server provisioning.
type DevAPI struct {
	Bots  *devbots.Service
	Token string
}

func (d *DevAPI) Routes() http.Handler {
	r := chi.NewRouter()
	r.Use(d.authorize)
	r.Post("/v1/test-bots", d.create)
	r.Delete("/v1/test-bots/{id}", d.cleanup)
	r.Post("/v1/test-players/enqueue", d.enqueueReal)
	return r
}

func (d *DevAPI) enqueueReal(w http.ResponseWriter, r *http.Request) {
	var body devbots.TestPlayerRequest
	if !Decode(w, r, &body) {
		return
	}
	result, err := d.Bots.EnqueueReal(r.Context(), body)
	if errors.Is(err, devbots.ErrInvalid) {
		Fail(w, 400, "INVALID_TEST_PLAYER", "invalid test player request")
		return
	}
	if err != nil {
		Fail(w, 503, "DEV_QUEUE_UNAVAILABLE", "test queue unavailable")
		return
	}
	JSON(w, 200, result)
}

func (d *DevAPI) authorize(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		host, _, err := net.SplitHostPort(r.RemoteAddr)
		ip := net.ParseIP(host)
		// Do not use forwarded headers for this local-only privilege.
		if err != nil || ip == nil || !ip.IsLoopback() {
			Fail(w, 403, "DEV_LOCAL_ONLY", "development endpoint requires loopback")
			return
		}
		received := bearer(r)
		if len(d.Token) < 32 || len(received) != len(d.Token) || subtle.ConstantTimeCompare([]byte(received), []byte(d.Token)) != 1 {
			Fail(w, 401, "DEV_UNAUTHORIZED", "development credential required")
			return
		}
		next.ServeHTTP(w, r)
	})
}

func (d *DevAPI) create(w http.ResponseWriter, r *http.Request) {
	var body devbots.Request
	if !Decode(w, r, &body) {
		return
	}
	result, err := d.Bots.Create(r.Context(), body)
	switch {
	case errors.Is(err, devbots.ErrInvalid):
		Fail(w, 400, "INVALID_TEST_BOT", "invalid test bot request")
	case errors.Is(err, devbots.ErrLimit):
		Fail(w, 429, "DEV_BOT_LIMIT", "test bot capacity exhausted")
	case errors.Is(err, devbots.ErrConflict):
		Fail(w, 409, "DEV_BOT_CONFLICT", "idempotency or match conflict")
	case err != nil:
		Fail(w, 503, "DEV_BOT_UNAVAILABLE", "test bot unavailable")
	default:
		JSON(w, 201, result)
	}
}

func (d *DevAPI) cleanup(w http.ResponseWriter, r *http.Request) {
	id, err := uuid.Parse(chi.URLParam(r, "id"))
	if err != nil || id == uuid.Nil {
		Fail(w, 400, "INVALID_TEST_BOT", "invalid bot ID")
		return
	}
	if err = d.Bots.Cleanup(r.Context(), id); err != nil {
		if errors.Is(err, devbots.ErrInvalid) {
			Fail(w, 404, "DEV_BOT_NOT_FOUND", "active bot not found")
			return
		}
		Fail(w, 503, "DEV_BOT_UNAVAILABLE", "test bot unavailable")
		return
	}
	JSON(w, 200, map[string]any{"botId": id, "status": "EXPIRED"})
}
