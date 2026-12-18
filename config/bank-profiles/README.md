# Bank profiles

Most Indian bank CSV/TSV/XLS-as-CSV exports are read without a profile: the parser finds the header row and maps
columns from common names (Narration, Chq./Ref.No., Withdrawal Amt., Deposit Amt., Value Dt, ...).

When a bank's export uses names the parser does not know, or a single Amount column with a Dr/Cr flag, add a profile
here (`<id>.json`) and either name the file `<id>__anything.csv` in the inbox, or pass `profile: "<id>"` to
`bank-remittance/parse_statement`. Every key except `id` is optional; columns left out are auto-detected.

UPI PSP notifications use a field map instead (`upi` profile: rrn, amount, payerVpa, payerName, payeeVpa, txnNote,
txnRef, status, txnDate, success_values). The defaults match the common NPCI-style callback.
