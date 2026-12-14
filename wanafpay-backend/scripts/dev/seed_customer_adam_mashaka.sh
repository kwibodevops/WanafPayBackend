#!/usr/bin/env bash
# LOCAL DEVELOPMENT ONLY: creates the verified, funded test customer Adam Mashaka
# (+255767939809) in your local WanafPay database.
#
# It connects exactly like start.sh: it reads WANAFPAY_DB_URL, WANAFPAY_DB_USERNAME
# and WANAFPAY_DB_PASSWORD from .env, and the PIN secret from
# ~/.config/wanafpay/customer-auth-secret. Uses psql if installed, otherwise the
# postgres container from compose.yaml.
#
# Usage, from the backend folder (backend started once so Flyway applied V24):
#   scripts/dev/seed_customer_adam_mashaka.sh            # PIN 123456
#   ADAM_PIN=482913 scripts/dev/seed_customer_adam_mashaka.sh
# Never run this against a shared or production database.
set -euo pipefail
cd -- "$(dirname -- "${BASH_SOURCE[0]}")/../.."

PIN="${ADAM_PIN:-123456}"
if [[ ! "$PIN" =~ ^[0-9]{6}$ ]]; then
    echo "ADAM_PIN must be exactly 6 digits" >&2
    exit 1
fi

if [[ -f .env ]]; then
    set -a
    source .env
    set +a
fi

SECRET_FILE="$HOME/.config/wanafpay/customer-auth-secret"
SECRET="${WANAFPAY_CUSTOMER_AUTH_SECRET:-$(cat "$SECRET_FILE" 2>/dev/null || true)}"
if [[ -z "$SECRET" ]]; then
    echo "Missing customer auth secret: $SECRET_FILE" >&2
    exit 1
fi

# jdbc:postgresql://host:port/db?options  ->  host, port, db
URL="${WANAFPAY_DB_URL:-jdbc:postgresql://localhost:5432/wanafpay}"
REST="${URL#jdbc:postgresql://}"
HOSTPORT="${REST%%/*}"
DB="${REST#*/}"; DB="${DB%%\?*}"
HOST="${HOSTPORT%%:*}"
PORT=5432; [[ "$HOSTPORT" == *:* ]] && PORT="${HOSTPORT##*:}"
USER_NAME="${WANAFPAY_DB_USERNAME:-${WANAFPAY_DB_USER:-wanafpay}}"

case "$HOST" in
    localhost|127.0.0.1|::1) ;;
    *) echo "Refusing to seed a non-local database ($HOST). This script is for your own laptop only." >&2
       exit 1 ;;
esac

SQL=scripts/dev/seed_customer_adam_mashaka.sql
echo "Seeding Adam Mashaka into $DB on $HOST:$PORT as $USER_NAME ..."

if command -v psql >/dev/null 2>&1; then
    PGPASSWORD="${WANAFPAY_DB_PASSWORD:-}" psql -h "$HOST" -p "$PORT" -U "$USER_NAME" -d "$DB" \
        -v auth_secret="$SECRET" -v pin="$PIN" -f "$SQL"
elif command -v docker >/dev/null 2>&1; then
    docker compose exec -T postgres psql -U "$USER_NAME" -d "$DB" \
        -v auth_secret="$SECRET" -v pin="$PIN" < "$SQL"
else
    echo "psql is not installed. Install it with:  sudo apt install postgresql-client" >&2
    exit 1
fi

echo
echo "Adam Mashaka is ready: +255767939809, PIN $PIN"
