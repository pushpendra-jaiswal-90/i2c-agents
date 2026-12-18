# Event profiles

Field maps for JSON payment notifications: UPI provider webhooks and settlement files, and banks' API credit alerts.
`bank-remittance/parse_statement` (format `json` or `auto`) uses the profile the channel names, or tries each profile
here in name order, then the shipped ones (`rust/compute-mcp/profiles`: razorpay, razorpay-va, cashfree, bank-api),
then the built-in NPCI-style UPI default, and takes the first whose reference and amount fields
are present.

Every key is optional. Values are dotted paths into the JSON (`payload.payment.entity.amount`; `receivers.0.x` takes
the first element of an array). `amount_minor: true` when the provider sends paise. `status` empty means every
notification counts as money received; otherwise only `success_values` do. `filter_field`/`filter_values` keep only
the event types that mean money arrived. `items` points at the list when a payload carries several notifications.

Put your own `<id>.json` here (a file with a shipped id replaces it) and name the id as the channel's profile.
The shipped profiles follow those providers' published webhook shapes.
Check each against a sample payload from your own account before going live.
