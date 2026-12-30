#!/usr/bin/env sh
set -eu

SCRIPT_DIR=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
cd "$SCRIPT_DIR"

show_server() {
  mapping=$(docker compose -f "$file" port "$1" 8080)
  port=${mapping##*:}
  case "$port" in
    ''|*[!0-9]*) echo "No published HTTP port for $1" >&2; exit 1 ;;
  esac
  printf '%s: http://localhost:%s\n' "$1" "$port"
}

service=${1:-help}
case "$service" in
  cluster)
    sh "$SCRIPT_DIR/build-runtime.sh"
    echo "Starting Qraft single-server development environment..."
    file=compose/docker-compose-single-server.yml
    docker compose -f "$file" up -d --build
    show_server server
    ;;
  multinode)
    sh "$SCRIPT_DIR/build-runtime.sh"
    echo "Starting Qraft multi-node cluster..."
    file=compose/docker-compose-cluster.yml
    docker compose -f "$file" up -d --build
    for server in server1 server2 server3; do show_server "$server"; done
    ;;
  stop)
    for file in docker-compose-single-server.yml docker-compose-cluster.yml docker-compose-5node.yml docker-compose-network-test.yml; do
      docker compose -f "compose/$file" down >/dev/null 2>&1 || true
    done
    echo "Services stopped."
    ;;
  status)
    docker ps --filter name=qraft- --format 'table {{.Names}}\t{{.Status}}\t{{.Ports}}'
    ;;
  *)
    echo "Usage: ./start.sh {cluster|multinode|stop|status}"
    echo "Five servers and the network-partition cluster: ./start-quick.sh cluster 5node"
    echo "The observability stack: ./start-observability.sh"
    ;;
esac
