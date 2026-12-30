# STAN vs RRN

> **Version 1.0 · 25 Dec 2026** · [change history](README.md#change-history)

**Short answer to open with:**
> "Both are reference numbers in an ISO 8583 message. **STAN (DE 11)** is a 6-digit counter that the system sending the message uses to track its own messages. **RRN (DE 37)** is a 12-character reference that identifies the **whole transaction** for everyone involved, end to end. Merchants, acquirers and issuers use it for reconciliation, disputes and chargebacks."

## Side by side

| | **STAN** (System Trace Audit Number) | **RRN** (Retrieval Reference Number) |
|---|---|---|
| **ISO 8583 field** | DE 11 | DE 37 |
| **Format** | n6, numeric, 6 digits (000001–999999) | an12, alphanumeric, 12 characters |
| **Who creates it** | The system sending the message (terminal, acquirer host). Each hop may assign its own. | Usually the acquirer or terminal, once per transaction |
| **What it identifies** | A single **message** within one system | The whole **transaction** across all parties |
| **How unique** | Only within one system and a short time window. It rolls over after 999999. | Unique enough to find the transaction later, often for days or months |
| **Main use** | Matching a request to its response, catching duplicates, building reversals | Finding the transaction later, reconciliation, disputes, chargebacks, customer queries |
| **Lifetime** | Short. It only matters while the message is in flight. | Long. It's printed on the receipt and stored for disputes. |
| **Visible to the customer?** | Rarely | Often printed on the receipt as "Ref No." |

## Common format of the RRN
Many systems build it as **YDDDHHNNNNNN**: last digit of the year, day of the year (Julian), hour, then a 6-digit sequence that's often the STAN.
Example: `634614000123` is day 346 of 2026, at 14:00, sequence 000123.

## How they behave across a transaction

| Message | STAN | RRN |
|---|---|---|
| 0100 Auth request | 000123 | 634614000123 |
| 0110 Auth response | **000123** (echoed back) | **634614000123** (echoed back) |
| 0400 Reversal | **000124** (new message, new STAN) | **634614000123** (same transaction, same RRN) |
| 0410 Reversal response | 000124 | 634614000123 |

For a reversal, the original STAN goes into **DE 90 (Original Data Elements)** along with the original MTI, transmission date/time and acquirer ID. That's how the issuer finds the authorization to reverse.

## Key points interviewers look for
- **STAN changes with every new message. The RRN stays the same across all the messages of one transaction** (authorization, reversal, completion).
- A response must **echo both** values from the request. If it doesn't, that's a defect.
- **Duplicate detection:** the same STAN plus DE 7 (transmission date/time) plus terminal or acquirer ID within a short window means a duplicate message.
- **Disputes and chargebacks** use the RRN, not the STAN, because the STAN wraps around and isn't unique over time.
- **ARN (Acquirer Reference Number)** is a different, 23-digit number used in clearing and chargebacks. Interviewers sometimes ask about it as a follow-up.

## QA test ideas
- Check that the response echoes the same STAN and RRN as the request.
- Send a duplicate STAN in the same time window. The host should catch it or reject it.
- Check the rollover from STAN 999999 back to 000001.
- Check that a reversal keeps the original RRN and gets a new STAN, and that DE 90 carries the original data.
- Check the RRN format: 12 characters, padded correctly, no spaces.
