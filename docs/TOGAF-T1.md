# Invoice-to-cash · T1 architecture revision

19 December 2026 · ADM change record following the [baseline review](TOGAF-alignment.md)

**Decision.** Keep one repository, shared identity and company boundaries. Sell AR and AP independently. Begin T1 verification in shadow. Production autonomy remains closed. This revision adds AP, financing and personal voice to the C&S Capital invoice-to-cash architecture dated 18 December 2026.

## Phase A and B · Product scope and responsibilities

| Capability | Entitlement | Responsible parties | Decision boundary |
|---|---|---|---|
| AR | Receivables | Cash analyst, collector, AR manager | Receipt matching, disputes, credit and collections. Practice fees use AR. |
| AP | Payables | Operator, approver, treasury | Verify vendor, propose bills, independently approve and release. Individual owner can act within purchased scope. |
| Invoice purchase | AR | Supplier and invited funder | Supplier offers its receivable. The quote specifies net proceeds. |
| Supplier financing | AP | Buyer, supplier and funder | Buyer requests early payment. The funder purchases the supplier's receivable. Require supplier consent before execution. |
| Refinancing | AP | Buyer and funder | Quote total repayment, charges and revised maturity. |
| Personal voice | AR, optional | Individual speaker and authorized collector | Speaker consents to a personal profile. Collector checks destination and message before sharing. |

A quote or selection is a commercial proposal. It cannot release a payment, transfer title or settle a bill. Supplier consent records, duplicate financing checks, counterparty verification and binding agreements are exit criteria for live financing. Individual and enterprise editions describe authority and workflow complexity. Neither edition grants an unpaid module.

## Phase C · Data and application boundaries

- One subscriber per deployment and database. The subscriber can manage multiple companies. Each paid period records product, payment reference and dates. Refunds are terminal for that line. A trusted billing adapter validates provider events before calling the private settlement endpoint. A shared multi-subscriber installation requires an explicit subscriber boundary first.
- Session membership, purchased module, company scope and action permission are independent checks. PostgreSQL row policies apply to company-scoped connections. Startup fails on isolation setup errors, disabled isolation or uncovered tables. Shared marketplace records, unscoped jobs and the privileged service connection need separate tests.
- Intake and processor captures create proposals. The seven controls cover schema, balance, evidence, policy, confidence, anomaly and sampling. Shadow decisions keep the proposed match and control outcomes. The ERP-AR writer rechecks shadow, kill switch and freeze inside the posting transaction. Missing policy blocks writes.
- Evidence is company, exception, source and configuration specific. A bank match cannot authorize a processor capture. The scope includes the configured model revision, policy and confidence setting. Changing the cash autonomy rung alone preserves the fingerprint. Reports expire after 30 days and the latest matching decision supersedes earlier results. The operator must change I2C_MODEL_REVISION when changing the model or decision code. Missing revision or demo mode prevents a shadow run from qualifying.
- Voice enrollment is optional. Store a short encrypted clip per company and speaker. The local worker receives a reference and fixed script selection. The user previews the output and supplies the AI disclosure. Raw enrollment clips stay out of audit logs. Device-level WhatsApp sharing is manual. Production requires a retention schedule, deletion verification, key rotation, misuse response, voice access review and provider delivery evidence.

## Phase D through F · Reproducible isolated deployment

From the repository root on a Docker Compose v2 host with Bash, curl, OpenSSL and Node installed, run the following commands. Use a clean checkout containing all reviewed source files. The preview reserves the Compose project i2cshadow and loopback port 3012. It generates its own credentials, stores synthetic files under ignored data/i2cshadow and uses a separate named PostgreSQL volume. Its demonstration entitlements last seven days and renew when the preview is started again.

```sh
bash scripts/shadow-preview.sh up
bash scripts/shadow-preview.sh ps
bash tests/shadow-isolation.sh
bash tests/shadow-preview.sh
bash tests/shadow-processor.sh
```

Open [the preview](http://localhost:3012), choose **Sign in to demo**, then open [AR](http://localhost:3012/t/acme-in), [AP](http://localhost:3012/t/acme-in/ap) or [Controls](http://localhost:3012/t/acme-in/controls). The image inventory is in data/i2cshadow/images.json. Use `bash scripts/shadow-preview.sh stop` to stop this stack and retain its data. Never aim this demo script at a customer environment. Each processor test creates a new synthetic request and capture.

For a real pilot use a separate approved environment with I2C_DEMO disabled, dedicated credentials and a pinned model revision. Review the generated company policy before connecting any feed. Establish a read-only bank feed and an ERP sandbox. Disable unrelated scheduled exports and external messaging. Keep human posting in the existing system of record. Reconcile receipt counts, allocations, duplicates and exceptions to independently adjudicated labels before using the operator-only `shadow-evaluate --tenant COMPANY --gold LABELS.json` command. For a processor use a separate labelled file and `--source processor:NAME`. Preserve the original inputs and independent sign-off with each report.

## Phase G and H · Release gates

**Synthetic run.** Of 40 bank receipts across two companies, 39 produced shadow decisions and one required review. All 28 candidate matches agreed with the synthetic labels. The ledger snapshot was unchanged. Two separate simulated processor captures also resulted in shadow status with all seven control records. The final database had zero postings and zero applications. These small cohorts cannot establish production accuracy.

| Gate | Required evidence |
|---|---|
| Shadow integrity | No posting, application or invoice balance change from replay. A processor simulation produces a shadow case. Confirm denial for freeze, disabled isolation and cross-company reads. |
| Pilot readiness | Pilot bank, SAP reconciliation, identity lifecycle and security review. Test failover and repeated delivery. Obtain customer permission and define data residency, retention and recovery objectives. |
| Autonomy | Per eligible cohort, at least 300 candidates, 99.5% precision, 98.5% Wilson lower bound, 70% automation and all injected remittances held. Require maker-checker approval and current evidence. Never promote on this synthetic report. |
| Operational release | Pin image digests and model artifacts, archive the tested source, rehearse restore, alert on missing policies and expired evidence, and prove rollback to shadow. |
| AP, financing and voice | Assess separately. AR match accuracy confers no authorization to release a vendor payment, execute funding or send synthesized audio. |

The original Phase G route inventory, independent audit anchoring and full live-provider qualification remain open. The architecture owner and engineering lead should review material changes to subscription scope, provider, deployment tenancy, exception automation or voice handling.
