#!/usr/bin/env sh
set -eu

SCRIPT_DIR=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
COMPOSE_FILE="$SCRIPT_DIR/compose/docker-compose-observability.yml"
action=${1:-up}

case "$action" in
  # down keeps the data volumes; clean removes them, and only those this compose file defines.
  --down|down) docker compose -f "$COMPOSE_FILE" down; exit 0 ;;
  --clean|clean) docker compose -f "$COMPOSE_FILE" down -v; exit 0 ;;
  --logs|logs) docker compose -f "$COMPOSE_FILE" logs -f; exit 0 ;;
  --status|status) docker compose -f "$COMPOSE_FILE" ps; exit 0 ;;
  up) ;;
  *) echo "Usage: ./start-observability.sh [up|down|clean|logs|status]" >&2; exit 2 ;;
esac

docker info >/dev/null 2>&1 || { echo "Docker is not running." >&2; exit 1; }
docker compose -f "$COMPOSE_FILE" up -d --build

waited=0
while [ "$waited" -lt 60 ]; do
  status=$(docker inspect --format='{{.State.Health.Status}}' qraft-grafana 2>/dev/null || true)
  [ "$status" = healthy ] && break
  sleep 2
  waited=$((waited + 2))
  echo "Waiting for Grafana... ($waited/60 seconds)"
done

[ "$status" = healthy ] || { echo "Grafana did not become healthy in 60 seconds" >&2; exit 1; }

published_port() {
  mapping=$(docker compose -f "$COMPOSE_FILE" port "$1" "$2") || return 1
  port=${mapping##*:}
  case "$port" in
    ''|*[!0-9]*|0) echo "No host port for $1/$2" >&2; return 1 ;;
  esac
  printf '%s' "$port"
}
grafana=$(published_port grafana 3000)
prometheus=$(published_port prometheus 9090)
tempo=$(published_port tempo 3200)
loki=$(published_port loki 3100)
grpc=$(published_port otel-collector 4317)
http=$(published_port otel-collector 4318)
echo "Grafana: http://localhost:$grafana (admin/admin)"
echo "Prometheus: http://localhost:$prometheus"
echo "Tempo: http://localhost:$tempo"
echo "Loki: http://localhost:$loki"
echo "OTLP: localhost:$grpc (gRPC), localhost:$http (HTTP)"
