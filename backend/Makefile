.PHONY: test test-race build vet compose-up compose-down migrate-check

test:
	go test ./...

test-race:
	go test -race ./...

build:
	go build ./...

vet:
	go vet ./...

compose-up:
	docker compose -f deployments/compose.yaml up --build -d

compose-down:
	docker compose -f deployments/compose.yaml down

migrate-check:
	go test ./internal/persistence/...
