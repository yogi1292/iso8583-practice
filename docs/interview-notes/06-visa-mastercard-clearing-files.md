# Visa and Mastercard clearing files

> **Version 1.1 · 30 Dec 2026** · [change history](README.md#change-history)

**Short answer to open with:**
> "After authorization, acquirers send the final transaction details to the network in batch **clearing files**. The network edits and routes them, and each issuer receives an **incoming clearing file** that it uses to post transactions, release holds and work out interchange. Visa uses **BASE II** files made of fixed-length **TC (transaction code) records**. Mastercard uses **IPM** files, which are **ISO 8583:1993 messages** inside a blocked binary file, through **GCMS**. Settlement amounts come in separate reports: **VSS** for Visa and **GCMS settlement reports** for Mastercard."

Real layouts come from licensed scheme manuals, such as Visa's BASE II clearing specifications and Mastercard's *IPM Clearing Formats*. The positions below follow commonly published versions. Fields change between releases, so check against the spec your bank uses before writing test cases from them.

Sample files to go with this note are in [../sample-files](../sample-files/README.md).

## 1. Visa: BASE II

### File names and flow
| Term | Meaning |
|---|---|
| BASE II | Visa's batch clearing system |
| Outgoing file | The acquirer sends its transactions to Visa. Often called the CTF (collection file). |
| Incoming file | Visa sends each issuer the transactions on its cards. Also called the ITF or incoming CTF. |
| Edit Package | Visa's software installed at the bank. It checks outgoing files and unpacks incoming ones. |
| VSS reports | Visa Settlement Service reports: VSS-110 (settlement summary), VSS-120 (interchange), VSS-130 and VSS-140 (fees and charges), VSS-900 (reconciliation). They arrive as TC46 records. |

### Record structure
- Fixed-length records of **168 characters**, often in EBCDIC on mainframes.
- Each record is a **TCR (Transaction Component Record)**. One transaction is a **TCR0**, which is required, plus optional extra records:
  - **TCR1**: extra merchant data (card acceptor ID, terminal ID, MOTO/e-commerce indicator)
  - **TCR5**: payment service data, including the **Transaction Identifier (TID)** and the authorized amount
  - **TCR7**: chip (EMV) data
- File order: **TC90** file header, then transactions, then **TC91** batch trailer and **TC92** file trailer, which carry the counts and amount totals.

### Transaction codes (TC)
| TC | Meaning | TC | Meaning |
|---|---|---|---|
| 05 | Sale (purchase) | 25 | Reversal of a sale |
| 06 | Credit (refund) | 26 | Reversal of a credit |
| 07 | Cash disbursement | 27 | Reversal of cash |
| 15 | Chargeback of a sale | 35/36/37 | Chargeback reversals |
| 16 | Chargeback of a credit | 10 / 20 | Fee collection / funds disbursement |
| 17 | Chargeback of cash | 52 | Request for a copy (retrieval) |
| 46 | VSS settlement reports | 90 / 91 / 92 | File header / batch trailer / file trailer |

> **TC 16 is not a refund.** TC 06 is the refund (credit voucher). TC 15, 16 and 17 are chargebacks ("dispute financial") of TC 05, 06 and 07. Some back-office training material gets this wrong.

### TC05 TCR0 layout (168 positions)
Checked field by field against Visa's *BASE II Clearing Interchange Formats, TC 01 to TC 49* (effective 16 October 2021).

| Pos | Len | Field |
|---|---|---|
| 1–2 | 2 | Transaction code (05) |
| 3 | 1 | TC qualifier |
| 4 | 1 | TCR sequence (0) |
| 5–20 | 16 | Account number (PAN) |
| 21–23 | 3 | Account number extension |
| 24–26 | 3 | Floor limit / CRB / PCAS indicators |
| 27–49 | 23 | ARN (Acquirer Reference Number) |
| 50–57 | 8 | Acquirer business ID |
| 58–61 | 4 | Purchase date (MMDD) |
| 62–73 | 12 | Destination amount (issuer's currency) |
| 74–76 | 3 | Destination currency |
| 77–88 | 12 | Source amount (transaction currency) |
| 89–91 | 3 | Source currency |
| 92–116 | 25 | Merchant name |
| 117–129 | 13 | Merchant city |
| 130–132 | 3 | Merchant country |
| 133–136 | 4 | MCC |
| 137–141 | 5 | Merchant ZIP |
| 142–144 | 3 | Merchant state |
| 145 | 1 | Requested payment service |
| 146 | 1 | Number of payment forms |
| 147 | 1 | Usage code (1 = first presentment) |
| 148–149 | 2 | Reason code |
| 150 | 1 | Settlement flag |
| 151 | 1 | Authorization characteristics indicator |
| 152–157 | 6 | Authorization code |
| 158 | 1 | POS terminal capability |
| 160 | 1 | Cardholder ID method |
| 162–163 | 2 | POS entry mode |
| 164–167 | 4 | Central processing date (YDDD) |
| 168 | 1 | Reimbursement attribute |

### Sample TCR0
An Indian Visa card buys USD 100.00 at a New York store with chip and PIN. The issuer is billed INR 8,400.00. The record is exactly 168 characters.

```
05004111111111111111000   74000016299000000000014100000011226000000840000356000000010000840PRACTICE STORE           NEW YORK     US 541110001NY   1008E6933625 2 0563610
         1         2         3         4         5         6         7         8         9         0         1         2         3         4         5         6
123456789012345678901234567890123456789012345678901234567890123456789012345678901234567890123456789012345678901234567890123456789012345678901234567890123456789012345678
```
Decoded: TC `05` · PAN `4111111111111111` · ARN `74000016299000000000014` · purchase date `1226` · destination `000000840000` (INR 8,400.00) in `356` · source `000000010000` (USD 100.00) in `840` · MCC `5411` · usage code `1` · auth code `693362` · POS entry mode `05` (chip) · processing date `6361` (day 361 of 2026).

Real incoming files contain the full PAN. Never paste a real one into notes, tickets or chat.

### What a real incoming CTF looks like
One day's incoming file for one Indian acquirer, by record type (first 4 characters = TC, TC qualifier, TCR number):

| Records | Count | What they are |
|---|---|---|
| 9046… | 1 | File header (TC 90) |
| 1500, 1501, 1504, 1505 | 6 each | 6 chargebacks (TC 15) with TCR 1, 4 and 5 |
| 0400–0409 | 7 each | Reclassification advices (TC 04) |
| 3300 | 6 | TC 33 multipurpose records |
| 4600, 4601 | 2,247, 1,785 | **VSS settlement reports** (TC 46): VSS-110, 120, 130, 140, 210, 215, 230, 900 |
| 5600, 5601 | 25, 24 | TC 56 records (currency rates) |
| 9100, 9200 | 14, 1 | Batch trailers (TC 91) and file trailer (TC 92) |

So most of an acquirer's daily incoming file is **settlement reporting**, not transactions. The back office uses the TC 46 records to check what Visa will settle, and the TC 15 records to open chargeback cases.

## 2. Mastercard: IPM through GCMS

### File names and flow
| Term | Meaning |
|---|---|
| GCMS | Global Clearing Management System, Mastercard's clearing platform |
| IPM | Integrated Product Messages, the clearing message format |
| T112 | The common bulk file ID for the incoming IPM clearing file (presentments, chargebacks, fees) |
| MPE | Member Parameter Extract: reference tables such as BIN ranges, currencies and interchange rules |
| Settlement reports | GCMS settlement position and reconciliation reports, delivered as separate bulk files |

### Record structure
- Every record is an **ISO 8583:1993 message**: MTI, bitmap, data elements.
- **Binary EBCDIC**, with each record preceded by a **4-byte length (RDW)**. Files are often "**1014-blocked**", meaning the stream is cut into 1014-byte blocks. You can't read the file in a text editor, so use a parser or an IPM viewer tool.
- Mastercard-specific data goes in **PDS (Private Data Subelements)** inside DE 48 and DE 62, and in DE 123–125. Each PDS is coded as `TTTT` (tag) + `LLL` (length) + data.

### Message types (MTI + DE 24 function code)
| MTI | DE 24 | Meaning |
|---|---|---|
| 1644 | 697 | File header |
| 1240 | 200 | First presentment (like Visa TC05/06/07) |
| 1240 | 205 / 282 | Second presentment, full / partial (the merchant's representment) |
| 1442 | 450 / 453 | First chargeback, full / partial |
| 1442 | 451 / 454 | Arbitration chargeback, full / partial |
| 1644 | 603 | Retrieval request |
| 1740 | 700 / 780–783 | Fee collection / fee returns |
| 1644 | 691 | Message exception (a record Mastercard rejected) |
| 1644 | 695 | File trailer (counts and amount checksum) |

### Key fields in a 1240 presentment
| DE | Name |
|---|---|
| 2 | PAN |
| 3 | Processing code |
| 4 | Transaction amount |
| 5 / 6 | Reconciliation / cardholder billing amount |
| 9 / 10 | Conversion rates |
| 12 | Local date/time (YYMMDDhhmmss) |
| 22 | POS data code (12 positions, 1993 style) |
| 24 | Function code |
| 25 | Message reason code (used in chargebacks) |
| 26 | MCC |
| 30 | Original amounts (for partial chargebacks) |
| 31 | ARD (Acquirer Reference Data, 23 digits, same idea as Visa's ARN) |
| 32 / 33 | Acquiring / forwarding institution ID |
| 37 | Retrieval reference number |
| 38 | Approval code |
| 42 / 43 | Card acceptor ID / name and location |
| 48 | PDS data |
| 49 / 50 / 51 | Currencies (transaction, reconciliation, billing) |
| 55 | Chip data |
| 63 | Transaction life cycle ID (links back to the authorization) |
| 71 | Message number (position in the file) |
| 93 / 94 / 100 | Destination / originator / receiving IDs |

**PDSs that come up in interviews:**
`0105` File ID (file type + date + processor ID + sequence) · `0122` processing mode (test or production) · `0148` currency exponents · `0158` business activity (includes the interchange rate designator) · `0165` settlement indicator · `0191` originating message format · `0301` file amount checksum · `0306` file message count.

### Sample 1240 first presentment (decoded view)
```
RDW   : 0x0000018C                       (record length)
MTI   : 1240
DE 2  : 5555555555554444                 PAN
DE 3  : 000000                           Purchase
DE 4  : 000000010000                     USD 100.00 (transaction)
DE 6  : 000000840000                     INR 8,400.00 (cardholder billing)
DE 10 : 78400000                         Billing conversion rate (84.0000)
DE 12 : 261226142305                     26-12-26 14:23:05
DE 22 : 510101513001                     POS data code (chip, PIN)
DE 24 : 200                              First presentment
DE 26 : 5411                             Grocery
DE 31 : 75400016299000000000016          ARD
DE 32 : 004000                           Acquirer ID
DE 37 : 629923000002                     RRN
DE 38 : 188936                           Approval code
DE 42 : PRACTICEMID0001
DE 43 : PRACTICE STORE\NEW YORK\10001   USA
DE 48 : 0158 010 MCC5411  1  0165 001 M  0148 008 84023562
DE 49 : 840   DE 51 : 356
DE 63 : MCC123456 1226                   Life cycle ID, links to the authorization
DE 71 : 00000002                         Message number in the file
```

## 3. Visa vs Mastercard at a glance

| | Visa BASE II | Mastercard IPM (GCMS) |
|---|---|---|
| Format | Fixed-length 168-character TCRs | ISO 8583:1993 messages, binary, RDW plus 1014 blocking |
| Encoding | EBCDIC or ASCII | EBCDIC |
| Transaction type | TC code (05/06/07…) | MTI + DE 24 function code |
| Presentment | TC05 / 06 / 07 | 1240-200 |
| Chargeback | TC15 / 16 / 17 | 1442-450 |
| Header / trailer | TC90 / TC91 / TC92 | 1644-697 / 1644-695 |
| Reference number | ARN (23 digits) | ARD in DE 31 (23 digits) |
| Link to the authorization | TCR5 Transaction ID (matches the auth's DE 62.2) | DE 63 life cycle ID (Banknet reference) |
| Settlement | VSS reports (TC46) | GCMS settlement reports |

## 4. What the issuer does with an incoming file (and what QA tests)

1. **Validate the file**: the header and trailer are present, the record count and amount totals match, the file sequence is the next one expected, and the file isn't a duplicate.
2. **Match each record to its authorization** using TID or life cycle ID, PAN, auth code and amount.
3. **Post the transaction** to the cardholder's account and **release the hold**.
4. **Handle exceptions**: no matching authorization (force post), amount different from the auth (tip, hotel or fuel pre-auth), authorizations that never clear (release the hold after N days), duplicate presentments.
5. **Calculate fees**: interchange, plus forex markup for cross-border transactions.
6. **Reconcile** the cleared totals with the VSS or GCMS settlement report and with the general ledger.

**Common test cases:** wrong record count in the trailer, duplicate file, missing header, amount higher than the authorization, a clearing record with no authorization, currency conversion, partial reversal, refund (TC06 / 1240 with processing code 20), and a chargeback with a reason code.

## 5. Other daily files

BIN files (Visa ARDEF, Mastercard T067/T068, RuPay 81–84), currency files (Mastercard **T057**) and dispute files (Visa TC 33 VCR, Mastercard TQR4) are covered in [note 10](10-rupay-and-switch-operations.md#10-back-office-the-interchange-clearing-module), with the T057 layout decoded.

## 6. Practise with the simulator

The simulator writes practice versions of these files at **option 14 (cutover)**:
- `VISA_BASEII_CLEARING_<date>_<seq>.txt` with TC05 records
- `MC_IPM_T112_CLEARING_<date>_<seq>.txt` with 1240-200 records
- `VISA_VSS_SETTLEMENT_…` and `MC_SETTLEMENT_REPORT_…`
- `AUTHLOG_…csv`, the authorization log to match against

These are simplified pipe-delimited layouts, not the real fixed-width or binary formats, but they follow the same structure: header, detail and trailer records, ARNs, counts and totals. A good exercise is item 7 in the README: write a reconciliation job that matches `AUTHLOG` to the clearing files by RRN and auth code.
