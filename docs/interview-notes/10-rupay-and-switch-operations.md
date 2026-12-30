# RuPay and switch operations: timeouts, stand-in, keys, MAC, chip and back office

> **Version 1.1 · 30 Dec 2026** · [change history](README.md#change-history)

What the network specs say about running an issuer or acquirer switch day to day, beyond "build a message, get a response". Written in my own words from the specs and training material listed below; nothing is copied, and no key values or card numbers from them appear here.

**Sources read (30 Dec 2026):**

| Source | Version | How much was read |
|---|---|---|
| RuPay Online Switching Interface Specification | v1.20 (2022) | Contents, chapters 3–6, DE 39, 48, 60, 70, issuer compliance |
| RuPay MAC Functionality Overview | v2.2 (Jul 2021) | All |
| RuPay Dual Interface Issuer Host Implementation Guide | 2.2 (Apr 2021) | All |
| RuPay qSPARC Contact Issuer Host Test Plan | 1.4.2 (Nov 2021) | Test case list and a sample case |
| RuPay NIV Test Tool, Member Bank User Guide | 2.0 (Sep 2020) | All |
| Mastercard Customer Interface Specification (CIS) | 10 Dec 2024 | Response times, DE 60, DE 70 |
| Visa BASE II Clearing Interchange Formats, TC 01–49 | 16 Oct 2021 | Contents, TC 05 TCR 0 |
| VisaNet Authorization-Only Online Messages | 15 Apr 2023 | Contents and chapters 1–2 only |
| Mastercard IPM Clearing Formats | – | Checked by topic |
| Back-office training (interchange module, accounting) and real sample files (Visa CTF, Mastercard T057) | – | All |

Abbreviations are explained in the [glossary](09-glossary.md).

---

## 1. Message basics on RuPay

- **Header:** a 2-byte binary length in front of every message (the length does not count itself). The simulator uses the same framing.
- **ISO 8583:1987**, primary, secondary and a third bitmap (fields 130–192).
- **SMS and DMS:** RuPay carries both single message (0200, money moves at once: ATM, most debit POS) and dual message (0100 then clearing).
- **Matching a response to its request (RuPay):** DE 2 PAN, DE 11 STAN, DE 32 acquirer ID, DE 37 RRN, DE 41 terminal ID. An error in any of these makes NPCI reject the message.
- **Matching on Visa (V.I.P.):** DE 32, 37, 41, 42 and 63.1 (network ID). Visa does **not** use DE 7 or DE 11 to match a response, only to spot duplicates. A reversal is matched on PAN, DE 38, DE 37 and DE 62.2 (transaction ID); **the amount is never a match key**, because of partial reversals and currency conversion.

## 2. Timeouts: how long each side waits

| Network | Issuer must answer within | What happens if it does not |
|---|---|---|
| RuPay | **15 seconds** | NPCI answers the acquirer **91**, sends the issuer a reversal advice (with 91) through SAF, and rejects the late response when it arrives |
| Mastercard credit POS | 9 s (7 s in BR, CA, GB, US) | Stand-in (alternate issuer) decides; acquirer waits at least 12 s |
| Mastercard POS PIN for credit, Maestro, Cirrus ATM | 18 s | Acquirer waits at least 24 s |
| Mastercard ATM | 12 s | Acquirer waits at least 18 s |
| Visa (repeat rule) | – | An acquirer with no response waits **at least 15 s** before sending a repeat (0101) |

**SAF (store and forward):** reversals and advices the other side has not acknowledged are queued and sent again when it is back. On RuPay an unacknowledged SAF item is retried **3 times**, then purged and taken into settlement. NPCI can also mark an issuer node offline after a set number of consecutive timeouts.

**Interview line:** "A timeout is never just a decline. The acquirer or network must reverse, and the reversal goes through SAF until it's acknowledged. So in testing I check the decline, the reversal, the SAF retry and the settlement effect."

## 3. Stand-in processing (STIP)

When the issuer is signed off, times out or is unavailable, the network decides on the issuer's behalf using limits the issuer gave it, then tells the issuer with an **advice (0120)**. The issuer **cannot decline** an advice; it must acknowledge it (0130) and post it, because it is liable for what stand-in approved.

**Why stand-in happened (DE 60):**

| Reason | RuPay DE 60 | Mastercard DE 60 subfield 1 |
|---|---|---|
| Issuer signed off | 1001 | 101 |
| Issuer timed out / not responding | 1002 | 102 |
| Issuer unavailable | – | 103 |
| Small ticket STIP | 1003 | – |

RuPay specifics:
- **Small ticket STIP:** the issuer can let NPCI approve every transaction below an amount, per BIN, on every channel, without ever sending it to the issuer. The issuer still carries the liability.
- **Ceiling limits:** overall, per channel and per card, reduced by every stand-in approval and reset at end of day.
- **PIN in stand-in:** NPCI can verify PINs during STIP if the issuer uploads PIN offsets in a daily batch.
- **Chip cards:** for a chip transaction approved in STIP, DE 48 tag 060 = 1 tells a full-chip issuer it was approved in stand-in.
- **SAF** delivery of advices is an option per BIN.
- **Issuer rule:** check every advice (authorization and reversal) before posting, so a repeat is never posted twice.

## 4. Repeats and duplicates

| Case | Network rule | Response |
|---|---|---|
| Visa **0101** repeat, original was processed | Not processed twice | **94** |
| Visa 0101, original never arrived | Treated as a new request | Normal decision |
| Visa repeat of an ATM or full-financial transaction | Not allowed: the acquirer must reverse | – |
| Visa reversal repeat (0401/0421), original found | – | 76 (unable to locate previous message) |
| RuPay duplicate reversal | – | **98** |
| RuPay advice not acknowledged | NPCI sends the repeat advice up to 3 times | – |
| RuPay duplicate check | **NPCI does not check duplicates**: it routes them, so the issuer must | 94 |

Visa recommends at most three repeats per request.

## 5. Keys and key exchange

The key hierarchy between a bank and the network:

| Key | What it protects | How it is loaded |
|---|---|---|
| **ZMK** (zone master key) | Other keys while they travel | Once, by hand, as 2–3 clear components held by different custodians. Each component and the combined key have a **KCV** (key check value) |
| **ZPK** (zone PIN key) | PIN blocks (DE 52) | Under the ZMK: static, or changed online |
| **ZAK** (zone authentication key) | The MAC | Under the ZMK: static, or changed online |
| CVK1 / CVK2 | Card verification values (CVV, CVV2) | Under the ZMK |
| Chip master keys (AC, SMI, SMC) | ARQC/ARPC and issuer scripts | Under the ZMK |

A key test sheet from a network therefore looks like: three clear ZMK components with check values, then each working key "encrypted under ZMK" with its check value. You only ever compare **check values**, never keys.

**Dynamic key exchange (network management, 0800/0810):**

| | RuPay DE 70 | Mastercard DE 70 |
|---|---|---|
| Sign-on / sign-off | 001 / 002 | 001 / 002 (by prefix), 061 / 062 (group) |
| Echo test | 301 | 270 |
| Cutover | 201 | – |
| Bank requests a new ZPK | 164 | 162 (solicitation) |
| Network sends a new ZPK | **184** | 161 (encryption key exchange) |
| Bank requests a new ZAK | 165 | – |
| Network sends a new ZAK | **185** | – |

On RuPay, NPCI is the **master**: it sends 0800 with DE 70 = 184 and DE 48 = the new key under the ZMK (32 hex for a double-length key) followed by a 6-character KCV. The bank decrypts it, checks the KCV, starts using it and answers 0810 with 00. Only double-length keys are exchanged today.

## 6. MAC (message authentication code) on RuPay

**Why:** to stop a "man in the middle" changing a message (say the amount) between the bank switch and NPCI.

- **Algorithm:** ANSI X9.19 retail MAC (ISO 9797-1 algorithm 3) with the double-length **ZAK**: single DES CBC over the data with the left half, then decrypt with the right half and encrypt with the left half.
- **Where:** DE 48 **tag 099** (an16).
- **Applies to:** 0100/0110, 0120/0121/0130, 0200/0210, 0220/0221/0230. **Not** to 0800 network management, 04xx reversals or QR OCT (DE 3 = 26).
- **Fields, in order:** MTI, DE 2, DE 3, DE 4, DE 11, DE 12, DE 37; responses add DE 38 (if present) and DE 39.

| Where the MAC fails | What happens |
|---|---|
| Acquirer → NPCI request: missing or wrong | NPCI answers the acquirer **89** |
| NPCI → issuer request: missing or wrong | Issuer answers **89**; NPCI tells the acquirer **20** (invalid response) |
| Issuer → NPCI response, financial and approved | NPCI reverses to the issuer with **89** and answers the acquirer **20** |
| Issuer → NPCI response, declined or non-financial | No reversal; acquirer gets 20 |
| NPCI → acquirer response, financial and approved | Acquirer reverses with **89** |

**QA test cases:** correct MAC; MAC missing; MAC of a different amount; MAC after a ZAK change (old key gives 89); MAC on a decline response; no MAC expected on 0800 and 0420.

## 7. Issuer compliance rules (RuPay)

- Verify everything that authenticates: PIN, OTP, ECI, CVD1, CVD2, iCVD, biometric.
- Answer within the timeout, or NPCI reverses and stands in.
- **Acknowledge every advice.**
- **Do not echo sensitive or device data:** DE 14, 18, 22, 25, 35, 45, 52, 61 and 63 must not be in purchase, e-commerce, balance inquiry or advice responses.
- **DE 38 on every approval**, or NPCI may reject the response.
- Purchase with cash back: cash amount in DE 54. Balance inquiry: balances in DE 54.
- CNP: DE 48 tag 053 (CVD2 match result) must be present.
- **Reversals can arrive up to 3 cutovers later** (each cutover cycle is 24 hours), so the issuer must still accept and post them after settlement.
- Always answer a reversal advice.

**RuPay response codes worth knowing** (beyond the usual 00, 05, 14, 51, 54, 55, 91):

| Code | Meaning |
|---|---|
| 20 | Invalid response (what the acquirer sees after a MAC failure at the issuer) |
| 71 | Deemed acceptance |
| 81 | Cryptographic error |
| 89 | Invalid MAC |
| 90 | Cutoff in process |
| 97 | Fallback transaction declined by NPCI |
| 98 | Duplicate reversal |
| E3 / E4 / E5 | ARQC / TVR / CVR validation failed at the issuer |
| I1–I7 | Transaction type, country, channel or currency not allowed for the acquirer or issuer |
| CI / CA | Compliance error, issuer / acquirer |

## 8. Chip (EMV) on the issuer host

What the issuer host does for a RuPay chip card (contact or contactless, called **qSPARC**):

1. **Derive the session key** from the issuer master key, PAN, PAN sequence number and ATC (EMV common session key derivation).
2. **Check the ARQC** (cryptogram version 5, triple DES) over the default data list: amount (9F02), other amount (9F03), terminal country (9F1A), TVR (95), currency (5F2A), date (9A), type (9C), unpredictable number (9F37), AIP (82), ATC (9F36) and IAD (9F10). Failure is **E3**.
3. **Check the IAD (9F10)**: length indicator (0F), CCI (B5), derivation key index, **CVR** (card verification results), counters (global and service balance), issuer discretionary data. Also the TVR (**E4**) and CVR (**E5**).
4. **Build tag 91 (issuer authentication data)**, 16 bytes:

| Bytes | Content |
|---|---|
| 1–4 | ARPC (EMV ARPC method 2: over the ARQC, CSU and proprietary data) |
| 5–8 | CSU (card status update): `80 C4 00 00` approved, no balance change; `80 C4 40 00` credit the card balance; `80 C4 80 00` debit it; `80 00 00 00` declined |
| 9–16 | Issuer proprietary data (format B for purchase and Money Add) |

5. Return DE 55 with tag 91 (and issuer scripts, if any), DE 23 card sequence number and DE 48 tag 054.

**Product types:** Type 1 = purchase, purchase with cash back and cash at POS, contact and contactless. Type 2 adds offline balance (Money Add, service creation, balance enquiry). **Contactless has no fallback** and no PIN below the CVM limit; contact always needs a PIN.

**Typical issuer certification cases** (qSPARC test plan, 103 cases): mandatory DE 55 present / one tag missing / an optional tag / an erroneous tag; PIN try limit exceeded; offline authentication failed; CVR failure; fallback (and fallback with a bad CVD); one or several issuer script commands; wrong iCVD; reversal advice with and without DE 55 and with script results; global balance add / deduct; different CVN types; plus non-chip services: PIN change, mini statement, mobile banking registration, Aadhaar seeding, cheque book, statement request, card-to-card transfer, interoperable cash deposit.

## 9. Certification with NPCI: the NIV tool

NPCI's **NIV (Network Integration Validation)** tool simulates the other parties so a bank can certify its systems:

| Project type | Certifies |
|---|---|
| **DeV** (device validation) | The acquirer's terminals (L3 testing), with card logs uploaded in L1 format |
| **AV** (acquirer validation) | The acquirer host |
| **IV** (issuer validation) | The issuer host |

- **Comfort (server) mode:** NIV connects straight to the bank's host and plays the network. **UAT (client) mode:** NIV sits on the real network with the other host.
- Test cases come from the bank's **PIF** (product information form).
- For every case NIV shows the pass criteria as rows: data element, expected value, actual value, OK / NOK. One NOK fails the case.
- Status colours include pass, pass and reviewed, fail and reviewed, fail with waiver, tool fail.
- An end-of-day report (XLS and XML) is the evidence for sign-off.
- Some issuer cases need manual changes to the card profile (ATC, IAD, iCVD, CVR, 9F10), then a revert afterwards.

A bank's own test tracker mirrors this: one row per case (for example `RUPAY.QIC.028.00_Case01`), masked PAN, RRN, reviewer status, bank comments, NPCI comments.

## 10. Back office: the interchange (clearing) module

The flow in a typical back-office product:

1. **Raw files in:** the switch's transaction log (PTLF), the draft capture file (DCF), the payment gateway's capture file.
2. **Settlement module:** load, validate, reconcile, apply merchant commission.
3. **Switch process → outgoing:** build each network's outgoing clearing file for off-us transactions (on-us ones only for reporting). Transactions with missing or bad mandatory fields go to an **exception report** and can be reprocessed.
4. **Network edits:** rejected records come back (for Mastercard, the **EP100A** edit package report).
5. **Incoming files:** matched to what was sent out; a match updates the settlement date.
6. **Fees, journal vouchers and reports.**

**Files the module loads every day:**

| Purpose | Visa | Mastercard | RuPay |
|---|---|---|---|
| BIN / account range | ARDEF extract | **T067** daily update, **T068** full replacement (MPE) | 81–84 BIN files, processed in order, each replacing the last |
| Currency rates | Rate records in the incoming file (the sample CTF has TC 56 records; the TC 01–49 manual does not cover them, so confirm in Visa's other volumes) | **T057** currency conversion rate file | NPCI currency file |
| Incoming clearing | **CTF** (BASE II incoming) | **T112** (IPM incoming), T113 | NPCI incoming files |
| Disputes | **TC 33 VCR** records | **TQR4** report | – |

Every load is checked for **format** (invalid file), **duplicates** (same file twice is refused) and **empty files**, is recorded in a process log with a record count, and can be rolled back (except where a file fully replaces the previous one).

**The T057 file decoded** (from a real file; field meanings worked out from the data, not from the Mastercard manual):

```
H202701090600001                                     header: H + date and time + 1 character
D3568402MD000000834666000000000835000000000000835334000999999999999999
│└┬┘└┬┘│└┤└─────┬───────┘└─────┬───────┘└─────┬───────┘└─────┬───────┘
│ │  │ │ │      buy            mid             sell           (not used)
│ │  │ │ └ 2 flag characters (MD / FD in the sample)
│ │  │ └ decimals of the currency (2 for INR, 0 for JPY, 3 for BHD)
│ │  └ base currency: 840 (USD)
│ └ currency: 356 (INR)
└ D = detail record
T000008...                                           trailer: record count
```

Rates have **7 implied decimals** and give units of the currency per 1 USD: 835000000 = 83.5000000 INR per USD. To get INR per EUR: INR-per-USD / EUR-per-USD. In the real file the mid rate is exactly halfway between buy and sell.

**A real Visa incoming CTF** (one day for one acquirer) contained mostly **TC 46** settlement report records (VSS-110, 120, 130, 140, 210, 215, 230 and 900), a few **TC 15** chargebacks with their TCR 1/4/5, **TC 04** reclassification advices, **TC 33** records, **TC 56** records, and the **TC 90 / 91 / 92** header and trailers.

> **Correction to the training notes:** they list Visa TC 16 as "refunds". In BASE II, **TC 06** is the refund (credit voucher); **TC 16** is a chargeback of a credit voucher. TC 15/16/17 are chargebacks of 05/06/07, TC 25/26/27 reversals, and TC 35/36/37 chargeback reversals.

**Dispute management:** chargebacks are read from the incoming file and each gets a case number. Merchants can be debited automatically (or only after the dispute closes, for key merchants), sent intimation letters and reminders within the time limit. Every financial step goes through **maker-checker**, and a credit to the merchant can never exceed the debit.

## 11. Accounting

- **Journal voucher (JV):** one accounting entry: date, debit account, credit account, amount, narration.
- **General ledger (GL):** every entry, grouped by account.
- **TTUM** (the training deck expands it as "transfer transaction upload maintenance"; it is the bulk upload format of core banking systems such as Finacle): a bank's bulk upload file that posts thousands of debits or credits at once, for example merchant settlement credits. The layout differs by bank.
- **Merchant settlement types:** *daily* (gross credited, fees deducted at day end), *monthly* (fees deducted at month end), *net* (credited net of MDR and GST at once).
- **Merchant statuses** that affect settlement: active, under risk review, pending with operations, blacklisted, deactivated.
- **Maker-checker:** the maker matches vouchers to the source file and confirms; the checker verifies and moves them to the GL. Both actions are stamped with user and date.
- Accounting is the last stage: PG / switch → reconciliation → interchange → settlement → accounting.

## 12. Practise it in the simulator

| Rule | Menu option | Test |
|---|---|---|
| RuPay MAC: correct, missing, wrong → 89 | 22 | `rupayMacOk`, `rupayMacMissingOrWrong` |
| Key exchange 184 / 185, bad KCV → 63, old key stays | 23 | `zpkExchange`, `zakExchange` |
| PIN blocks encrypted under the ZPK | 4, 5, 6 | `zpkExchange` |
| No echo of DE 14, 18, 22, 25, 35, 45, 52, 61, 63 | any | `noSensitiveEcho` |
| Duplicate reversal: RuPay 98, Visa 00 | 7 twice | `duplicateReversal` |
| RuPay reversal accepted until 3 cutovers have passed | 14, then 7 | `lateReversalAfterCutover` |
| Stand-in advice DE 60 reasons | 21 | `standInReason` |
| Visa 0101 repeat: 94, or new, or 12 for ATM | 24 | `repeatAuthorization` |
| T057 rate file | T | `t057Rates` |

The Visa field rules (85, DE 28, DE 54 type 57, reversal edits, 76) are in option 25 and `VisaRulesTest`; see [note 11](11-visanet-field-guide.md).

## 13. Interview questions this answers

- *"What happens when the issuer doesn't respond?"* Network timeout (RuPay 15 s, Mastercard 9–18 s by product), 91 or stand-in to the acquirer, reversal advice to the issuer through SAF, retried until acknowledged.
- *"What is a MAC and which messages carry it on RuPay?"* Section 6.
- *"How are keys exchanged with NPCI?"* ZMK by components with KCVs; ZPK/ZAK online with 0800 DE 70 = 184/185 and the key under the ZMK in DE 48.
- *"What is DE 60 in an 0120?"* The advice reason: why the network stood in.
- *"What's the difference between ARQC and ARPC?"* The card's cryptogram proving it is genuine, and the issuer's reply proving the response is genuine; tag 91 carries the ARPC and the card status update.
- *"Which files does the back office load daily?"* BIN, currency and incoming clearing files per network, plus dispute files (section 10).
