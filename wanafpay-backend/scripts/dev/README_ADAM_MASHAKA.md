# Test customer: Adam Mashaka (local development only)

| | |
|---|---|
| Name | Adam Mashaka |
| Phone | +255767939809 (Tanzania) |
| Email | mashakaadam123@gmail.com |
| PIN | 123456 (change with `ADAM_PIN=xxxxxx`) |
| Customer id | 5eed0a1d-a7a0-4d00-8000-255767939809 |
| Wallet reference | 5eed0a1d-a7a0-4d00-8001-255767939809 |
| Status | phone verified · KYC approved · wallet ACTIVE (TZS, SELCOM, simulated) |
| Money | TZS 1,550,000 topped up; TZS 350,000 in pockets (Emergency 100,000, Ada ya shule 250,000) |
| Profile placeholders | born 1990-01-01, male, NIDA `DEV-SEED-0001`, Dar es Salaam, BUSINESS — edit in the .sql |

## Backend / database
1. Copy `src/main/resources/db/migration/V24__create_customer_profiles.sql` and `scripts/dev/` into the backend.
2. `docker compose up -d postgres`, then `./start.sh` once so Flyway applies V24 (then you can stop it).
3. `scripts/dev/seed_customer_adam_mashaka.sh`

Safe to run again: it adds nothing twice and only resets the PIN. The ledger is append-only,
so the top-ups stay forever in that database; to start clean, drop the local database volume.
The TZ limit policies it adds (only if none exist): domestic and abroad up to TZS 5,000,000
with review from TZS 400,000; cash-out up to TZS 3,000,000; merchant payment up to TZS 5,000,000.

## App
`flutter run --dart-define=DEV_ACCOUNT=adam` (add `--dart-define=DEV_PIN=xxxxxx` if you changed it).
The app opens on the PIN screen already signed in as Adam, verified, wallet active, and greets him by name.
Debug builds only; ignored in release builds.
