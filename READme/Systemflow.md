| Party | Role in the design |
|---|---|
| **WanafPay** | Owns the app, merchant dashboard, developer API and transaction records. It sends instructions to the partners, shows balances and transfer status, and reconciles its ledger against partner records daily. |
| **Selcom in Tanzania** | Issues and holds customers’ TZS wallets and Tanzanian merchant balances. It executes the Tanzanian side of transfers. |
| **UAE wallet partner** | Issues and holds customers’ AED wallets. It executes the UAE side of transfers and supports the planned local funding and withdrawal flows. |
| **FX desk and TerraPay** | The FX desk provides the exchange-rate quote. The two wallet partners are intended to transfer directly, with TerraPay as the proposed backup route. |


| Part | Technology | What it handles |
|---|---|---|
| **Core backend** | **Java + Spring Boot** | Wallet operations, payment routing, FX quotes, fees, reconciliation, and integrations with Selcom, the UAE partner and future banks. |
| **Database** | **PostgreSQL** | The double-entry ledger, transfer states, partner references and audit history. Under the initial partner model, WanafPay’s ledger mirrors the confirmed movements of the partners that hold the funds. |
| **Mobile app** | **Flutter + Dart** | One Android and iOS app for onboarding, wallets, transfers, receipts and cash-out. |
| **Web dashboards** | **Vue 3 + TypeScript** | Merchant, developer and support dashboards, including sandbox credentials and transaction tracing. |
| **Analytics** | **Python when needed** | Reporting and analysis from a reporting copy of the data. |


# PHASES 
| Workstream | Technology | Phases | Tasks |
|---|---|---:|---:|
| Backend and payment API | Java, Spring Boot, PostgreSQL | 8 | 24 |
| Reporting and data analysis | Python and read-only reporting data | 3 | 9 |
| Web frontend | Vue 3 and TypeScript | 5 | 15 |
| Mobile application | Flutter and Dart | 5 | 15 |
| **Total** | | **21** | **63** |

# Backend · 8 phases, 24 tasks

| Phase | Task 1 | Task 2 | Task 3 |
|---|---|---|---|
| **B1 · Foundation** | Set up Spring Boot, PostgreSQL and migrations | Define the OpenAPI contract and common error responses | Set up authentication, access controls and audit logging |
| **B2 · Customer onboarding and risk** | Build registration, OTP, PIN and account recovery | Route KYC and wallet creation by country of residence | Implement verification tiers, transaction limits and risk review |
| **B3 · Wallet and ledger** | Build the double-entry ledger that mirrors partner movements | Implement balances, holds, pockets and transaction history | Prevent duplicate postings and verify balance consistency under concurrent requests |
| **B4 · Partner integrations and local payments** | Build the Selcom and UAE partner adapters and simulators | Implement top-up and cash-out in each market | Implement **TZ → TZ** and **UAE → UAE** transfers |
| **B5 · Cross-border transfers** | Build FX quotes, expiry and fee disclosure | Implement **TZ → UAE** and **UAE → TZ**, with TerraPay fallback where confirmed | Track both partner references, query pending transfers and confirm deliveries and returns |
| **B6 · Merchant payments and developer API** | Build merchant verification, staff roles and payout settings | Build checkout, QR, payment links, invoices and refunds | Deliver merchant settlement, signed webhooks and sandbox/live API credentials |
| **B7 · Finance and support** | Reconcile partner balances, transactions, fees and settlement records | Build support cases, transaction tracing and reconciliation exceptions | Add notifications, receipts and controlled adjustment approvals |
| **B8 · Live verification and release** | Run all four routes against partner test accounts with low limits | Verify duplicate prevention, returns, security, performance and recovery | Complete partner certification, closed pilot and production rollout |


# Reporting and data analysis · 3 phases, 9 tasks

| Phase | Task 1 | Task 2 | Task 3 |
|---|---|---|---|
| **R1 · Reporting data** | Set up read-only access to reporting data | Define datasets for transfers, fees, settlement and exceptions | Validate completeness, freshness and currency handling |
| **R2 · Business and finance reports** | Build daily transaction and transfer-route summaries | Build fee revenue, merchant settlement and reconciliation exception reports | Publish authorised report views and CSV exports |
| **R3 · Operational analysis** | Measure delivery times and the percentage delivered within five seconds by route | Analyse pending transfers, failures and returns by partner | Schedule reports and verify totals against finance records |

# Web frontend · 5 phases, 15 tasks

| Phase | Task 1 | Task 2 | Task 3 |
|---|---|---|---|
| **W1 · Foundation and access** | Build the responsive Vue layout and shared components | Connect sign-in, sessions and permissions to the API | Set up Kiswahili and English and accessible form patterns |
| **W2 · Merchant portal** | Build onboarding, verification status and staff management | Build QR, links, invoices, checkout and refund screens | Build transaction history, payout settings and settlement views |
| **W3 · Developer portal** | Build developer registration and sandbox credentials | Publish API examples and webhook testing tools | Build production access requests and credential management |
| **W4 · Operations and finance** | Build transaction tracing by WanafPay ID and partner reference | Build support cases, risk reviews and approval screens | Display reconciliation, fees and operational reports |
| **W5 · Web release** | Connect all role-based flows to the integrated backend | Verify accessibility, responsiveness and translations | Complete merchant, developer and staff acceptance testing |

# Mobile application · 5 phases, 15 tasks

| Phase | Task 1 | Task 2 | Task 3 |
|---|---|---|---|
| **M1 · Foundation and onboarding** | Set up Flutter for Android and iOS with Kiswahili and English | Build registration, OTP, PIN and recovery | Build country-based KYC and wallet activation |
| **M2 · Wallet and everyday payments** | Build the wallet home, balances and pockets | Build top-up and cash-out flows | Build QR and payment link flows, history and receipts |
| **M3 · Domestic transfers** | Build recipient lookup and confirmation | Connect **TZ → TZ** and **UAE → UAE** transfers | Show fees, transfer status and receipts |
| **M4 · Cross-border transfers** | Build the AED/TZS quote screen with fees and expiry | Connect **TZ → UAE** and **UAE → TZ** transfers | Show pending, delivered and refunded states with a transaction ID for support |
| **M5 · Mobile release** | Verify behaviour on slow networks, interrupted sessions and repeated taps | Complete device testing and closed-pilot acceptance | Prepare and submit Android and iOS releases |