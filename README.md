# I2C agents: AR + AP prototype, multi-tenant, any bank format

See the [T1 architecture revision and isolated preview](docs/TOGAF-T1.md) for the follow-up controls and deployment instructions.

A working slice of the invoice-to-cash architecture, extended to accounts payable. Two tenants share one deployment:

- **acme-us**, a US seller paid by ACH lockbox (BAI2 + EDI 820).
- **acme-in**, an Indian seller paid over NEFT, RTGS, IMPS, UPI and SWIFT. It pays its own vendors the same ways.
- **synth-in** (optional, `agent synth`): a generated Indian distributor with 2,000 customers, 24 months of history,
  about 98,000 invoices and 1,500 receipts in four bank files, for testing at volume.

**Paid access** requires a current payment period for each module. A fresh install, an upgrade without imported payments and a demo sign-in all start without module access. See [billing setup](#paid-access) before starting a workspace.

New companies are set up from the console (**Onboard a company**) or the API.

```
Browser ── Next.js console (plain JavaScript) ── Scala.js client ──▶ Scala API ──┐ reads Postgres; runs the agents below
                                                                                 ▼
Scala agents ──X-Agent-Id, X-Tenant-Id──▶ Scala MCP gateway ──▶ Rust  bank-remittance  every statement / notification format
 cash run | invoice render | ap ...       tool scopes, tenant   ├─▶ Rust  scoring          matcher; churn and credit scorecards; order decisions
                                          isolation, approval   ├─▶ Rust  payments         pain.001, bank bulk files, pain.002
                                          gates per currency,   ├─▶ Rust  documents        GST, e-invoice JSON, per-tenant templates
                                          run trace             ├─▶ Scala erp-ar           open AR, payer resolution, cash posting, customer features, orders
                                                    │           └─▶ Scala erp-ap           payables, payment runs, payment status
                                              PostgreSQL  (tenant_id on every row)
```

| Part | Language | What it does |
|---|---|---|
| `rust/compute-mcp` | Rust, `rmcp` | One binary, four MCP servers (`SERVER=bank-remittance\|scoring\|payments\|documents`) |
| `scala/erp-ar`, `scala/erp-ap` | Scala 3, Java MCP SDK on Jetty | The ledgers, with idempotent and dry-run writes |
| `scala/gateway` | Scala 3 | Per-agent tool scopes, tenant checks, approval thresholds per currency, `run_trace` |
| `scala/agents` | Scala 3, Java MCP SDK client, Anthropic Java SDK | Seed data, synthetic data generator, Cash Application, Invoicing, AP Payments, Credit Risk, bank simulator, evaluation |
| `scala/api` | Scala 3 on Jetty | JSON API for the console. Reads are SQL filtered by tenant; every change runs the agent code through the gateway |
| `scala/shared` | Scala 3, compiled to JVM and JavaScript | The API's request and response types, money formatting and validation rules, used by both sides |
| `scala/web-client` | Scala.js | The browser's binding to the API, emitted as an ES module into `web/lib/i2c/` |
| `web` | Next.js 16, React 19, plain JavaScript | The operator console and the admin console (`/admin`). No TypeScript anywhere: `.jsx` and `.js` files, `jsconfig.json`, no `tsconfig` |
| `rust/i2c-cli` | Rust, `clap` | `i2c`, the command line for the same API: tenants, receipts, customers, orders, payables, onboarding and admin |

There is no Python in the running system. It comes back only for model training (ONNX export), where its libraries
are the best option. All MCP traffic uses the 2026-07-28 protocol over Streamable HTTP.

## Banks: what "integrated" means here

Banks connect through standard message formats, not per-bank code. Each tenant bank account records its channel
and payment format (`tenant_bank_accounts`).

| Direction | Formats built and tested |
|---|---|
| Receipts and statements (in) | ISO 20022 camt.052, camt.053 and camt.054, with structured remittance and TDS (`TaxAmt`). ISO 20022 pacs.008 for incoming cross-border SWIFT payments (CBPR+). SWIFT MT940/MT942 and MT103 (UETR, `:71F:` charges). UPI and bank API JSON notifications (Razorpay, Razorpay virtual accounts, Cashfree, NPCI-style UPI callbacks, bank credit alerts; field maps in `rust/compute-mcp/profiles`, your own in `config/event-profiles`). Indian bank CSV/TSV exports (HDFC, SBI, ICICI and Axis column names are auto-detected; other banks use a profile in `config/bank-profiles`). BAI2 and EDI 820. |
| Payments (out) | ISO 20022 pain.001.001.09, with NEFT, RTGS, IMPS and UPI as local instruments, IFSC as clearing ID, and BIC and IBAN for SWIFT. Bank bulk-upload CSV for banks without pain.001. |
| Payment status (in) | pain.002 (ACSC, RJCT with reason codes, UTR). Banks that send no pain.002 are covered by matching statement debits. |
| Collect (in) | UPI intent link and QR code printed on every INR invoice. Virtual accounts resolve the payer. |
| Validation | IFSC, BIC, IBAN (mod 97), UPI VPA and Indian account numbers, checked before a payment file is built. |

Channels recorded per account are `h2h_sftp`, `bank_api`, `swift_service_bureau`, `upload` and `account_aggregator`.

**What is not live:** the prototype writes payment files to `data/outbox/<tenant>/` and receives payments through
signed webhooks and `data/inbox/<tenant>/` (see Payment detection). Connecting a real bank or provider needs its
onboarding: an H2H SFTP account and PGP keys, API credentials (for example HDFC, ICICI or Axis corporate APIs), a SWIFT
service bureau, or a UPI PSP merchant account whose webhook points at your endpoint. No parser or agent code changes.

## Payment detection

Payments are picked up by themselves, from every source, and matched as they arrive.

| Source | How it arrives | Read as |
|---|---|---|
| UPI provider | Signed webhook `POST /api/intake/<tenant>/<channel>` (Razorpay `X-Razorpay-Signature`, Cashfree `x-webhook-signature`) | Provider's JSON through its field map |
| Bank API (India) | Signed webhook, `X-I2C-Timestamp` + `X-I2C-Signature: sha256=HMAC(secret, ts + "." + body)` | Credit alert JSON (`bank-api` map, or your bank's) |
| International (SWIFT) | Signed webhook or the inbox | pacs.008, camt.054, MT103 |
| Statements | A file dropped into `data/inbox/<tenant>/` (H2H SFTP, service bureau) | camt.052/053, MT940/942, bank CSV/TSV, BAI2 |
| Upload | Console Bank files page, `i2c bank upload` | Any of the above |

- **Format by content.** The file name does not matter. Unreadable input is refused at once (422 for a webhook, an
  error for an upload) and recorded, never silently skipped.
- **Counted once.** Each sighting is reduced to keys (UTR, UETR, bank reference, each with currency and amount). A UPI
  webhook now and the end-of-day statement tonight are one payment: the second source is added to it and marks it
  confirmed by statement; it is never matched or posted twice. A provider retrying the same webhook gets 200 `duplicate`.
- **Signed and replay-proof.** Each channel has its own secret. Wrong signatures and requests older than five minutes
  are refused with 401 and recorded. Rotating a secret needs the admin token and is audited (the secret itself never is).
- **Auto mode, per company.** On (default): matches of an auto-post type at or above the confidence threshold (default
  0.90) post by themselves; the rest wait for review. Off: everything is still detected and matched, then waits as
  `suggested` until a person confirms it. Either way, amounts above the gateway limit need a named approver.
- **Audit trail.** Every message received or refused, every payment detected or seen again, every match with its
  confidence and the rule that applied, every posting, approval and confirmation, and every change to auto mode (who,
  when, before and after) goes to `audit_log`, which the database keeps append-only.

```bash
docker compose run --rm agent intake channels --tenant acme-in            # webhook endpoints per channel
docker compose run --rm agent intake simulate --tenant acme-in --channel razorpay      # a signed test UPI payment
docker compose run --rm agent intake simulate --tenant acme-in --channel swift         # an incoming pacs.008
docker compose run --rm cli -t acme-in payments                           # what was detected, and what happened
docker compose run --rm cli -t acme-in automode --auto off # or --threshold 0.95; audited
docker compose run --rm cli -t acme-in confirm CASE-acme-in-...   # post a suggested match
docker compose run --rm cli -t acme-in audit --limit 30
```

In the console: **Detected payments** (auto mode switch and threshold, payments with their sources, received messages,
channels, audit trail). Files that were already in an inbox when detection started (the demo data, synthetic tenants)
are a baseline: `cash run` still reads them, and detection reacts to what arrives afterwards.

## Workspaces and authorization

Each CA practice or enterprise has its own deployment, PostgreSQL instance, private network and file directory. Within a workspace, each client company is identified by the existing `tenant_id`. Use a different Compose project name, hostname, port, database password and credentials for each workspace. A company filter controls access inside a firm. It does not create a separate database for each client.

### Individual CA

Generate credentials once for a **new** workspace. Save the key in a password manager. The key opens every client company in this workspace, so never share it across practices.

```bash
umask 077
(set -C; printf 'I2C_NAME=Priya Shah\nI2C_KEY=%s\nI2C_DB_PASSWORD=%s\n' "$(openssl rand -hex 32)" "$(openssl rand -hex 32)" > "$HOME/.i2c-priya.env")
docker compose --env-file "$HOME/.i2c-priya.env" -p priya up -d --build
```

Open http://localhost:3000, enter the value of `I2C_KEY`, then choose **Onboard a company**. You can work across clients, confirm matches, approve your own drafts and release payments. You still review financial approvals explicitly. No extra accounts, admin token or repeated name entry are required.

### Enterprise

Use `I2C_USERS` instead of `I2C_KEY`. In a separate private env file, put the JSON array on one line, using a fresh `openssl rand -hex 32` for each placeholder. Assign one identity per person. Company IDs can be assigned before onboarding.

```dotenv
I2C_PORT=3001
I2C_DB_PASSWORD=<database-password>
I2C_USERS='[{"name":"Anita","role":"manager","companies":["*"],"key":"<key1>"},{"name":"Dev","role":"operator","companies":["north"],"key":"<key2>"},{"name":"Mira","role":"approver","companies":["north"],"key":"<key3>"},{"name":"Ravi","role":"treasury","companies":["north"],"key":"<key4>"}]'
```

Run `docker compose --env-file "$HOME/.i2c-firm.env" -p firm up -d --build`. The API rejects missing or mixed offering configuration, duplicate keys and duplicate user names. Use the same env file and project for subsequent commands. Keep credentials out of the shell environment when switching projects because exported variables override env files. Remove or rotate keys and recreate the API service to revoke access. Avoid reusing a key for another identity.

| Role | Allowed within assigned companies |
|---|---|
| viewer | Read records and audit history, preview templates, check hypothetical orders |
| operator | Viewer actions plus bank uploads, cash processing, match confirmation, proposals, reconciliation, risk scoring and order decisions |
| approver | Viewer actions plus receipt and payment approvals and credit overrides |
| treasury | Viewer actions plus posting approved receipts and releasing approved payments |
| manager | Viewer actions plus bank accounts, imports, settings, secret rotation, scoring and template publication. Only a manager with `["*"]` can create companies |

The browser uses a 12-hour opaque HttpOnly session held by one Next.js process. Restarting it signs users out. For remote use, terminate HTTPS on a dedicated hostname, preserve the Host header and set `I2C_SECURE_COOKIE=true`. The CLI and API accept `Authorization: Bearer <key>`. Set `I2C_KEY` in the standalone CLI environment or `I2C_CLI_KEY` for a Compose enterprise CLI invocation. The server supplies actor names regardless of legacy `--by` values.

Only the web port is published, bound to loopback. Keep Docker access, internal services and the direct agent CLI restricted to trusted infrastructure operators. They have database access outside the console role checks. Platform administration uses a separate optional `I2C_ADMIN_TOKEN`. Bank callbacks continue using signed webhooks.

### OAuth / OIDC single sign-on

You can enable generic OIDC / OAuth 2.0 (Authorization Code + PKCE `S256`) for Google, Microsoft Entra ID, Okta, Auth0, or Keycloak. It runs alongside `I2C_KEY` / `I2C_USERS` so the CLI, API, and local logins keep working (or alone without workspace keys). The Next.js server completes the OAuth redirect flow, and the Scala API cryptographically verifies every JWT (`RS256` or `ES256`, issuer, audience, expiry, JWKS) and enforces an explicit allowlist (default deny).

Register `<your-origin>/api/auth/callback` (e.g. `http://localhost:3000/api/auth/callback`) as a redirect URI with your identity provider, then set:

```dotenv
I2C_OIDC_ISSUER=https://accounts.google.com
I2C_OIDC_CLIENT_ID=<your-client-id>
I2C_OIDC_CLIENT_SECRET=<your-client-secret>
I2C_OIDC_USERS='[{"email":"anita@firm.com","role":"manager","companies":["*"],"name":"Anita"},{"domain":"firm.com","group":"i2c-approvers","role":"approver","companies":["north"]},{"domain":"firm.com","role":"viewer","companies":["north"]}]'
```

Each rule in `I2C_OIDC_USERS` requires `role` (`manager`, `operator`, `approver`, `treasury`, `viewer`), `companies` (`["*"]` or company IDs), and at least one matcher: `sub`, `email`, `domain`, or `group` (combined with AND when multiple matchers appear on one rule). When multiple rules match, the most specific wins (`sub` > `email` > `domain` + `group` > `group` > `domain`). Email and domain rules require `email_verified: true` unless `I2C_OIDC_REQUIRE_EMAIL_VERIFIED=false` (useful for Entra ID tokens that omit it).

Optional settings: `I2C_OIDC_AUDIENCE` (defaults to `I2C_OIDC_CLIENT_ID`), `I2C_OIDC_JWKS_URL` (overrides discovery), `I2C_OIDC_GROUPS_CLAIM` (default `groups`), `I2C_OIDC_REDIRECT_URI` (recommended behind a reverse proxy), `I2C_OIDC_SCOPES` (default `openid profile email`; add `offline_access` to enable silent token refresh), `I2C_OIDC_LABEL` (button label, auto-inferred for Google/Microsoft/Okta/Auth0), `I2C_ALLOW_KEY_LOGIN=false` (disable workspace-key form in the browser while keeping Bearer keys for CLI/API), and `I2C_OIDC_ALLOW_INSECURE=true` (local non-HTTPS test IdPs only).

**Upgrading an existing installation**. Keep the existing project name, database password and database volume. Back up PostgreSQL first. Set `I2C_DATA_DIR=./data` to retain the original file location, or move files to a dedicated directory before startup. New projects default to `./data/<project>/`. Never point two deployments at the same directory. The examples below use paths relative to the workspace data root.

## Payment requests, settlement and cross-border routes

**Request payment on an invoice.** From the invoice list (*Request payment*), the **Payment requests** page or
`i2c request create`. The request offers every mode that is legal and available for that payer, currency and amount:
UPI intent and QR, virtual account, NEFT/RTGS/IMPS, SEPA (Instant), SWIFT (OUR charges, purpose code for India),
rupee vostro (SRVA), CIPS, and card or local collection through each connected processor (Razorpay, Cashfree, PayU
for acme-in; Stripe, PayPal, Adyen for acme-us; more by adding a JSON profile in `config/processor-profiles/`).
The payer gets a link to a public pay page (`/pay/<tenant>/<token>`).

**Payment and settlement status.** Payment status follows the invoice: `compliance_review`, `open`, `partially_paid`,
`paid`, `expired`, `cancelled`, `refunded`. Settlement status follows the money: `none`, `pending` (captured at the
processor), `settled` (processor payout, fees shown) and `in_bank` (the payout credit was found in a bank statement by
UTR or processor name, during `cash run`). Processor webhooks arrive signed at `POST /api/collect/<tenant>/<processor>`
and are deduplicated. Cash, cheque or any offline payment can be settled by hand (`i2c settle`), and it is audited.

**Cross-border routes.** `i2c route` and the **Routes** page check a corridor against sanctions regimes (UN, US OFAC,
EU, UK, Switzerland, Japan, Canada, Australia, India), listed parties (by name and by BIC), sanctioned regions, SWIFT
reach, card networks and processor coverage. Verdicts: `available`, `needs_review`, `needs_license`, `prohibited`,
`unavailable`. Examples: US to Russia in USD needs a compliance review (cards and most processors don't serve
Russia; SPFS is prohibited under EU/UK/CH rules and a secondary-sanctions risk otherwise); any payment to a listed
bank such as Sberbank is prohibited; India to Russia in INR can go through a rupee vostro account (SRVA); US to
Iran or Crimea is prohibited unless a license reference is given (then `needs_license`). An indirect route through a
correspondent is never better than `needs_review`, and the engine never suggests hiding the real destination.
A prohibited route can't get a payment request, and the AP payment run leaves out vendors whose route is
prohibited, or needs review until a person records a clearance (`i2c route-clear`). The rules live in
`rust/compute-mcp/rules/corridors.json` (as of 2026-12-18) and can be overridden per key in `config/corridors/`.
This is a screening aid, not legal advice: a compliance officer owns the final call, and the listed-party sample is
not a full sanctions list.

```bash
docker compose run --rm cli route --from US --to RU --currency USD --amount 10000
docker compose run --rm cli route --from IN --to RU --currency INR --amount 500000
docker compose run --rm cli -t acme-in request create INV-IN-1014
docker compose run --rm cli -t acme-in request simulate REQ-... --kind captured    # then settled, bank_credit
docker compose run --rm cli -t acme-in requests
docker compose run --rm cli -t acme-in settle INV-IN-1015 --amount 1000 --method cheque --reference 004512 --by "AR lead"
docker compose run --rm cli -t acme-in route-clear --vendor V-RU --by "Compliance" --note "end user checked"
```

## Run it

Docker Desktop or Compose v2 builds the services. The following starts an isolated demo with sample companies and the bank simulator. Keep these settings out of real workspaces.

```bash
export COMPOSE_PROJECT_NAME=i2cdemo I2C_DEMO=true
export I2C_KEY="$(openssl rand -hex 32)" I2C_ADMIN_TOKEN="$(openssl rand -hex 32)"
docker compose --profile demo up -d --build
open http://localhost:3000
```

Because `I2C_DEMO=true` and the address is localhost, the sign-in page shows **Sign in to demo**, which signs you in with
`I2C_KEY` without typing it. The button never appears in a workspace without `I2C_DEMO=true` or on any other hostname.

### The console

| Page | What you can do |
|---|---|
| Overview | Receipts by status, money received, open receivables, TDS withheld by customers, open deductions, payables and TDS deducted from vendors |
| Receipts | Run cash application, filter by status, open a receipt to see the matched invoices, deductions, TDS and explanation, approve it (named approver), post the approved ones |
| Bank files | See the tenant's inbox and upload a statement (camt, MT940/MT103, UPI JSON, bank CSV/TSV, BAI2). The next cash application run reads it |
| Invoices | Each invoice rendered with the tenant's live template, with GST and a UPI QR code. Download as HTML to print or send |
| Payables | Propose a run, approve it, release it (pain.001 and payment advices), simulate the bank's pain.002, and see each payment settle or fail |
| Templates | Edit the tenant's invoice, credit note, debit note or payment advice template, preview it with a real document, and publish a new version |
| Needs attention | Everything waiting on a person, most urgent first: receipts to approve or review, payment runs to approve or release, rejected payments, held orders (and held orders that only need a higher limit), customers at high churn risk by revenue, balances 60+ days overdue, deductions open over 30 days, TDS to deposit by the 7th, vendors with bills due and unverified bank details |
| Customers | Churn risk and credit risk for every customer, with the reasons and what to do. Filter, search and sort by revenue at risk; 50 per page |
| Customer | 12 months of orders, days to pay now and before, exposure against the limit, the signals behind each score, a what-if credit check for a new order, and the customer's orders with override |
| Orders | New orders with the credit-risk agent's decision (approve, approve with conditions, hold, ask for prepayment), the reasons and conditions. A named person can release or change any hold |
| Bookkeeping | The company's books in TallyPrime or MCSCA against open invoices (AR) and bills (AP): totals and the difference per side, each customer and vendor with its ledger, the bills that do not agree, and the receipt and payment vouchers ready to send. See [Bookkeeping](#bookkeeping-tally-and-mcsca) |
| Onboard a company | Company (GSTIN check digit, PAN inside the GSTIN), bank account, then customers, open invoices, vendors and bills from CSV. Each file is checked in the browser with the import's own rules before anything is sent |

Rendered documents are shown in a sandboxed frame with scripts disabled, because templates are written by tenants.

How the binding works: `scala/shared` holds the API's case classes. The JVM API serialises them with upickle, and the
Scala.js client deserialises the same classes in the browser, so a renamed field breaks the build on both sides
instead of breaking a page. React receives plain JavaScript objects and Promises from `I2C.*` (see
`scala/web-client/src/main/scala/i2c/web/Client.scala`). Money formatting (lakh and crore for rupees) runs in
the same Scala code on the server and in the browser.

### Receivables and payables

Choose a purchased module on the company card. A firm paying for both can switch without changing session. Each has its own overview, attention queue and funding options. User roles still govern operations within a purchased module. Bank files, identity and workspace settings are shared.

### Paid access

One deployment and database represent one subscribing workspace including all of its client companies. Use a distinct database and billing secret per subscriber. The checkout links and payments are independent for AR and AP. The practice fee workflow uses AR. An Owner or individual workspace key cannot grant a subscription.

1. Configure optional hosted checkout links in `I2C_AR_CHECKOUT_URL` and `I2C_AP_CHECKOUT_URL`. Configure a random dedicated `I2C_BILLING_TOKEN` of at least 32 characters on the backend and billing adapter. Keep it out of web configuration.
2. The adapter must verify the provider event, amount, currency, customer, workspace and purchased item. After settlement, post one JSON line per paid product to the private API at `POST /api/billing/settled` with the secret in `X-Billing-Token`. Browser checkout redirects have no authority. The repository does not implement payment capture or a provider-specific adapter.
3. The payload shape is `{"product":"ar","reference":"payment-line-id","start":"2027-01-01T00:00:00Z","end":"2027-02-01T00:00:00Z"}`. Use `ar` or `ap`, whole-second timestamps, inclusive start and exclusive end. Use a new reference per renewal. Replaying the original line is idempotent. Send the same line to `POST /api/billing/refunded` to revoke it. A refunded line stays revoked even on replay. Other paid periods continue independently.
4. Before upgrading a paid workspace, reconcile existing purchases and load their verified periods before opening traffic. Run `bash tests/workspace.sh` against its disposable database for a local test without charging anyone.


In practice edition, **Fees and collections → Follow up** provides email drafts, WhatsApp, manual recordings and optional personal voice previews for overdue fee bills. Confirm the client’s WhatsApp permission first. Copying a draft does not advance the tone. Use **I sent it** after sending. The first reminder is gentle even for old bills. Subsequent reminders depend on confirmed contacts and days late. An open promise or a send within 24 hours pauses reminders. Practice staff retain their practice permissions.

### Collections and AP replies

Open **Collections** in a company. The dashboard shows outstanding invoices and customer credit bands. Filter by AP response or overdue status, or use **Paid history** to review past conversations. The KPIs cover the whole company, independent of filters. Payment timing uses the recorded paid date against the invoice due date for three consecutive 30-day periods. Outreach counts reminders created in the same 90 days with a sender confirmation, provider acceptance or AP response.

1. Select **Review & contact** and inspect the invoice history. Under **Next order risk**, enter a proposed amount in company currency. The existing credit engine evaluates the order without placing it. Missed commitments and unresolved disputes appear separately for human review. Unverified AP replies never change automatic credit decisions.
2. Individual owners and enterprise operators can edit the customer’s AP contact. Saving it closes pending links for that customer. Save an international number and confirm permission before using WhatsApp.
3. Choose **Contact AP**, review the suggested English, Hindi or Hinglish wording, then prepare a reminder. Email can open your mail app. WhatsApp opens a prepared chat. For voice, record and preview up to one minute locally, then choose WhatsApp on the device share sheet or attach the downloaded recording. Verify the recipient and include the private link. Mark external sends manually with **I sent it**.
4. AP can use the private link once within 14 days to propose a payment date, provide a payment reference or report a dispute. Anyone holding it can view the issuer, invoice identifier, due date and balance. No login is required. A reply closes other outstanding links for that invoice. The API checks the current amount, currency and due date. Reconcile payments through the normal bank workflow.
5. Refresh contact history to see the reply. Disabling a link prevents further responses. A sent message cannot be recalled.

Set `I2C_PUBLIC_URL` to the externally reachable HTTPS console origin for your workspace. A localhost link is only useful on that computer. For optional direct email via [Resend](https://resend.com/docs/api-reference/emails/send-email), also set `RESEND_API_KEY` and `I2C_EMAIL_FROM` on the API to a valid sending identity. Recreate the API after configuration. Direct sending requires confirmation and uses the saved contact. All companies in the workspace share that sender. Provider acceptance does not confirm delivery. Check the provider before retrying an unknown or stalled submission. No automatic campaigns or background WhatsApp sends run.

The collections board suggests five tones, from friendly to firm. You can choose a softer preset. Confirmed sends, provider acceptance and AP replies count once per reminder. Age limits escalation. A partial payment since the last contact softens the next reminder. Promises and recent contacts pause outreach. Disputes, reported payments, repeated missed promises, five contacts or 30 days overdue require review. Individual owners can review their own invoices. Review expires after 24 hours or a change in balance or contact history.

### Optional personal voice

Open **My voice**, record or upload 6–10 seconds of your own clear speech, listen and consent. Longer recordings use only the first ten seconds. A company and account specific encrypted clip conditions an offline model. Enrollment uses self-attestation. Give each person a distinct login. Delete the profile before rotating the account key or the worker secret used for password and OIDC profiles. Deletion cannot recall files already shared.

On an Apple Silicon host with uv, run from the repository root. Download public weights once. Keep the same dedicated secret in the worker and API environments, outside source control.

```sh
export I2C_VOICE_MODELS=data/voice-models
uv venv --python 3.11 "$I2C_VOICE_MODELS/.venv"
source "$I2C_VOICE_MODELS/.venv/bin/activate"
uv pip install -r voice/requirements.txt
hf download mlx-community/chatterbox-multilingual-v3 --local-dir "$I2C_VOICE_MODELS/model"
hf download mlx-community/S3TokenizerV2 model.safetensors --local-dir "$I2C_VOICE_MODELS/tokenizer"
export I2C_VOICE_TOKEN="$(openssl rand -hex 32)"
python voice/worker.py
```

The worker listens on loopback port 18918. A native API defaults to loopback. Docker Compose uses host.docker.internal and requires host connectivity. Restart the API with the matching token. The configured flag checks settings only. Use **Preview in my voice** to test connectivity. Generated audio uses a fixed reminder script with a separate editable invoice message. Review the audio, disclose the AI voice and verify the WhatsApp recipient. Device sharing or download transfers an audio file. WhatsApp controls how the attachment appears.

### Funding marketplaces

Open **AR marketplace** under receivables for invoice purchases and services. Open **AP financing** under payables for supplier funding and refinancing. All listings, quotes and service shortlists belong to that company.

| Window | Eligible balance | Quote |
|---|---|---|
| AR purchase | Supplier’s open invoice before its due date | Net proceeds after the funder’s discount and fees |
| AP financing | Buyer’s approved, unmatured supplier bill | Net early payment to the supplier for the same receivable, subject to supplier consent |
| Refinancing | Approved bill, including an overdue bill | Total repayment including fees and a later repayment date |
| AR services | Company-maintained directory of CAs, collections, reconciliation and dispute providers | Search and compare contact details and pricing, then shortlist providers |

Verified suppliers and bills outside active payment runs are required for the two buyer workflows. A single bill cannot appear in both at once. An individual CA can perform every step. In enterprise mode, operators list balances, invite funders, withdraw listings and shortlist services. Approvers select quotes. Managers maintain the provider directory.

1. Choose **List privately**, name the funder and generate an invitation. Copy the link before closing the drawer. No invitation is sent automatically.
2. Share each link only with its intended recipient. The URL fragment carries a bearer key. Anyone holding it can see the financing type, currency, balance and due date and submit one offer within seven days. The funder name is supplied by the inviter. The link does not verify the recipient’s identity. For external use, the console must be reachable over HTTPS.
3. The recipient opens the funder window without a workspace login. Quote amounts include all fees. Refresh offers, compare amounts, expiry and repayment dates, then confirm a preference. Changed balances and expired offers cannot be selected.
4. Selection closes the listing to further quotes. It does not reserve funds, block subsequent payment runs, obtain supplier consent, transfer ownership, change a creditor, or post any ledger entries. Complete due diligence and execution separately. The directory has no external registry or automated engagement.

The API migration adds marketplace tables and a live eligibility view on startup. The workspace smoke test covers the three financing flows, single-use invitations, company isolation and service shortlisting.

### Admin console

`http://localhost:3000/admin` (also **Admin** at the top right). It asks for the admin token: `ADMIN_TOKEN` on the api
service, which Compose sets from `I2C_ADMIN_TOKEN` (disabled by default). The
token stays in that browser tab only and is sent only on `/api/admin/*` calls. With no `ADMIN_TOKEN` the admin API is off.

| Page | What it shows |
|---|---|
| Overview | Every service with its response time (API, Postgres, gateway, each MCP server through the gateway, the data folder), and every tenant: customers, invoices, open receivables, receipts to approve or review, critical and high items, orders waiting on credit, bank accounts, when risk was last scored and when an agent last ran |
| Audit trail | Every tool call agents made through the gateway, newest first, filtered by tenant, agent, tool or run, or only what was blocked, held for approval or failed. Open a row to see the exact arguments; click a run to see all of its calls |
| Agents and policy | Calls, blocks, approval holds, errors, average and p95 time per agent and tenant over 24 hours, 7 or 30 days, and the policy the gateway enforces: approval thresholds per currency and the tools each agent may call. Read-only: edit `scala/gateway/policy.json` and restart the gateway |
| Approvals | Who approved which receipt or payment run, for how much, across all tenants |
| Synthetic data | Generate a test tenant (customers, months, receipts, seed). Only ids starting with `synth-`, because the tenant is replaced wholesale |

Admin API: `GET /api/admin/{tenants,health,policy,trace,activity,approvals}`, `POST /api/admin/synth`, each with the
header `X-Admin-Token`. Everything except synthetic data is read-only.

### Command line: `i2c`

A Rust binary that calls the same API as the console, so every action still runs through the gateway with the same
approvals and audit trail. Install it on your machine, or run it from Compose without Rust:

```bash
cargo install --path rust/i2c-cli                    # puts `i2c` on your PATH (needs Rust 1.85+)
docker compose run --rm cli admin health             # or this, no Rust needed
```

It talks to `http://localhost:3000` (the console forwards `/api`); change it with `--url` or `I2C_URL`. Pick a tenant
with `-t` or `I2C_TENANT`; admin commands need `--admin-token` or `I2C_ADMIN_TOKEN`. Every command takes `--json`.

```bash
export I2C_TENANT=acme-in
i2c tenants
i2c summary
i2c attention                                        # what needs a person, most critical first
i2c cash run                                         # cash application on new bank files
i2c receipts --status awaiting_approval
i2c receipt CASE-acme-in-UTIBR52026121500000110      # how it was matched and why
i2c approve CASE-acme-in-UTIBR52026121500000110 && i2c cash resume
i2c bank upload ./statement-camt053.xml
i2c -t synth-in customers --credit high --sort exposure
i2c -t synth-in customer SYNTHI-C00160
i2c -t synth-in check-order SYNTHI-C00160 5L         # amounts: 500000, 5,00,000, 5L, 2.5Cr, 250k, 1.2M
i2c -t synth-in orders --status held
i2c -t synth-in override SYNTHI-SO-0002359 --to approved
i2c score && i2c decide-orders                       # credit-risk agent
i2c payables bills
i2c payables propose --as-of 2026-12-31 --execution-date 2026-12-18
i2c payables approve RUN-ACMEIN-20261218-3
i2c payables release --execution-date 2026-12-18
i2c onboard create-tenant --id kirti-foods --name "Kirti Foods Pvt Ltd" --gstin 27AAPFU0939F1ZV \
    --address "12 MG Road" --city Pune --pin 411001 --state-code 27
i2c -t kirti-foods onboard add-bank --account-id hdfc-main --bank "HDFC Bank" --account-no 50200012345678 --bank-id HDFC0000123
i2c -t kirti-foods onboard import customers customers.csv   # problems are listed by line; nothing is imported
i2c admin health                                     # exits 3 if anything is down, for scripts and cron
i2c admin trace --problems                           # blocked, held or failed tool calls
i2c -t acme-in admin trace --run run-cf309afc --args
i2c admin activity --hours 168
i2c admin synth --tenant synth-big --customers 10000
i2c api GET /t/acme-in/onboarding                    # any API path, raw JSON
```

Money is printed the way the tenant reads it: `₹3.13 Cr`, `₹12,34,567.00`, `$1.75M`. Exit codes: 0 done, 1 the API
refused or an agent run stopped, 2 a mistake on the command line, 3 a service is down (`admin health`).

### Churn, credit risk and the next order

The **credit-risk agent** (`agent risk score|orders|check`) reads each customer's features from erp-ar (orders per
30-day window for 12 windows, days since the last order against the usual gap, days to pay in the last 90 days against
the 9 months before, overdue and 60+/90+ balances, deduction rate, exposure against the credit limit) and scores them
with two scorecards in Rust (`rust/compute-mcp/src/risk.rs`):

- **Churn** (is the customer drifting away?): volume decline, a drop in the last 30 days, an order gap longer than usual,
  slower payment, frequent deductions.
- **Credit** (will the next invoices be paid?): overdue share, 60+ and 90+ day balances, a change in payment time (which
  weighs more than a steady late habit), late payment, limit use.

Each signal adds a continuous weight to a logistic score, so customers are ranked even when no rule fires, and the
signals become the reasons shown in the console. Recommended actions come with each score: call the account manager,
resolve open deductions, offer an early-payment scheme to good payers, collect before shipping, review the limit.

New orders wait for a decision: **hold** (90+ day balance, or high risk with a 60+ day balance, or well over the limit),
**prepay**, **approve with conditions** (medium risk, or a modest excess for a customer who pays on time, with a
suggested new limit) or **approve**. The agent may only decide orders that are waiting; only a named person can release
a hold. A growing customer who pays on time is never held for a modest excess over a stale limit, because holding good
customers' orders is itself a reason they leave.

### Large synthetic dataset

```bash
docker compose run --rm agent synth --tenant synth-in --customers 2000 --months 24 --receipts 1500 --seed 42
docker compose run --rm agent cash run --tenant synth-in                         # about 6 minutes for 1,500 receipts
docker compose run --rm agent evaluate --gold gold-synth-in.json --ap no
docker compose run --rm agent risk score --tenant synth-in && docker compose run --rm agent risk orders --tenant synth-in
docker compose run --rm agent evaluate-risk --tenant synth-in
```

The generator builds customers with five behaviours (steady, growing, slow payer, deteriorating, churning), valid
GSTINs, virtual accounts and UPI addresses, orders and invoices with payment dates, deductions, credit limits, orders
waiting for credit, vendors and bills. Receipts are written as camt.054 (with TDS in structured remittance), MT940,
HDFC net-banking CSV (some with no reference at all) and UPI notifications, with a gold file for each one. It takes
about 4 seconds and only replaces the named tenant.

Measured here: cash application 100% correct on the 1,500 synthetic receipts (₹139 crore), 2,000 customers scored in
3 seconds, 624 orders decided in under a minute. Against the planted outcomes, churn AUC 0.79 and credit AUC 0.82, with
91% and 93% precision in the high bands. The outcomes are noisy on purpose (churners whose slide has not started yet,
seasonal dips in healthy customers, mild deterioration that recovers, losses the data cannot show), so a perfect
score is not possible. These are synthetic labels: a check that the scorecards rank the right behaviour, not a
validation on real customers. Calibrate the weights on a real tenant's history before trusting the bands.

### Onboarding

`POST /api/tenants`, then `/api/t/{tenant}/bank-accounts` and `/api/t/{tenant}/import` with `kind` customers, invoices,
vendors or bills. Column lists and samples are in `scala/shared` (`Import.columns`, `Import.samples`); amounts may use
Indian grouping (`1,18,000.00`), dates `YYYY-MM-DD` or `DD/MM/YYYY`. A file with any problem is refused whole, with every
problem listed by line and column. Re-importing a customer or vendor updates it; an invoice or bill id that exists is
refused. Onboarding writes master data and opening balances directly (it is setup, not bookkeeping), and never changes
a balance that already exists. Imported vendors count as bank-verified; a later change to their bank details marks
them unverified until a call-back.

### Console without Docker

```bash
cd scala && sbt webClient/fastLinkJS api/assembly    # Scala.js client into web/lib/i2c; API jar
java -jar api/target/scala-3.7.3/api.jar             # port 8090; needs Postgres, the gateway and DATA_DIR
cd ../web && npm install && npm run dev              # http://localhost:3000; /api is proxied to I2C_API_URL (read per request, default localhost:8090)
```

### The same flows from the command line

**AR: cash application** (receipts from 8 bank files in 7 formats for acme-in, a lockbox for acme-us)

```bash
docker compose run --rm agent cash run --tenant acme-us
docker compose run --rm agent cash run --tenant acme-in
# the gateway holds the $487,310.42 lockbox payment and the ₹3.06 crore RTGS until a named person signs off
docker compose run --rm agent cash approve --case CASE-acme-us-BREF0029 --approver "AR controller"
docker compose run --rm agent cash approve --case CASE-acme-in-UTIBR52026121500000110 --approver "AR controller"
docker compose run --rm agent cash resume --tenant acme-us
docker compose run --rm agent cash resume --tenant acme-in
```

**AR: invoices with each tenant's template**

```bash
docker compose run --rm agent invoice render --tenant acme-in      # tenant template v1, GST, e-invoice JSON, UPI QR
docker compose run --rm agent invoice render --tenant acme-us      # default template
# upload a new template: checked against a sample first, then stored as the next active version
docker compose run --rm agent template put --tenant acme-us --doc-type invoice --file /data/my-invoice.html.j2 --author pj
```

Templates are Jinja (minijinja), with HTML escaping and strict undefined variables. The numbers are computed in Rust
before the template runs, so a template can change the layout but never the amounts. Document types are `invoice`,
`credit_note`, `debit_note` and `payment_advice`. Filters: `money(ccy)` (lakh/crore grouping for INR), `pct` and `qr`.

**AP: payment run**

```bash
docker compose run --rm agent ap propose --tenant acme-in            # one draft run per currency; TDS withheld; rail chosen
docker compose run --rm agent ap approve --run RUN-ACMEIN-20261218-1 --approver CFO
docker compose run --rm agent ap approve --run RUN-ACMEIN-20261218-2 --approver CFO
docker compose run --rm agent ap release --tenant acme-in            # pain.001 + payment advices to data/outbox/acme-in
docker compose run --rm agent bank-sim --tenant acme-in              # stands in for the bank: writes pain.002
docker compose run --rm agent ap status --tenant acme-in --file /data/bank-responses/acme-in/pain002-RUN-ACMEIN-20261218-2.xml
docker compose run --rm agent ap status --tenant acme-in --file /data/bank-responses/acme-in/pain002-RUN-ACMEIN-20261218-1.xml
```

**Score it**

```bash
docker compose run --rm agent evaluate
```

Expected: `AR fully correct: 100.0% of 40 receipts` (100% of rupees and of dollars), `AP fully correct: 100.0% of 7 checks`,
`RELEASE GATE: PASS`. The gate is 95% of receipts and 95% of the money in each currency.

Inspect the private PostgreSQL service from Compose.

```bash
docker compose exec postgres psql -U i2c -c "select tenant_id, payment_ref, rail, source_format, exception_type, status from cases order by 1,2"
docker compose exec postgres psql -U i2c -c "select * from tds_receivable"
docker compose exec postgres psql -U i2c -c "select payment_id, vendor_id, rail, amount_cents, status, bank_ref, reason_text from payments"
docker compose exec postgres psql -U i2c -c "select tenant_id, agent, server, tool, decision, reason from run_trace order by id desc limit 20"
```

The `seed` step runs with the `demo` profile but only fills an empty database, so restarts keep onboarded
companies, synthetic tenants and approvals. `docker compose run --rm agent seed reset` wipes all data and seeds the two
demo tenants again (do this before `evaluate` if you want the gold-set numbers from a clean start).
`docker compose down -v` removes everything.

### Optional: Claude explanations

Without credentials, each case gets a template explanation. To have Claude write them, set `ANTHROPIC_API_KEY`
before `docker compose run`. The model only explains. Matching, thresholds and posting are deterministic code.

## Trust layer, roles and integrations (TOGAF build)

Everything from the Dec 18 TOGAF ADM requirements, built on this stack (Scala, Rust, Postgres, Next.js in plain JS).

**Sign-in.** Set `I2C_AUTH=password` for named accounts with ten roles (cash analyst, deductions analyst, collector,
credit manager, billing specialist, AR manager, controller, AI engineer, platform admin, owner; partner and accounts
executive for practice firms). Passwords are hashed, five failures lock the account, and no one approves their own
request or changes their own role. Single sign-on for these named accounts (separate from the `I2C_OIDC_*` sign-in for
key workspaces described above): set `OIDC_ISSUER`, `OIDC_CLIENT_ID`, the client secret
(`OIDC_CLIENT_SECRET` or the secret `oidc.client-secret`) and `OIDC_ROLE_MAP` (for example
`{"i2c-cash":"cash_analyst","i2c-owners":"owner"}`); the console then shows "Sign in with SSO" (PKCE, nonce, JWKS
signature checks). A person needs exactly one mapped role. SCIM 2.0 provisioning is at `/api/scim/v2` once
`SCIM_TOKEN` (32+ characters) or the secret `scim.token` is set; deactivating a user ends their sessions.

**Controls** (Controls screen): autonomy ladder per module (off, shadow, suggest, auto under limits), kill switches,
period-end freeze, thresholds changed only by maker-checker, a hash-chained audit log (`agents audit verify`), the
release gate (Wilson lower bound on the gold set), and every model call metered through the model gateway with
redaction and a per-tenant budget.

**Agents**: cash exceptions (a read-only reasoner that may only call look-up tools, then a deterministic check that the
proposal balances before a person adopts it), deductions, invoice quality, collections with reply reading, credit
reviews with a bureau feed, cash forecast, customer memory with approval, and the practice edition (Form 26AS).
The match ranker is a gradient-boosted model trained in Rust: `cargo run --release -- train-ranker 40000 7 160 models/ranker.json`
from `rust/compute-mcp` (synthetic data only; test accuracy of proposals 99.3% at 90% coverage).

**Isolation and secrets.** Postgres row-level security: every table with a `tenant_id` has a policy, and the API
switches to the `i2c_app` role with the request's tenant (`agents rls check` lists anything uncovered). Credentials
live in the secrets store, AES-256-GCM with keys from `I2C_MASTER_KEYS` (`v1:<base64 32 bytes>`, comma-separated
for rotation, `agents secrets rotate`). A connector refuses settings that look like a credential.

**Connectors** (Integrations screen, `agents connectors put|run|list`): `bank_sftp` (pinned host key, `.part` then
rename), `bank_api` (OAuth2 client credentials), `sap_journal` (JournalEntryBulkCreateRequest SOAP), `whatsapp`
(Cloud API), `email` (Resend), `credit_bureau` (CSV). Each runs in `sandbox` mode against folders under
`DATA_DIR/sandbox` and `DATA_DIR/outbox` until you switch it to `live` with real credentials. Signed outbound
webhooks with retries and replay are on the same screen.

**Observability.** Set `OTEL_EXPORTER_OTLP_ENDPOINT` and the JVM services start with the OpenTelemetry Java agent;
model calls carry GenAI span attributes (never prompts). `docker compose --profile observability up -d jaeger`
gives a local Jaeger at http://localhost:16686.

**Backup.** `BACKUP_PASSPHRASE=… scripts/backup.sh` writes an encrypted dump plus files with a checksum manifest
(the master key is never in it); `scripts/restore.sh` checks the manifest first and refuses the live database unless
`RESTORE_INTO_LIVE=yes`; `scripts/restore-test.sh` restores into a scratch database and compares every table and the
audit chain.

**CI** (`.github/workflows/ci.yml`): Rust and Scala tests, the end-to-end run (`scripts/services.sh`,
`scripts/e2e.sh`, `scripts/smoke.sh` with 40 role checks), the restore test, and the console build.

## Bookkeeping: Tally and MCSCA

Most Indian companies keep their books in TallyPrime, and many in Gujarat use MCSCA from Mehta Computer Services, Surat
(https://mcssurat.com). Two connector kinds connect those books to AR and AP (`scala/agents/src/main/scala/Books.scala`):

| | TallyPrime (`tally`) | MCSCA (`mcs`) |
|---|---|---|
| Live: read | Tally's XML server (TallyPrime: F1 Help > Settings > Connectivity, port 9000): groups, ledgers with closing balance and GSTIN, bills outstanding | MCSCA's MySQL database with a read-only account: accounts (`mnpim`) and the vouchers still outstanding in the sales and purchase books (`mntra`, `amnt - (amntrp + amntrpad)`), for one company and year |
| Live: write | Receipt and Payment vouchers with bill-wise allocation (Agst Ref), one import per voucher, `REMOTEID` so a voucher is never booked twice | MCSCA has no import interface: a voucher CSV in its field names (`cocd, coyr, bkcd, trdt, vono, crdr, accd, …`) in `DATA_DIR/outbox/<tenant>/books/<id>/` |
| Sandbox | Reads Tally XML exports (`groups.xml`, `ledgers.xml`, `bills.xml`) from `DATA_DIR/sandbox/books/<tenant>/<id>/`; writes the import XML to the outbox | Reads `parties.csv` and `outstanding.csv` from the same folder; writes the voucher CSV |

When the sandbox folder is empty, the first sync writes sample books made from the open invoices and bills, with planted
differences per side (an old bill the books still carry; with three or more open items, also an item left out and an
amount off by ₹500). Replace the
files with your own export to reconcile real books without a live connection.

**Sync** (button, schedule `every_minutes`, or `agents connectors run`) reads the books and keeps a snapshot. Nothing in
the books changes. Parties are matched by `party_map` (i2c customer or vendor id to ledger), then GSTIN, then name
(legal suffixes ignored); bills by reference within the matched party. Differences of up to ₹1 are rounding. Invoices
and bills in another currency are counted but not compared (books hold them in the base currency).

| To review | Meaning |
|---|---|
| Not in books | Open in i2c, no bill with this reference in the books |
| Not open in i2c | Outstanding in the books, closed or unknown in i2c |
| Amount differs | Both have it open, for different amounts |
| Settled in books | The books show the bill settled; i2c still has it open |
| Party not in books / only in books | A customer or vendor with no matching ledger, or a ledger with a balance and nothing open in i2c |

**Vouchers.** Every AR posting (bank Dr, customer Cr per invoice, TDS and deductions Dr, the same arithmetic as the SAP
journal) and every AP payment the bank settled (vendor Dr per bill, bank Cr, TDS payable Cr) becomes a voucher. A
voucher is held back with the reason when it does not balance, is not in the base currency, names a ledger the books
do not have, or the period is frozen. **Preview** shows the XML or CSV and sends nothing. **Send** needs the
`books.post` permission; sync and preview need `books.sync`. Send sends exactly the vouchers the page counted; a
voucher that became ready after the page loaded waits for the next look.

- **`export_from` is required** (`yyyy-mm-dd`): the first day whose receipts and payments become vouchers. There is no
  default, so a first Send cannot turn the whole posting history into vouchers. Sync and reconciliation work without it;
  the Vouchers tab says why nothing can be exported yet.
- **Live Tally requires `company`**, the company name exactly as Tally shows it. Without it TallyPrime reads and books
  into whichever company is open on that PC.
- **Reapplied cash** (held on account, applied to an invoice later) is a **Journal**: the customer is debited On
  Account and credited against the invoice. It has no bank line, because the bank counted the cash when it came in.
  MCSCA writes these rows to `journal_book` (default `JRNL`).
- Customers and vendors paid in full are still matched to their ledger (map, GSTIN, name, code), after the parties with
  open items. A voucher whose party has no ledger in the books is held back, for Tally and for MCSCA.

| Permission | Roles |
|---|---|
| `books.sync` | owner, AR manager, cash analyst; `individual`, `manager` and `operator` keys |
| `books.post` | owner, AR manager; `individual` and `manager` keys. The controller role stays read only |

```bash
# TallyPrime on the office network; the ledger names are the ones in your Tally company
docker compose run --rm agent connectors put --tenant acme-in --id tally --kind tally --mode live --by admin \
  --config '{"url":"http://tally-pc:9000","company":"Acme Industries Pvt Ltd","export_from":"2027-01-01","ledgers":{"bank":"HDFC Bank","tds_receivable":"TDS Receivable","tds_payable":"TDS Payable"}}'
# MCSCA: create a MySQL user with SELECT only, store its password, name the books and groups
docker compose run --rm agent secrets put --tenant acme-in --name mcs.db.password --by admin   # asks for the value; or use the Integrations page
docker compose run --rm agent connectors put --tenant acme-in --id mcs --kind mcs --mode live --by admin \
  --config '{"host":"mcs-server","database":"mcsca","user":"i2c_readonly","password_secret":"mcs.db.password","company":"01","year":"2026","export_from":"2027-01-01","sales_books":["SALE"],"purchase_books":["PURC"],"debtor_groups":["SD"],"creditor_groups":["SC"]}'
docker compose run --rm agent connectors run --tenant acme-in --id tally      # sync and reconcile
docker compose run --rm agent books status --tenant acme-in
docker compose run --rm agent books export --tenant acme-in --id tally --dry-run true
```

Settings: `debtor_groups` and `creditor_groups` (Tally group names, default Sundry Debtors and Sundry Creditors, sub-groups
included; MCSCA group codes), `ledgers` (bank, tds_receivable, tds_payable, deductions, bank_charges), `party_map`,
`export_from` (first voucher date), for MCSCA `receipt_book`, `payment_book` and `account_codes` (ledger name to
account code). The book codes and group codes come from your MCSCA installation.

Checked by `BooksSpec` (parsing, signs, reconciliation, voucher XML and CSV) and `tests/bookkeeping.sh`: the API against a
Tally stand-in (`tests/mock-tally.mjs`, which rejects unknown ledgers and unbalanced vouchers and settles allocated
bills) and MariaDB with MCSCA's tables (`tests/mcs-fixture.sql`). No real TallyPrime or MCSCA installation was used:
before going live, run one sync and a preview against a copy of the company's books.

## Guardrails

- **Tenant isolation.** Every agent run carries `X-Tenant-Id`. The gateway refuses a call that names another tenant
  (`tenant_mismatch`) or none (`tenant_required`). The ERP servers filter every query by tenant, and file inboxes and outboxes are per tenant.
- **Approval thresholds per currency** (`scala/gateway/policy.json`): USD 250,000, EUR 250,000, INR ₹2 crore.
  A token covers a company, receipt or payment run, currency and exact amount.
- **Every AP payment run needs a named approver**, whatever the amount (`always_approve`).
- **Vendors are left out of a run** when their bank details changed and were not verified by call-back, or when the bill is on hold.
- Payment files are built only after every IFSC, BIC, IBAN and VPA passes validation.

## What the scenarios test

**acme-us** (BAI2 lockbox + EDI 820, 29 payments): clean (8), short pays with PROMO, SHORT, PRICE and OTIF deductions (6),
transposed invoice numbers (3), partials (3), overpayments (2), no remittance (3), unmatched and unknown invoice (3), and one
$487,310.42 payment across 11 invoices that waits for approval.

**acme-in** (11 receipts in 8 files):

| Scenario | File | Expected |
|---|---|---|
| TDS 194Q in structured remittance | camt.054 | posted; TDS to `tds_receivable` |
| The same receipt in the intraday camt.052 | camt.052 | dropped as a duplicate |
| ₹3.06 crore RTGS | camt.054 | held for approval (over ₹2 crore) |
| Promotion short pay | camt.054 | posted; deduction opened |
| Invoice number in the NEFT narration | MT940 | posted |
| UPI payment with the invoice in the note | MT940 | posted |
| Customer UPI payments, and one failed callback | UPI JSON | posted; failed callback skipped |
| UPI from an unknown VPA | UPI JSON | analyst (`unknown_payer`) |
| TDS at 10% in the narration | HDFC CSV | posted |
| RTGS with no reference | SBI TSV | analyst |
| Export receipt with bank charges | camt.053 (USD EEFC) | posted; charges to expense, not the customer |
| SWIFT MT103 with `:71F:` charges | MT103 | posted |

**AP** (7 vendors, 9 bills): NEFT, RTGS (₹2 lakh and over), UPI and SWIFT (EUR) payments. TDS 194C and 194J are withheld
and booked to `tds_payable`. One vendor with unverified bank details and one bill on hold are left out. One vendor's
payment is rejected by the bank (AC04, closed account), and the bill reopens for payment.

## Tests

Run `cd scala && sbt api/test gateway/test webClient/fastLinkJS`, then build the console with `npm ci && npm run build` from `web/`. From the repository root, `bash tests/workspace.sh` checks the console and API with disposable PostgreSQL and local ports 18909 and 18910, and `bash tests/bookkeeping.sh` checks the Tally and MCSCA connectors with disposable PostgreSQL and MariaDB and local ports 18928 and 18929.

```bash
cd rust/compute-mcp && cargo test     # 49 tests: parsers, validators, matcher, GST, templates, pain.001/002, risk
cd rust/i2c-cli && cargo test         # 6 tests: amounts people type, lakh/crore formatting, query strings
cd scala && sbt test                  # gateway policy, AP TDS and rail rules, JSON and money formatting;
                                      # webClient tests run the shared rules on Node through Scala.js
                                      # (GSTIN check digit, CSV parsing, import checks)
```

The Docker builds run both suites. To run without Docker, start Postgres with `db/init.sql`, start the binaries with
`PORT` set and the gateway with `UPSTREAMS`, and run `java -jar scala/agents/target/scala-3.7.3/agents.jar <command>`.
This is how the suites above were run end to end.

## Not built yet

Live connections need each provider's account: your identity provider's client, bank SFTP or API onboarding, the SAP
communication user, WhatsApp Business and Resend keys, a credit bureau contract. All of them run in sandbox mode today.
Also not built: a full sanctions list feed (OFAC SDN, EU, UK, UN), IRP submission of the e-invoice JSON, Zoho Books, and
importing customers, vendors and open items from Tally or MCSCA during onboarding (the bookkeeping connectors read and
reconcile them, they do not create them). Churn, credit and ranker models are trained on synthetic data only.
