-- Single-company inputs. Every amount uses integer minor units.
CREATE OR REPLACE VIEW payments AS
SELECT tenant_id, event_id, payment_id, party_id, side, currency, value_date, cash_minor, remarks, reversal_of, settlement_currency, settlement_minor, fx_date
FROM bank_feed
QUALIFY ROW_NUMBER() OVER (PARTITION BY tenant_id, payment_id ORDER BY event_id) = 1;

CREATE OR REPLACE VIEW open_items AS
WITH applied AS (
  SELECT a.tenant_id, a.invoice_id, SUM(p.cash_minor) AS paid_minor,
         MAX(p.value_date) AS last_activity, COUNT(*) AS movements
  FROM allocations a JOIN payments p
    ON a.tenant_id = p.tenant_id AND a.payment_id = p.payment_id
  GROUP BY a.tenant_id, a.invoice_id
), balances AS (
  SELECT i.*, COALESCE(a.paid_minor,0) AS paid_minor,
         i.face_minor - COALESCE(a.paid_minor,0) AS open_minor,
         a.last_activity, COALESCE(a.movements,0) AS movements,
         DATEDIFF('day',i.due_date,i.as_of_date) AS age_days
  FROM invoices i LEFT JOIN applied a
    ON a.tenant_id = i.tenant_id AND a.invoice_id = i.invoice_id
)
SELECT *, CASE WHEN open_minor=0 THEN 'Settled'
               WHEN paid_minor>0 THEN 'Partial' ELSE 'Unpaid' END AS payment_state,
       CASE WHEN open_minor=0 THEN 'Settled' WHEN age_days<=0 THEN 'Current'
            WHEN age_days<=30 THEN '1-30' WHEN age_days<=60 THEN '31-60'
            WHEN age_days<=90 THEN '61-90' ELSE '91+' END AS aging
FROM balances;

CREATE OR REPLACE VIEW portfolio AS
SELECT tenant_id, side, currency, COUNT(*) AS documents,
       SUM(face_minor) AS invoiced, SUM(paid_minor) AS settled_cash,
       SUM(open_minor) AS outstanding,
       SUM(IFF(age_days>0,open_minor,0)) AS overdue,
       SUM(IFF(payment_state='Partial',1,0)) AS partial_count,
       SUM(IFF(age_days BETWEEN -30 AND 0,open_minor,0)) AS due_next_30
FROM open_items GROUP BY tenant_id, side, currency;

-- Monitor matching evidence separately from the labelled answers.
CREATE OR REPLACE VIEW match_review AS
SELECT p.tenant_id, p.side, p.payment_id, p.cash_minor, p.currency,
       CASE WHEN p.cash_minor<0 THEN 'Reversal'
            WHEN p.remarks IS NULL THEN 'No remarks'
            WHEN i.invoice_id IS NULL OR i.party_id<>p.party_id THEN 'Reference conflict'
            WHEN p.cash_minor<i.face_minor THEN 'Part amount'
            WHEN p.cash_minor=i.face_minor THEN 'Exact reference and amount'
            ELSE 'Excess amount' END AS evidence
FROM payments p LEFT JOIN invoices i
  ON i.tenant_id=p.tenant_id AND i.invoice_id=p.remarks AND i.side=p.side AND i.currency=p.currency;

-- Descriptive payment behaviour. Exclude current items from the missed-due-date denominator.
CREATE OR REPLACE VIEW party_history AS
SELECT tenant_id, side, currency, party_id, COUNT(*) AS documents,
       SUM(open_minor) AS outstanding, SUM(IFF(age_days>0,open_minor,0)) AS overdue,
       SUM(IFF(age_days>0,1,0)) AS matured,
       SUM(IFF(age_days>0 AND (open_minor>0 OR last_activity>due_date),1,0)) AS missed_due
FROM open_items GROUP BY tenant_id, side, currency, party_id;

-- Revalue only after deduplication. Reverse the same booked cash on chargeback.
CREATE OR REPLACE VIEW fx_items AS
WITH money_in_bank AS (
  SELECT a.tenant_id,a.invoice_id,r.reporting,
         SUM(CAST(ROUND(p.settlement_minor*r.rate_ppm*0.000001,0) AS BIGINT)) AS net_cash
  FROM payments p JOIN allocations a ON p.tenant_id=a.tenant_id AND p.payment_id=a.payment_id
  JOIN fx_rates r ON r.tenant_id=p.tenant_id AND r.currency=p.settlement_currency AND r.rate_date=p.fx_date
  GROUP BY a.tenant_id,a.invoice_id,r.reporting
), valued AS (
  SELECT i.*,b.reporting,b.rate_ppm AS booking_rate, c.rate_ppm AS closing_rate,
         CAST(ROUND(i.face_minor*b.rate_ppm*0.000001,0) AS BIGINT) AS booked,
         CAST(ROUND(i.open_minor*b.rate_ppm*0.000001,0) AS BIGINT) AS open_at_issue,
         CAST(ROUND(i.open_minor*c.rate_ppm*0.000001,0) AS BIGINT) AS open_reporting,
         COALESCE(m.net_cash,0) AS net_cash, IFF(i.side='AR',1,-1) AS direction
  FROM open_items i JOIN fx_rates b
    ON b.tenant_id=i.tenant_id AND b.currency=i.currency AND b.rate_date=i.issue_date
  JOIN fx_rates c ON c.tenant_id=i.tenant_id AND c.currency=i.currency AND c.rate_date=i.as_of_date AND c.reporting=b.reporting
  LEFT JOIN money_in_bank m ON m.tenant_id=i.tenant_id AND m.invoice_id=i.invoice_id AND m.reporting=b.reporting
)
SELECT *, direction*(net_cash-booked+open_at_issue) AS realized,
          direction*(open_reporting-open_at_issue) AS unrealized FROM valued;

CREATE OR REPLACE VIEW fx_portfolio AS
SELECT side,currency,reporting,COUNT(*) AS documents, SUM(face_minor) AS face_minor,
       SUM(paid_minor) AS paid_minor, SUM(open_minor) AS open_minor,
       MAX(closing_rate) AS closing_rate, SUM(booked) AS booked, SUM(net_cash) AS net_cash,
       SUM(open_reporting) AS open_reporting, SUM(realized) AS realized, SUM(unrealized) AS unrealized,
       SUM(IFF(age_days>0,open_reporting,0)) AS overdue,
       SUM(IFF(payment_state='Partial',1,0)) AS partial_count,
       SUM(IFF(age_days BETWEEN -30 AND 0,open_reporting,0)) AS due_next_30
FROM fx_items GROUP BY side,currency,reporting;
