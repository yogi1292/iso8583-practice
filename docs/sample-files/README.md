# Sample clearing files

> **Version 1.1 · 30 Dec 2026** · history in the [notes index](../interview-notes/README.md#change-history)

Practice samples to go with [note 06](../interview-notes/06-visa-mastercard-clearing-files.md) and [note 10](../interview-notes/10-rupay-and-switch-operations.md). All card numbers are standard test PANs and all values are made up.

| File | What it is |
|---|---|
| `VISA_BASEII_INCOMING_SAMPLE_20261226.txt` | A Visa BASE II incoming file for an issuer: 15 records of exactly 168 characters |
| `VISA_BASEII_TCR0_LAYOUT.csv` | Field-by-field layout of the TCR0 record, with the sample values. Open it in Excel next to the file. |
| `MC_IPM_T112_INCOMING_SAMPLE_20261226_decoded.txt` | A Mastercard IPM incoming file (T112) shown as a decoded view, because the real file is binary |
| `T057_PRACTICE_09012027_01.A001` | A Mastercard T057 currency conversion rate file in the real record layout, with made-up rates for 8 currencies against USD. The simulator loads it with menu option T |

## What's in the Visa sample

| Line | Record | Meaning |
|---|---|---|
| 1 | TC90 | File header |
| 2–4 | TC05 TCR0, TCR1, TCR5 | International chip purchase, USD 100.00 billed as INR 8,400.00 |
| 5–7 | TC05 TCR0, TCR1, TCR5 | Domestic e-commerce purchase, INR 1,500.00 |
| 8–9 | TC06 TCR0, TCR1 | Refund, INR 500.00 |
| 10–12 | TC07 TCR0, TCR1, TCR5 | Cash at a bank branch, INR 5,000.00 |
| 13 | TC25 TCR0 | Reversal of the e-commerce sale (same ARN as lines 5–7) |
| 14 | TC91 | Batch trailer: 5 transactions, 12 TCRs, hash totals |
| 15 | TC92 | File trailer: 5 transactions, 15 records in all, hash totals |

**Which parts follow the published layout and which are simplified:**
- **TCR0** follows the BASE II TC05 positions, checked against Visa's *BASE II Clearing Interchange Formats, TC 01 to TC 49* (16 October 2021) (see the CSV).
- **TCR1, TCR5, TC90, TC91 and TC92** use a simplified practice layout. They show the right idea (merchant IDs in TCR1, transaction ID and authorized amount in TCR5, counts and totals in the trailers) but not the licensed positions.
- The trailer amounts are **hash totals**: the plain sum of the amount fields, ignoring currency and debit or credit. Source total 860000, destination total 1690000.

## Practice exercises
1. Cut each TCR0 into fields using the CSV positions, in Excel (Data → Text to Columns → Fixed width) or with a short script.
2. Check the trailers: count the transactions and TCRs, add up the amounts, and compare with TC91 and TC92.
3. Match the TCR5 transaction IDs and the auth codes to an authorization log.
4. Find the TC25 and work out the net amount the cardholder should pay for the e-commerce sale.
5. For the Mastercard sample, check that PDS 0306 (message count) and PDS 0301 (amount checksum) in the trailer match the records.
6. Decode one T057 detail record by hand (layout in note 10), then work out INR per EUR from the INR and EUR rows.
