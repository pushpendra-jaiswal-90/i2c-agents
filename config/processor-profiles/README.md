# Payment processor profiles

Field maps for processor webhooks, read by the payments service. Built in: Razorpay, Stripe, Cashfree, PayU, Adyen and
PayPal (`rust/compute-mcp/processors/`). Drop a JSON file here to add a processor or replace a built-in one (same `id`),
then `docker compose restart payments`. Copy a built-in file as the starting point:

- `event_field`: where the event name sits (`event`, `type`, `eventCode` ...).
- `kinds`: `captured`, `failed`, `refunded`, `settled`, each with the processor's event names and the dotted paths of
  `id`, `amount`, `currency`, `request_ref` (where the processor echoes our request id: notes, metadata, reference),
  `method`, `utr`, `fee`, `tax`, `error`, `payment_id` (refunds) and `payment_ids` (payouts). `a|b` tries `a` then `b`.
- `amount_minor`: true when amounts arrive in minor units (paise, cents).
- `signature`: how the processor signs webhooks: `razorpay`, `stripe`, `cashfree`, or `i2c` (X-I2C-Timestamp and
  X-I2C-Signature) for processors whose own scheme is not built in yet.

Connect a processor for a tenant by adding an `intake_channels` row with `kind='processor'` and `profile=<id>`
(the demo tenants have Razorpay, Cashfree and PayU on acme-in, and Stripe, PayPal and Adyen on acme-us). Its webhook
URL is `POST /api/collect/<tenant>/<processor>`.
