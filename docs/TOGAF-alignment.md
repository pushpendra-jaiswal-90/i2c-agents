# Invoice-to-cash architecture review

See the [T1 architecture revision and isolated preview](TOGAF-T1.md) for the follow-up controls and deployment instructions.

**Decision · Hold the T1 pilot gate.** The working tree implements much of the V2.1 and practice capability map and some later infrastructure. The running installation is an earlier demo. The next milestone is an isolated shadow run with verified isolation and zero unattended writes.

Reviewed 19 December 2026 against C&S Capital’s *Invoice-to-cash: TOGAF ADM architecture*, 18 December 2026, pp. 1–30. Evidence covers the current working tree, including uncommitted files, a disposable PostgreSQL build, and read-only checks of the running Docker environment. HEAD 909225b alone does not reproduce the reviewed source. No deployment, charge, customer contact or live pilot was performed.

## What is actually running

| Check | Running instance | Fresh build |
|---|---|---|
| Data | PostgreSQL, two companies and 104 invoices. Files support intake and output. | Disposable PostgreSQL test records, separate from the running instance. |
| Isolation | Zero policies named tenant_isolation. The existing application can still perform access checks. | 62 tenant_isolation policies after migration. Company-scoped API tests passed. Policy count alone cannot establish isolation. |
| Platform | No schema_migrations, tenant_policy, practice_bills, app_users, model_calls or module_payments tables found. | Migrations and tests exercised the new platform. Several source files, including the trust and policy implementations, are untracked. |
| Channels | Marketplace, audit and personal voice tables exist. Voice worker, direct email, billing token and I2C OIDC issuer settings were absent. | Synthetic voice generation, browser controls, local identity and connector stand-ins tested. No provider settlement or external delivery tested. |

The PDF uses a simulated distributor with about 7,100 invoices, 2,750 payments and a held-out set of 549 payments, plus three practice firms (pp. 1, 3–5). Its 99.80% precision and 90.4% automation describe that evaluation. Neither the local data nor the test counts below reproduce it.

## Requirements traceability · pp. 29–30

| ID | Assessment | Evidence and remaining work |
|---|---|---|
| R1 · Controlled posting | Partial | [CashApp](../scala/agents/src/main/scala/CashApp.scala) invokes [Trust](../scala/agents/src/main/scala/Trust.scala) before automatic matching. [ErpAr](../scala/erp-ar/src/main/scala/ErpAr.scala) is the application writer. A separate processor path below needs the same policy decision. |
| R2 · Precision | Unproven | [EvalGate](../scala/agents/src/main/scala/EvalGate.scala) implements 99.5% precision, 98.5% lower bound and 70% automation. A non-strict run can print PASS for a small sample. Only sufficient samples qualify for stored approval. No comparable report was reproduced. |
| R3 · Audit | Partial | [Platform](../scala/agents/src/main/scala/Platform.scala) creates chain and verification functions. [Background](../scala/api/src/main/scala/Background.scala) writes local anchors. Verify mutation protection, immutable external retention and reconciliation of pre-migration entries. |
| R4 · Permission coverage | Partial | [GovernanceSpec](../scala/api/src/test/scala/GovernanceSpec.scala) scans TargetApi source. [Access](../scala/api/src/main/scala/Access.scala) also has a broad legacy GET rule. Include legacy routes, public tokens, administration and billing in one deny-by-default route inventory. |
| R5 · Second approval | Partial | [Policy](../scala/agents/src/main/scala/Policy.scala) and [Unapplied](../scala/agents/src/main/scala/Unapplied.scala) check the proposer. Tightening can apply immediately. Document exceptions and compare immutable identities across sign-in methods. |
| R6 · Owner | Partial | [Users](../scala/agents/src/main/scala/Users.scala) and Access define owner and individual roles. Owner self-approval is policy-dependent. Marketplace writes have legacy role checks without corresponding new-role mappings. Test owner, individual and partner separately. Paid access remains independent. |
| R7 · Practice | Substantial in source | [Six practice views](../web/app/t/[tenant]/practice/page.jsx), [fee matching, TDS and promises](../scala/agents/src/main/scala/Practice.scala) exist. Verify role-specific entry and the three-firm benchmark. Optional voice synthesis extends the model-free practice design. |
| R8 · Isolation | Partial | [Db](../scala/agents/src/main/scala/Db.scala) sets scope and [Rls](../scala/agents/src/main/scala/Rls.scala) installs policies. Setup can fall back to application checks. Audit shared marketplace tables, background jobs and practice access to legacy enterprise reads. |
| R9 · Model privacy | Partial | [ModelGateway](../scala/agents/src/main/scala/ModelGateway.scala) handles redaction, allowed providers, budget and fallback. [Voice](../scala/api/src/main/scala/Voice.scala) uses a separate local worker with encrypted samples and consent. Test all egress paths with synthetic identifiers and define voice retention and key rotation. |
| R10 · Live integrations | Partial | [Connectors](../scala/agents/src/main/scala/Connectors.scala) includes SFTP, bank API and SAP paths. OIDC and SCIM have local tests. Require a pilot bank, identity provider and ERP reconciliation including SAP document confirmation. |
| R11 · Pilot outcomes | Open | No customer shadow-run dataset, adjudicated outcomes, security sign-off or exception-specific performance report was available. |
| R12 · Practice sending | Partial | Email drafts, WhatsApp handoff, audio sharing and manual confirmation exist. Practice delivery receipts, managed sending, retries and native WhatsApp voice-note delivery remain unverified. |

## Highest-priority findings

1. **A new pilot can start with automatic posting enabled.** Policy.defaults sets cash application to auto. [Settings.default](../scala/agents/src/main/scala/Detection.scala) enables automatic posting. The evidence check is applied on raising autonomy. EvalGate writes a null tenant and looks up any recent passing report. Start new non-demo firms in shadow. Require evidence for the same company, exception class, model and policy revision. A passing run for one customer must never authorize another customer.
2. **A single ledger writer does not guarantee a single decision path.** [PaymentRequests.postToInvoice](../scala/agents/src/main/scala/PaymentRequests.scala#L336) constructs a deterministic processor match and calls CashApp.post directly. The gateway still checks balances and authorization. The seven-control evaluation in CashApp.process is separate. Cover exact captures, excess amounts, retries, freeze, kill switch and shadow with tests proving no uncontrolled ledger write. This observation concerns processor captures, not evidence of a model directly posting.
3. **Release controls do not cover the complete application.** GovernanceSpec uses text checks for selected imports and SQL and a route scan for TargetApi. The PDF specifies syntax-tree enforcement and comprehensive permission coverage (p. 25). Add a clean-checkout CI build, an exhaustive route matrix and direct negative tests across company, edition, role and purchased module. Refuse production startup if required isolation is missing.
4. **Collections has two promise clocks.** [FollowUpPolicy](../scala/api/src/main/scala/FollowUpPolicy.scala) treats an earlier promised date as missed immediately. Practice uses a two-day grace window. The PDF specifies two days (p. 7). Apply a single policy to the dashboard, reminders, risk and forecast. Test the due date and the next three days.
5. **The physical design has changed.** The PDF names Python/FastAPI, TypeScript and per-tenant SQLite for its baseline. This repository uses Scala/JVM, Scala.js with JSX, PostgreSQL, Rust and MCP services. PostgreSQL and MCP advance parts of the target. Document trust boundaries, posting ownership, the runtime roles, connection limits and deployment topology. An in-process scheduler and local write locks still require multi-instance testing.

## Work packages and release sequence · pp. 21–26

| Gate | Evidence now | Exit evidence to collect |
|---|---|---|
| T1 · WP1 bank and ERP, WP2 identity, WP3 data, WP4 shadow | Connector paths, local identity tests, PostgreSQL migrations and RLS available | Clean reproducible deployment, customer bank and SAP test, identity lifecycle, fail-closed isolation, customer-labelled shadow replay and security review. Require zero unattended postings during shadow. |
| T2 · WP5 operations, WP6 scale, WP8 practice | Audit anchors, outbox, retry code, [restore script](../scripts/restore-test.sh), practice workflows | Agreed recovery objectives, timed restore, alert delivery and on-call ownership, durable job execution, duplicate prevention under two workers, practice bill PDFs, bank feed, real 26AS format and provider receipts. |
| T3 · WP7 currencies and ERPs, WP9 tools | Multi-currency amounts and scoped MCP tools already exist | End-to-end currency and FX reconciliation, additional ERP, tool-level contract tests and evaluation gates by capability. |

## Commercial scope and architecture decisions

The PDF describes enterprise AR and professional practice editions. AP, financing, subscription billing and personal voice profiles extend its scope. Keep one repository and distinguish three independent decisions.

- **Purchase** determines whether AR, AP, both or neither are active. The current [billing implementation](../scala/api/src/main/scala/Billing.scala) assumes one subscriber per deployment and database. Multiple independent subscribing firms sharing a database would require an explicit subscriber ID before rollout. See [billing setup](../README.md#paid-access).
- **Edition** determines which workflows the company uses. A CA’s fee work is AR. Practice-only staff do not automatically gain AP authority when the firm buys AP.
- **Role and company membership** determine actions within those workflows. A paid module grants no approval authority. Add AP-specific separation of duties for vendor changes, payment approval, release and refinancing. Define how a funder, supplier and buyer evidence consent.

Record a Phase H decision for the AP product boundary and voice processing. Keep routine practice matching independent of the optional speech worker. The billing adapter must verify payments externally. Checkout URLs and a trusted settlement endpoint alone cannot collect or verify money.

## Verification performed

- Production Next.js build and Scala.js link passed. Tests covered the agents, API, web client, gateway and ERP-AP projects. Of 56 distinct tests, 55 passed in the combined runs and the one skipped SCIM test passed in a separate JVM against disposable PostgreSQL.
- Workspace and OIDC end-to-end smoke tests passed. Browser tests covered neither module, AR only, AP only, both modules, marketplace navigation and reminder preparation. API tests covered refunds, expiry, duplicate settlement, company boundaries, practice reminders and approval paths. The local speech test used synthetic audio.
- Local connector tests exercised an SFTP server, bank API and WhatsApp stand-ins. These results do not establish live integration, model performance, disaster recovery, full tenant isolation or the PDF’s separate 72-test release gate.
