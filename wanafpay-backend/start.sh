#!/usr/bin/env bash
set -euo pipefail

cd -- "$(dirname -- "${BASH_SOURCE[0]}")"

if [[ ! -f .env ]]; then
    echo "Missing .env file: $(pwd)/.env" >&2
    exit 1
fi

set -a
source .env
set +a

SECRET_FILE="$HOME/.config/wanafpay/customer-auth-secret"

if [[ ! -f "$SECRET_FILE" ]]; then
    echo "Missing customer-auth-secret: $SECRET_FILE" >&2
    exit 1
fi

WANAFPAY_CUSTOMER_AUTH_SECRET="$(cat "$SECRET_FILE")"
export WANAFPAY_CUSTOMER_AUTH_SECRET

for variable in \
    WANAFPAY_DB_URL \
    WANAFPAY_DB_USERNAME \
    WANAFPAY_DB_PASSWORD \
    WANAFPAY_ADMIN_PASSWORD \
    WANAFPAY_OPERATOR_PASSWORD
do
    if [[ -z "${!variable:-}" ]]; then
        echo "Missing $variable in .env" >&2
        exit 1
    fi
done

export SPRING_DATASOURCE_URL="$WANAFPAY_DB_URL"
export SPRING_DATASOURCE_USERNAME="$WANAFPAY_DB_USERNAME"
export SPRING_DATASOURCE_PASSWORD="$WANAFPAY_DB_PASSWORD"

exec java -jar target/wanafpay-backend-0.1.0-SNAPSHOT.jar \
    --server.address=127.0.0.1 \
    --server.port=8081 \
    --spring.profiles.active=local-auth,local-otp,local-onboarding,local-ledger
