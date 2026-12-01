#!/usr/bin/env bash
set -euo pipefail
cd -- "$(dirname -- "${BASH_SOURCE[0]}")"

read -rsp 'PostgreSQL password: ' WANAFPAY_DB_PASSWORD
echo
read -rsp 'Local admin passphrase: ' WANAFPAY_ADMIN_PASSWORD
echo
read -rsp 'Local operator passphrase: ' WANAFPAY_OPERATOR_PASSWORD
echo

WANAFPAY_CUSTOMER_AUTH_SECRET="$(cat "$HOME/.config/wanafpay/customer-auth-secret")"
export WANAFPAY_DB_PASSWORD WANAFPAY_ADMIN_PASSWORD \
  WANAFPAY_OPERATOR_PASSWORD WANAFPAY_CUSTOMER_AUTH_SECRET

exec java -jar target/wanafpay-backend-0.1.0-SNAPSHOT.jar \
  --server.address=127.0.0.1 \
  --server.port=8081 \
  --spring.profiles.active=local-auth,local-otp,local-onboarding,local-ledger