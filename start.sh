#!/usr/bin/env bash
# RagSprout dev launcher. Non-interactive, made for agent / CI use.
#
#   bash start.sh          ensure Docker + Milvus stack + backend + frontend are up and healthy
#   bash start.sh status   print current status of Milvus / backend / frontend
#   bash start.sh stop     stop backend and frontend (Docker containers are left running)
#
# Environment:
#   SILICONFLOW_API_KEY  read from the process env, else from .env (gitignored), else from the
#                        IntelliJ run configuration in .idea/workspace.xml (project-local).
#                        No global env var or system setting is modified.
# Everything runs with the project's default config (dev profile, backend :8080, frontend :8090).
# Logs: logs/backend.log, logs/frontend.log, logs/frontend-install.log
# Exit code: 0 when all components are up and /actuator/health is UP; non-zero otherwise.
set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$ROOT" || exit 1

LOG_DIR="$ROOT/logs"
BACKEND_URL="http://localhost:8080"
FRONTEND_URL="http://localhost:8090"
DOCKER_DESKTOP="/c/Program Files/Docker/Docker/Docker Desktop.exe"
mkdir -p "$LOG_DIR"

log()  { printf '[start] %s\n' "$*"; }
fail() { printf '[start] ERROR: %s\n' "$*" >&2; exit 1; }

load_env() {
  local val
  if [ -z "${SILICONFLOW_API_KEY:-}" ] && [ -f "$ROOT/.env" ]; then
    local line
    line=$(grep -E '^[[:space:]]*(export[[:space:]]+)?SILICONFLOW_API_KEY=' "$ROOT/.env" | tail -n 1 || true)
    if [ -n "$line" ]; then
      val="${line#*=}"
      val="${val%\"}"; val="${val#\"}"
      val="${val%\'}"; val="${val#\'}"
      export SILICONFLOW_API_KEY="$val"
    fi
  fi
  if [ -z "${SILICONFLOW_API_KEY:-}" ] && [ -f "$ROOT/.idea/workspace.xml" ]; then
    # IntelliJ stores Run Configuration env vars as: name="SILICONFLOW_API_KEY" value="..."
    val=$(node -e '
      const fs = require("fs");
      const s = fs.readFileSync(process.argv[1], "utf8");
      const m = s.match(/name="SILICONFLOW_API_KEY"\s+value="([^"]+)"/);
      if (m) process.stdout.write(m[1]);
    ' "$ROOT/.idea/workspace.xml" 2>/dev/null || true)
    [ -n "$val" ] && export SILICONFLOW_API_KEY="$val"
  fi
  [ -n "${SILICONFLOW_API_KEY:-}" ] || fail "SILICONFLOW_API_KEY is not set. Export it, add it to $ROOT/.env, or configure it in the IntelliJ run configuration."
}

http_ok() { curl -fsS --max-time 3 "$1" >/dev/null 2>&1; }

port_pid() {
  netstat -ano 2>/dev/null | tr -d '\r' | awk -v p=":$1" '
    $1 == "TCP" && $2 ~ (p "$") && $4 == "LISTENING" { print $5; exit }'
}

wait_http() { # url timeout_seconds
  local url=$1 timeout=$2 i=0
  while [ "$i" -lt "$timeout" ]; do
    http_ok "$url" && return 0
    sleep 2; i=$((i + 2))
  done
  return 1
}

ensure_docker() {
  docker info >/dev/null 2>&1 && return 0
  [ -x "$DOCKER_DESKTOP" ] || fail "Docker daemon is not running and Docker Desktop was not found at $DOCKER_DESKTOP"
  log "Docker daemon is not running, launching Docker Desktop..."
  powershell.exe -NoProfile -Command "Start-Process -FilePath 'C:\\Program Files\\Docker\\Docker\\Docker Desktop.exe'" >/dev/null 2>&1 || true
  local i=0
  while [ "$i" -lt 180 ]; do
    docker info >/dev/null 2>&1 && { log "Docker is ready"; return 0; }
    sleep 2; i=$((i + 2))
  done
  fail "Docker daemon did not become ready within 180s"
}

ensure_milvus() {
  log "Starting Milvus stack (rustfs, etcd, standalone, attu)..."
  docker compose up -d rustfs etcd standalone attu >/dev/null || fail "docker compose up failed"
  local i=0 status=""
  while [ "$i" -lt 180 ]; do
    status=$(docker inspect --format '{{.State.Health.Status}}' milvus-standalone 2>/dev/null || true)
    if [ "$status" = "healthy" ]; then log "Milvus is healthy"; return 0; fi
    sleep 2; i=$((i + 2))
  done
  fail "Milvus did not become healthy within 180s (last status: ${status:-unknown})"
}

start_backend() {
  if http_ok "$BACKEND_URL/api/rag/health"; then
    log "Backend already running on $BACKEND_URL"
    return 0
  fi
  local pid
  pid=$(port_pid 8080)
  [ -n "$pid" ] && fail "Port 8080 is held by pid $pid but $BACKEND_URL/api/rag/health is not responding; run: bash start.sh stop"
  log "Starting backend (mvn spring-boot:run, default dev profile) -> $LOG_DIR/backend.log"
  nohup mvn spring-boot:run >"$LOG_DIR/backend.log" 2>&1 </dev/null &
  if ! wait_http "$BACKEND_URL/api/rag/health" 150; then
    printf '%s\n' "--- last 40 lines of $LOG_DIR/backend.log ---" >&2
    tail -n 40 "$LOG_DIR/backend.log" >&2
    fail "Backend did not become ready within 150s"
  fi
  log "Backend is up"
}

start_frontend() {
  if http_ok "$FRONTEND_URL/"; then
    log "Frontend already running on $FRONTEND_URL"
    return 0
  fi
  local pid
  pid=$(port_pid 8090)
  [ -n "$pid" ] && fail "Port 8090 is held by pid $pid but $FRONTEND_URL is not responding; run: bash start.sh stop"
  if [ ! -d "$ROOT/frontend/node_modules" ]; then
    log "Installing frontend dependencies (pnpm install) -> $LOG_DIR/frontend-install.log"
    ( cd "$ROOT/frontend" && CI=true pnpm install ) >"$LOG_DIR/frontend-install.log" 2>&1 \
      || fail "pnpm install failed, see $LOG_DIR/frontend-install.log"
  fi
  log "Starting frontend (pnpm dev, rspack) -> $LOG_DIR/frontend.log"
  nohup pnpm --dir "$ROOT/frontend" dev >"$LOG_DIR/frontend.log" 2>&1 </dev/null &
  if ! wait_http "$FRONTEND_URL/" 60; then
    printf '%s\n' "--- last 30 lines of $LOG_DIR/frontend.log ---" >&2
    tail -n 30 "$LOG_DIR/frontend.log" >&2
    fail "Frontend did not become ready within 60s"
  fi
  log "Frontend is up"
}

verify_health() {
  local json status detail
  json=$(curl -sS --max-time 20 "$BACKEND_URL/actuator/health" 2>/dev/null || true)
  if [ -z "$json" ]; then
    printf '[start] Health check: no response from %s/actuator/health\n' "$BACKEND_URL" >&2
    return 1
  fi
  status=$(printf '%s' "$json" | node -e "let s='';process.stdin.on('data',d=>s+=d).on('end',()=>{try{console.log(JSON.parse(s).status)}catch(e){console.log('PARSE_ERROR')}})")
  if [ "$status" = "UP" ]; then
    log "Health check: UP (db, diskSpace, milvus, siliconFlow)"
    return 0
  fi
  detail=$(printf '%s' "$json" | node -e "let s='';process.stdin.on('data',d=>s+=d).on('end',()=>{try{const j=JSON.parse(s);for(const[k,v]of Object.entries(j.components||{}))if(v.status!=='UP')console.log(k+': '+JSON.stringify(v.details||v.status))}catch(e){}})" 2>/dev/null || true)
  printf '[start] Health check FAILED (%s): %s\n' "$status" "${detail:-no detail}" >&2
  return 1
}

status() {
  local backend="DOWN" frontend="DOWN" milvus
  http_ok "$BACKEND_URL/api/rag/health" && backend="UP ($BACKEND_URL)"
  http_ok "$FRONTEND_URL/" && frontend="UP ($FRONTEND_URL)"
  milvus=$(docker inspect --format '{{.State.Health.Status}}' milvus-standalone 2>/dev/null || echo "not created")
  printf 'Milvus   : %s\nBackend  : %s\nFrontend : %s\n' "$milvus" "$backend" "$frontend"
}

stop_apps() {
  local port pid
  for port in 8080 8090; do
    pid=$(port_pid "$port")
    if [ -n "$pid" ]; then
      log "Stopping pid $pid on port $port"
      taskkill //F //T //PID "$pid" >/dev/null 2>&1 || true
    else
      log "Nothing listening on port $port"
    fi
  done
}

case "${1:-up}" in
  up|start)
    load_env
    ensure_docker
    ensure_milvus
    start_backend
    start_frontend
    if ! verify_health; then
      fail "Services are running but health is not UP (check SILICONFLOW_API_KEY). Logs: $LOG_DIR/backend.log, $LOG_DIR/frontend.log"
    fi
    printf '\nRagSprout is up:\n  Frontend : %s\n  Backend  : %s\n  Swagger  : %s/swagger-ui.html\n  Attu     : http://localhost:8000\n  Logs     : %s/backend.log, %s/frontend.log\n' \
      "$FRONTEND_URL" "$BACKEND_URL" "$BACKEND_URL" "$LOG_DIR" "$LOG_DIR"
    ;;
  status) status ;;
  stop) stop_apps ;;
  *)
    printf 'Usage: bash %s [up|status|stop]\n' "$0" >&2
    exit 2
    ;;
esac
