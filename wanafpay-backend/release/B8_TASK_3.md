# WanafPay B8 Task 3 · Partner certification and release

**Release decision — Hold.** The four local simulator routes passed. The latest backend still opens simulated customer wallets, issues simulated FX quotes and handles domestic and cross-border transfers through simulator endpoints. A real-money pilot needs partner integrations and evidence from the actual sandbox accounts.

## Baseline evidence

| Check | Result |
|---|---|
| Local transfers | TZ → TZ, AE → AE, TZ → AE and AE → TZ passed |
| Wallet concurrency | Both markets passed duplicate posting, competing holds and opposite transfers |
| Cross-border returns | TZ → AE after delivery and AE → TZ before delivery passed |
| Recovery | The pending transfer and hold survived a backend restart against the same test database |
| Access and replay | Staff access, duplicate submission and settlement replay checks passed locally |
| Local status readings | p95 408.1 ms, max 449.2 ms, 40 requests, four workers |
| Partner sandbox, closed pilot and production | Pending |

## 1. Partner sandbox certification

Obtain the integration pack and test accounts from Selcom and the selected UAE partner. For each direction, confirm who debits, who pays out, how the partners settle, which payout channel is enabled, and who can confirm a return. Record the details using the partner's own terminology.

Use the checklist below to scope the implementation with the two partners.

| Capability | Evidence needed |
|---|---|
| Access and test wallets | Sandbox endpoint, authentication instructions, test account IDs and test funding procedure |
| Local movement | Tanzania wallet funding and local payout, UAE wallet funding and local payout, and the payout method each account supports |
| Cross-border movement | Both supported directions, quote and fee terms, send and receive identifiers, final delivery confirmation, any intermediary and its role |
| Status and retries | Inquiry contract, provider idempotency rules, webhook verification and status mapping |
| Settlement and returns | Reconciliation files or API, cutoffs, fees, how failed payments are investigated and how return evidence is reported |

Use partner documentation and sanitized sandbox examples to implement adapters, quote and status mapping, webhook verification, and statement ingestion. WanafPay support owns the customer investigation and tracks the WanafPay transfer ID alongside each provider reference. The partner that holds the funds supplies authoritative status and evidence of any return.

Run the four route cases in `partner_certification.csv` with partner-approved low amounts. Add rows for retry with the same reference, a timeout followed by inquiry, a delivered payment replay, and returns before and after delivery where the partner supports them. For each successful transfer, match the intended recipient credit, sender debit and fees to partner evidence and the ledger. Obtain dated confirmation per route from the relevant partner or partners. Record unsupported capabilities explicitly and keep those routes or features closed.

## 2. Closed pilot

Start only for approved routes after engineering, finance and operations review the partner evidence and confirm the applicable release approvals. Record the named participants, funded balances, active routes and approved limits in a restricted pilot record.

- Give a small invited cohort access and use agreed per-transfer and aggregate limits.
- Review funding, payout, FX and settlement entries against partner records at the agreed cadence. Assign every difference an owner and a resolution deadline.
- Track pending age, success and return rates, reports of duplicate payment, and reconciliation differences by route.
- Pause the affected route on a suspected duplicate, unexplained difference, or breach of the agreed limits. Continue status inquiries and reconcile in-flight transfers. Use the original transfer and partner references when investigating or retrying.
- Record the pilot window, volumes, incidents and reconciliation outcome. Obtain the go/no-go decision before widening access.

## 3. Production rollout

Before enabling traffic, verify the release build and Flyway version against staging, test restore from backup, confirm secret and webhook configuration, and verify that simulator endpoints cannot process production transfers. Confirm a named owner for partner escalation, application incidents and settlement reconciliation.

Enable one approved route at a time with low limits. Review ledger and partner evidence after the first transfers and before expanding. If the route must be withdrawn, disable new submissions, keep inquiry and reconciliation running, and resolve existing holds or returns with the partner. A deployment rollback and a funds return are separate actions and each needs its own recorded evidence.

## Evidence handling

Use sanitized references or links to restricted evidence. Keep credentials, signing keys, customer identity documents and unredacted account data out of the CSV, application logs and repository.
