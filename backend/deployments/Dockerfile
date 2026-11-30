FROM golang:1.27-alpine AS build
WORKDIR /src
COPY go.mod go.sum ./
RUN go mod download
COPY . .
RUN CGO_ENABLED=0 GOOS=linux go build -trimpath -ldflags='-s -w' -o /api ./cmd/api

FROM alpine:3.22
RUN apk add --no-cache ca-certificates && addgroup -S luminants && adduser -S -G luminants luminants
WORKDIR /app
COPY --from=build /api /app/api
COPY --from=build /src/migrations /app/migrations
USER luminants
EXPOSE 8080
HEALTHCHECK --interval=15s --timeout=3s --start-period=20s --retries=4 CMD ["wget", "-q", "-O", "/dev/null", "http://127.0.0.1:8080/health/ready"]
ENTRYPOINT ["/app/api"]
