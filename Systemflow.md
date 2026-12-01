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