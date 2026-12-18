-- I2C prototype schema: accounts receivable and accounts payable, multi-tenant.
-- Money is integer minor units everywhere (paise for INR, cents for USD/EUR); columns keep the
-- historical "_cents" suffix. Every business row carries tenant_id, and every MCP tool takes one.

-- ---------- tenants and their banks ----------
CREATE TABLE tenants (
  tenant_id     text PRIMARY KEY,
  name          text NOT NULL,
  country       text NOT NULL,              -- IN, US, ...
  base_currency text NOT NULL,
  gstin         text,                        -- India
  pan           text,                        -- India
  address_line1 text NOT NULL DEFAULT '',
  city          text NOT NULL DEFAULT '',
  pin           text NOT NULL DEFAULT '',
  state_code    text,
  upi_vpa       text,                        -- printed as a pay-by-QR on invoices
  brand_color   text NOT NULL DEFAULT '#1f4e79',
  invoice_terms text NOT NULL DEFAULT ''
);

-- One row per bank account the tenant holds. channel says how files move; format what the bank speaks.
CREATE TABLE tenant_bank_accounts (
  tenant_id     text NOT NULL REFERENCES tenants,
  account_id    text NOT NULL,               -- our name for it, e.g. hdfc-current
  bank_name     text NOT NULL,
  account_no    text NOT NULL,               -- account number or IBAN
  bank_id       text NOT NULL,               -- IFSC or BIC
  currency      text NOT NULL,
  channel       text NOT NULL,               -- h2h_sftp | bank_api | swift_service_bureau | upload | account_aggregator
  payment_format text NOT NULL,              -- pain.001 | bank_csv
  upload_layout jsonb,                       -- bank_csv column layout (see compute-mcp bank_csv::UploadLayout)
  is_default_for_payments boolean NOT NULL DEFAULT false,
  PRIMARY KEY (tenant_id, account_id)
);

-- ---------- accounts receivable ----------
CREATE TABLE customers (
  customer_id   text PRIMARY KEY,
  tenant_id     text NOT NULL REFERENCES tenants,
  name          text NOT NULL,
  gstin         text,
  address_line1 text NOT NULL DEFAULT '',
  city          text NOT NULL DEFAULT '',
  pin           text NOT NULL DEFAULT '',
  state_code    text,
  country       text NOT NULL DEFAULT 'IN',
  -- TDS rates this customer may withhold from our invoices, in basis points (10 = 0.1% under 194Q).
  tds_rates_bps integer[] NOT NULL DEFAULT '{}',
  credit_limit_cents bigint,                 -- in the tenant's base currency; null = no limit set
  segment       text,                        -- modern_trade | distributor | quick_commerce | export | ...
  email         text,
  onboarded_on  date
);
CREATE INDEX customers_tenant ON customers (tenant_id);

-- How a payment identifies its payer when the bank file carries no customer id.
CREATE TABLE payer_ids (
  tenant_id   text NOT NULL REFERENCES tenants,
  kind        text NOT NULL,                 -- virtual_account | vpa | account | name
  value       text NOT NULL,                 -- stored upper-case (vpa lower-case)
  customer_id text NOT NULL REFERENCES customers,
  PRIMARY KEY (tenant_id, kind, value)
);

CREATE TABLE invoices (
  invoice_id    text PRIMARY KEY,
  tenant_id     text NOT NULL REFERENCES tenants,
  customer_id   text NOT NULL REFERENCES customers,
  currency      text NOT NULL,
  amount_cents  bigint NOT NULL CHECK (amount_cents > 0),
  taxable_cents bigint NOT NULL CHECK (taxable_cents > 0),   -- before GST; TDS is computed on this
  open_cents    bigint NOT NULL CHECK (open_cents >= 0),
  invoice_date  date NOT NULL,
  due_date      date NOT NULL,
  order_id      text,
  paid_at       date                          -- set when open_cents reaches 0: days-to-pay history for risk
);
CREATE INDEX invoices_tenant_customer ON invoices (tenant_id, customer_id);
CREATE INDEX invoices_open ON invoices (tenant_id, customer_id) WHERE open_cents > 0;

-- Customer orders. New orders wait for a credit decision (next-order risk) before they are shipped and invoiced.
CREATE TABLE orders (
  order_id      text PRIMARY KEY,
  tenant_id     text NOT NULL REFERENCES tenants,
  customer_id   text NOT NULL REFERENCES customers,
  order_date    date NOT NULL,
  currency      text NOT NULL,
  amount_cents  bigint NOT NULL CHECK (amount_cents > 0),
  status        text NOT NULL DEFAULT 'pending_credit',  -- pending_credit | approved | approved_with_conditions | held | prepay_requested | invoiced
  decision      jsonb,                                   -- the risk assessment behind the status
  decided_by    text,
  decided_at    timestamptz
);
CREATE INDEX orders_tenant_customer ON orders (tenant_id, customer_id, order_date);
CREATE INDEX orders_pending ON orders (tenant_id) WHERE status = 'pending_credit';

-- Latest churn and credit-risk scores per customer, written by the credit-risk agent.
CREATE TABLE risk_scores (
  tenant_id     text NOT NULL REFERENCES tenants,
  customer_id   text NOT NULL REFERENCES customers,
  as_of         date NOT NULL,
  currency      text NOT NULL,
  revenue_12m_cents bigint NOT NULL,
  exposure_cents    bigint NOT NULL,
  churn_score   double precision NOT NULL,
  churn_band    text NOT NULL,                -- low | medium | high
  credit_score  double precision NOT NULL,
  credit_band   text NOT NULL,
  result        jsonb NOT NULL,               -- reasons, recommended actions, features
  run_id        text NOT NULL,
  PRIMARY KEY (tenant_id, customer_id)
);

-- Synthetic data only: the behaviour each generated customer was given, to check the scores against.
CREATE TABLE synth_labels (
  tenant_id   text NOT NULL,
  customer_id text NOT NULL,
  archetype   text NOT NULL,                  -- steady | growing | slow_payer | deteriorating | churning
  churned     boolean NOT NULL,
  defaulted   boolean NOT NULL,
  PRIMARY KEY (tenant_id, customer_id)
);
CREATE TABLE invoice_lines (
  invoice_id       text NOT NULL REFERENCES invoices,
  line_no          int NOT NULL,
  description      text NOT NULL,
  hsn              text NOT NULL DEFAULT '',
  quantity         text NOT NULL,             -- decimal string, up to 3 places
  unit             text NOT NULL DEFAULT 'NOS',
  unit_price_cents bigint NOT NULL,
  discount_cents   bigint NOT NULL DEFAULT 0,
  tax_rate_bps     int NOT NULL,
  PRIMARY KEY (invoice_id, line_no)
);
CREATE TABLE postings (
  posting_id      text PRIMARY KEY,
  tenant_id       text NOT NULL REFERENCES tenants,
  payment_ref     text NOT NULL,
  idempotency_key text NOT NULL UNIQUE,
  currency        text NOT NULL,
  total_cents     bigint NOT NULL,
  created_at      timestamptz NOT NULL DEFAULT now()
);
CREATE TABLE applications (
  id              bigserial PRIMARY KEY,
  posting_id      text NOT NULL REFERENCES postings,
  invoice_id      text NOT NULL REFERENCES invoices,
  applied_cents   bigint NOT NULL,
  deduction_cents bigint NOT NULL,
  reason_code     text
);
-- Customer deductions (promotions, shortages, pricing): disputes for the Deductions agent.
CREATE TABLE deductions (
  id           bigserial PRIMARY KEY,
  tenant_id    text NOT NULL REFERENCES tenants,
  payment_ref  text NOT NULL,
  invoice_id   text NOT NULL REFERENCES invoices,
  amount_cents bigint NOT NULL,
  reason_code  text,
  status       text NOT NULL DEFAULT 'open',
  created_at   timestamptz NOT NULL DEFAULT now()
);
-- TDS customers withheld: not a dispute, a tax credit to match against Form 26AS / AIS.
CREATE TABLE tds_receivable (
  id           bigserial PRIMARY KEY,
  tenant_id    text NOT NULL REFERENCES tenants,
  payment_ref  text NOT NULL,
  invoice_id   text NOT NULL REFERENCES invoices,
  customer_id  text NOT NULL REFERENCES customers,
  amount_cents bigint NOT NULL,
  rate_code    text NOT NULL,
  status       text NOT NULL DEFAULT 'awaiting_26as'
);
-- Bank charges taken in transit (SWIFT SHA/BEN): booked to expense.
CREATE TABLE bank_charges (
  id           bigserial PRIMARY KEY,
  tenant_id    text NOT NULL REFERENCES tenants,
  payment_ref  text NOT NULL,
  invoice_id   text NOT NULL REFERENCES invoices,
  currency     text NOT NULL,
  amount_cents bigint NOT NULL
);

-- ---------- accounts payable ----------
CREATE TABLE vendors (
  vendor_id      text PRIMARY KEY,
  tenant_id      text NOT NULL REFERENCES tenants,
  name           text NOT NULL,
  country        text NOT NULL,
  currency       text NOT NULL,
  pan            text,
  gstin          text,
  account_no     text,                        -- account number or IBAN
  bank_id        text,                        -- IFSC or BIC
  vpa            text,                        -- UPI payouts
  preferred_rail text,                        -- NEFT | RTGS | IMPS | UPI | SWIFT | SEPA (blank: chosen by amount)
  tds_section    text,                        -- 194C | 194J | 194Q | 194I ...
  tds_rate_bps   int NOT NULL DEFAULT 0,
  -- Bank details changed and not yet confirmed by call-back: the vendor is never paid until verified.
  bank_verified  boolean NOT NULL DEFAULT true,
  email          text
);
CREATE TABLE bills (
  bill_id        text PRIMARY KEY,
  tenant_id      text NOT NULL REFERENCES tenants,
  vendor_id      text NOT NULL REFERENCES vendors,
  vendor_bill_no text NOT NULL,
  bill_date      date NOT NULL,
  due_date       date NOT NULL,
  currency       text NOT NULL,
  gross_cents    bigint NOT NULL CHECK (gross_cents > 0),
  taxable_cents  bigint NOT NULL CHECK (taxable_cents > 0),
  open_cents     bigint NOT NULL CHECK (open_cents >= 0),
  status         text NOT NULL DEFAULT 'approved',  -- approved | on_hold | paid
  UNIQUE (tenant_id, vendor_id, vendor_bill_no)      -- duplicate-bill guard
);
CREATE TABLE payment_runs (
  run_id        text PRIMARY KEY,
  tenant_id     text NOT NULL REFERENCES tenants,
  account_id    text NOT NULL,
  status        text NOT NULL,              -- draft | released | file_built | settled | partly_failed
  created_at    timestamptz NOT NULL DEFAULT now(),
  released_at   timestamptz,
  file_name     text,
  total_cents   bigint NOT NULL,
  currency_mix  text NOT NULL,
  FOREIGN KEY (tenant_id, account_id) REFERENCES tenant_bank_accounts
);
CREATE TABLE payments (
  payment_id    text PRIMARY KEY,             -- also the pain.001 EndToEndId
  run_id        text NOT NULL REFERENCES payment_runs,
  tenant_id     text NOT NULL REFERENCES tenants,
  vendor_id     text NOT NULL REFERENCES vendors,
  currency      text NOT NULL,
  amount_cents  bigint NOT NULL CHECK (amount_cents > 0),
  rail          text NOT NULL,
  status        text NOT NULL DEFAULT 'proposed',  -- proposed | released | accepted | settled | rejected
  bank_ref      text,                             -- UTR / UETR from the bank
  reason_code   text,
  reason_text   text
);
CREATE TABLE payment_lines (
  payment_id             text NOT NULL REFERENCES payments,
  bill_id                text NOT NULL REFERENCES bills,
  gross_cents            bigint NOT NULL,
  tds_cents              bigint NOT NULL,
  tds_section            text,
  other_deductions_cents bigint NOT NULL DEFAULT 0,
  paid_cents             bigint NOT NULL,
  PRIMARY KEY (payment_id, bill_id)
);
-- TDS we deducted from vendors: to deposit by the 7th of next month and report in Form 26Q / 27Q.
CREATE TABLE tds_payable (
  id           bigserial PRIMARY KEY,
  tenant_id    text NOT NULL REFERENCES tenants,
  payment_id   text NOT NULL REFERENCES payments,
  vendor_id    text NOT NULL REFERENCES vendors,
  bill_id      text NOT NULL REFERENCES bills,
  section      text NOT NULL,
  amount_cents bigint NOT NULL,
  status       text NOT NULL DEFAULT 'to_deposit'
);

-- ---------- per-tenant document templates (AR invoices, AP payment advices) ----------
CREATE TABLE document_templates (
  tenant_id  text NOT NULL REFERENCES tenants,
  doc_type   text NOT NULL,                  -- invoice | credit_note | debit_note | payment_advice
  version    int NOT NULL,
  body       text NOT NULL,
  active     boolean NOT NULL DEFAULT false,
  created_by text NOT NULL,
  created_at timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (tenant_id, doc_type, version)
);
CREATE UNIQUE INDEX one_active_template ON document_templates (tenant_id, doc_type) WHERE active;

-- ---------- runtime: cases, events, approvals, trace ----------
CREATE TABLE events (
  id         bigserial PRIMARY KEY,
  tenant_id  text,
  type       text NOT NULL,
  payload    jsonb NOT NULL,
  created_at timestamptz NOT NULL DEFAULT now()
);
CREATE TABLE cases (
  case_id        text PRIMARY KEY,
  tenant_id      text NOT NULL REFERENCES tenants,
  run_id         text NOT NULL,
  payment_ref    text NOT NULL,
  customer_id    text,
  currency       text NOT NULL,
  amount_cents   bigint NOT NULL,
  rail           text,
  source_format  text,
  status         text NOT NULL,  -- posted | needs_review | awaiting_approval | failed
  exception_type text,
  confidence     double precision,
  match          jsonb,
  explanation    text,
  updated_at     timestamptz NOT NULL DEFAULT now(),
  UNIQUE (tenant_id, payment_ref)
);
CREATE TABLE approvals (
  token        text PRIMARY KEY,
  subject      text NOT NULL,                -- case id or payment run id
  currency     text NOT NULL,
  amount_cents bigint NOT NULL,
  approver     text NOT NULL,
  created_at   timestamptz NOT NULL DEFAULT now()
);

-- Written by the MCP gateway for every tool call, allowed or blocked.
CREATE TABLE run_trace (
  id          bigserial PRIMARY KEY,
  run_id      text,
  agent       text,
  tenant_id   text,
  server      text NOT NULL,
  method      text,
  tool        text,
  arguments   jsonb,
  decision    text NOT NULL,  -- allowed | blocked
  reason      text,
  http_status int,
  latency_ms  int,
  created_at  timestamptz NOT NULL DEFAULT now()
);
