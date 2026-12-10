#!/usr/bin/env bash
set -Eeuo pipefail
umask 077
ROOT="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"
for dependency in node npm openssl curl pg_isready flock hostname awk; do
  command -v "$dependency" >/dev/null || { echo "Falta $dependency. Instala Node >=22, npm, openssl, curl, util-linux y postgresql-client." >&2; exit 1; }
done
mkdir -p scripts/.logs
exec 9>scripts/.logs/lan.lock
flock -n 9 || { echo 'Otro arranque/parada LAN está en curso.' >&2; exit 1; }
if ! pg_isready -h 127.0.0.1 -p 5432 >/dev/null; then
  if command -v systemctl >/dev/null; then systemctl start postgresql --no-ask-password 2>/dev/null || true; fi
  pg_isready -h 127.0.0.1 -p 5432 >/dev/null || { echo 'PostgreSQL no responde en 127.0.0.1:5432. Ejecuta sudo systemctl start postgresql o inicia el servicio Docker documentado en README.md.' >&2; exit 1; }
fi
LAN_IP="${LAN_IP:-$(hostname -I | awk '{print $1}')}"
# Install locked dependencies only when absent. npm ci remains the way to refresh versions.
for app in backend-ts web-storefront; do
  if [[ ! -d "$app/node_modules" ]]; then (cd "$app" && npm ci); fi
done
export LAN_JWT_SECRET="$(openssl rand -hex 32)"
export LAN_WEBHOOK_SECRET="$(openssl rand -hex 32)"
node scripts/lan-runtime.mjs prepare "$LAN_IP"
unset LAN_JWT_SECRET LAN_WEBHOOK_SECRET
node scripts/lan-runtime.mjs stop
node scripts/lan-runtime.mjs ports
build_app() {
  local app="$1" artifact="$2" hash previous=''
  hash="$(node scripts/lan-runtime.mjs fingerprint "$app")"
  [[ ! -f "scripts/.logs/$app.build" ]] || previous="$(cat "scripts/.logs/$app.build")"
  if [[ "$hash" != "$previous" || ! -f "$app/$artifact" ]]; then
    (cd "$app" && npm run build)
    printf '%s\n' "$hash" >"scripts/.logs/$app.build"
  fi
}
build_app backend-ts dist/src/server.js
build_app web-storefront .next/BUILD_ID
started=1
cleanup() { if [[ "${started:-0}" == 1 ]]; then node scripts/lan-runtime.mjs stop || true; fi; }
trap cleanup EXIT
node scripts/lan-runtime.mjs launch backend
healthy=0
for ((i=0;i<60;i++)); do
  if curl --fail --silent --max-time 2 http://127.0.0.1:3001/health >/dev/null; then healthy=1; break; fi
  sleep 1
done
[[ "$healthy" == 1 ]] || { echo 'Backend sin salud. Revisa scripts/.logs/backend.log' >&2; exit 1; }
node scripts/lan-runtime.mjs launch web
healthy=0
for ((i=0;i<60;i++)); do
  if curl --fail --silent --max-time 2 http://127.0.0.1:3000/ >/dev/null; then healthy=1; break; fi
  sleep 1
done
[[ "$healthy" == 1 ]] || { echo 'Storefront no responde. Revisa scripts/.logs/web.log' >&2; exit 1; }
started=0
printf '\nLAN lista. Laptop: http://localhost:3000\nCelular: http://%s:3000\nAPI Android: http://%s:3001/api/v2\nSalud: http://%s:3001/health\n' "$LAN_IP" "$LAN_IP" "$LAN_IP"
printf '%s\n' 'Administrador bootstrap: usuario/clave en backend-ts/.env (no se restablecen cuentas existentes).' 'Logs: scripts/.logs/. Parar: ./scripts/stop-lan.sh. Ambos equipos deben estar en la misma Wi-Fi.'
