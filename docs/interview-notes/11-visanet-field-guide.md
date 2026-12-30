# VisaNet field guide: how Visa uses ISO 8583, field by field

> **Version 1.0 · 30 Dec 2026** · [change history](README.md#change-history)

How VisaNet (the V.I.P. system, authorization only) builds and checks its messages, with a comparison to RuPay, Mastercard and this repo's simulator. Written in my own words from my reading of the VisaNet spec; no text, tables or values are copied from it. The spec is marked Visa Confidential, so this note only describes what it covers.

**Source read (30 Dec 2026):** VisaNet Authorization-Only Online Messages, Technical Specifications (15 April 2023): contents, chapter 1 (message flows and matching), chapter 2 (message structure), chapter 3 (field description conventions) and chapter 4 (data field descriptions).

---

## 1. The big picture

| Topic | VisaNet | RuPay | Mastercard | This simulator |
|---|---|---|---|---|
| Encoding | Binary: numbers in packed BCD, text in EBCDIC, bitmaps and keys as raw bits | Not covered in these notes | Not covered in these notes | ASCII, jPOS ISO87APackager |
| In front of the MTI | 22-byte Visa header (longer in a reject) | 2-byte binary length | Not covered in these notes | 2-byte length (NACChannel) |
| Bitmaps | Up to 3; the third holds chip fields 130–152 | Up to 3 (fields 130–192) | Up to 2 | Up to 2 |
| Private fields | DE 44, 60, 62, 63, 126 (Visa defined) | DE 48 tags, DE 60 | DE 48 subelements, DE 61 | DE 48, 54, 60, 63 in practice layouts |
| MAC | DE 128 defined | DE 48 tag 099 | — | DE 48 tag 099 (RuPay only) |
| New working key | DE 105 or DE 110, check value in DE 48 usage 14 | DE 48 (key + check value), DE 70 = 184/185 | — | DE 48, DE 70 = 184/185 |

**Size rules worth knowing:**
- An odd number of digits gets a leading zero to fill the half byte (country and currency codes are 3 digits in 2 bytes).
- DE 22 is the exception: its 4th digit is a trailing zero.
- A variable BCD field's length byte counts digits; a text field's counts bytes.
- A 16-digit PAN is 9 bytes (1 length byte + 8 bytes), an amount 6 bytes, the PIN block 8 bytes.

**Two kinds of "no":**
- **Reject:** VisaNet bounces the message back to its sender because a field failed an edit. The reason is a 4-digit reject code in the reject header. The message never reaches the other side.
- **Decline:** the issuer (or STIP for it) answers with a DE 39 code.

Field edits and reject codes are the best source of negative test cases.

---

## 2. Matching messages to each other

| What is matched | Key fields on Visa |
|---|---|
| Response to its request | DE 32, 37, 41, 42 and 63.1 (not DE 7 or DE 11 alone) |
| Reversal to its original | PAN, DE 38, DE 37 and the transaction ID in 62.2; the amount is never a key |
| Life of one transaction (authorization, incrementals, reversals, clearing) | Transaction ID in 62.2, created by VisaNet in the first response |

Rules that follow from this:
- **DE 11 STAN** is non-zero and the same in the request, response and reversal. Changing it in a response is rejected (0514).
- **DE 37 RRN**: Visa suggests Julian date (yddd) + hour + STAN. The first 4 characters must be a valid Julian date (0094). An RRN cannot be reused within 48 hours (0600).
- **Incremental authorizations** reuse the original STAN, RRN and 62.2.
- An **AFD (fuel pump) confirmation advice** needs a new STAN, but the same RRN and 62.2 as the status check.

---

## 3. Field-by-field guide

### Account and processing code

| Field | Visa rule | Compared with |
|---|---|---|
| DE 2 PAN | Must match the PAN in track 2 or 1 (0521 / 0591). A PAN outside Visa's ranges gets 15. Returned unchanged in the response. With tokens, Visa swaps the token for the real PAN before the issuer. | Same idea on every network |
| DE 3 processing code | 00 purchase, 01 cash, 10 account funding, 11 quasi-cash, 20 refund, 26 original credit, 28 prepaid load, 30 balance inquiry, 34 mini statement, 39 eligibility, 40 transfer, 70 / 72 PIN change / unblock. Account types 00, 10, 20, 30, 40. | Simulator takes 31 or 30 for balance inquiry; Visa's spec lists 30 |
| DE 3 edits | MCC 6011 or 6010 needs type 01 (0610). Type 20 at MCC 6011 is rejected. The response's "from" account must match the request unless it was 00. A reversal keeps the original processing code. | |

### Amounts and currency

| Field | Visa rule |
|---|---|
| DE 4 | Includes any surcharge or ATM fee from DE 28. Zero only for verification (DE 25 = 51) or types 39, 70, 72; otherwise rejected (0009). Over a card product's maximum gets 13. Removed from balance inquiries. |
| DE 4 in a reversal | The authorized amount. After a partial approval, the approved amount, not the requested one. |
| DE 6, 10, 51 | Added by Visa for issuers billing in another currency. DE 10's first digit is the decimal position (69985022 = 9.985022). |
| DE 28 | C or D + 8-digit fee. Required on every Visa and Plus ATM transaction, zeros when there is no fee (0308 if missing). Example: cash 20, fee 1, so DE 4 = 21 and DE 28 = D + 1.00. |
| DE 49 | Currency of DE 4, DE 28, 61.1 and 95.1. A currency with 3 decimals must end in zero. |
| DE 54 | 20-character sets: account type + amount type + currency + C/D + 12-digit amount. Amount types: 01 ledger, 02 available, 57 original amount, 42 surcharge, 43 cumulative (incrementals). |
| DE 61.1 | Cashback amount, less than DE 4. Cashback can only be reversed in full and cannot be partially approved. |
| DE 95.1 | Partial reversal: the final amount. DE 4 keeps the authorized amount. Zero or equal to DE 4 is rejected (0115); more than DE 4 is rejected too. |

### Time and place

| Field | Visa rule |
|---|---|
| DE 7 | MMDDhhmmss in GMT, returned unchanged, copied into DE 90 of a reversal |
| DE 12 / 13 | Local time and date at the terminal; never in responses |
| DE 14 | YYMM. If missing but track data is present, Visa fills it in from the track. STIP declines expired cards with 54. |
| DE 15 | Settlement date, always set by Visa |
| DE 18 MCC | 6011 ATM, 6010 manual cash, 6012 financial institution, 5542 fuel pump |
| DE 19 | Acquirer's country |
| DE 41 / 42 / 43 | Terminal, merchant, name/city/country (25 + 13 + 2). Visa fills a blank DE 41 with 9s. A card-not-present merchant puts a phone number or URL where the city goes. ATMs need all three. |
| DE 59 | US / Canada state and postcode |

### POS data

**DE 22, POS entry mode:**

| Value | Meaning |
|---|---|
| 01 | Key entered (no track data allowed: 0611) |
| 02 | Stripe read, CVV check may not be possible |
| 05 | Contact chip |
| 07 | Contactless chip |
| 10 | Credential on file |
| 90 | Full stripe (track data required: 0142) |
| 91 | Contactless with stripe data |
| 95 | Chip read, CVV may not be possible |

The 3rd digit is PIN capability: 1 = can accept a PIN, 2 = cannot, 8 = PIN pad down. A PIN with 2 is rejected (0592); a PIN with 8 is rejected (0608).

**DE 25, POS condition code:** 00 normal, 01 cardholder not present, 02 unattended or ATM, 03 merchant suspicious, 05 card not present, 08 mail/phone/recurring, 51 verification only (amount must be zero: 0018), 59 e-commerce, 71 stripe unreadable, key entered. The issuer must return it unchanged. See also [note 04](04-de25-pos-condition-code.md).

**DE 60, additional POS data (12 digits):**

| Subfield | Values |
|---|---|
| 60.1 terminal type | 2 ATM, 3 unattended, 9 mPOS |
| 60.2 reading capability | 5 chip capable, 8 contactless only |
| 60.3 fallback | 1 or 2 when a chip card's stripe was used |
| 60.4 special condition | 7 crypto, 8 quasi-cash, 9 paying a debt |
| 60.8 MOTO / e-commerce | 01–04 mail/phone; 05 authenticated, 06 attempted, 07 not authenticated, 08 not secure |
| 60.10 | 1 terminal takes partial approvals, 2 estimated amount, 3 both |

RuPay uses DE 60 differently: for stand-in advice reasons (1001–1003). Mastercard puts the same kind of POS data in DE 61.

### Card data and PIN

| Field | Visa rule |
|---|---|
| DE 23 | Card sequence number; used to derive the chip key, so it must be sent unchanged |
| DE 35 / 45 | Track 2 / track 1. Separator is hex D in track 2. Only in the original request, never in a reversal (0699). |
| DE 52 | PIN block, 8 binary bytes. Never logged. Not allowed in reversals, advices or responses (0752). If Visa verifies the PIN itself, it removes DE 52 and DE 53. |
| DE 53 | 20 zone encryption, 01 DES, PIN block format 01 (ISO 0), key index 01 or 02. Usage 2 is TLV, for DUKPT and AWK/IWK details. |
| DE 26 | Maximum PIN length the terminal accepts (04–12) |
| DE 55 | Chip TLV data behind dataset ID 01. Must not carry tags 57, 5A, 5F24 or 99: those have their own fields. |

### Response fields

**DE 38, auth code:** 6 characters, uppercase letters and digits only. Required when DE 39 is 00, 10 or 85, and must be copied into the reversal. STIP builds its own code, so two transactions can get the same code.

**DE 39, response code: the Visa specifics**

| Code | Meaning | Note |
|---|---|---|
| 00 | Approved | The only valid issuer answer to a reversal or an advice |
| 10 | Partial approval | Needs 60.10 = 1 in the request (0733 otherwise) |
| 59 | Suspected fraud | Unlike other fraud codes, does not list the card in Visa's database |
| 76 | Reversal with no matching original | VisaNet only |
| 79 | Already reversed by VisaNet | |
| 80 | No financial impact (original was declined) | |
| 81 | PIN key error | VisaNet then starts a key change |
| 82 | CVV / iCVV / CAVV failed | |
| 85 | No reason to decline (verification) | |
| 94 | Duplicate | VisaNet only; DE 44.11 has the original code |
| N0 | Issuer asks VisaNet to stand in | |
| N7 | CVV2 failed | |
| 1A | Strong customer authentication needed | |
| Q1 | Card authentication failed | |
| R0 / R1 / R3 | Stop payment: one / all from merchant / all | |
| 01 / 02 | Referral | Rejected for Visa cards |

Decline codes fall into four retry categories:

| Category | Meaning | Merchant may retry? |
|---|---|---|
| 1 | Issuer will never approve | No |
| 2 | Cannot approve now | Up to 15 times in 30 days |
| 3 | Fix the data first | Yes, after correcting it |
| 4 | Generic | Up to 15 times in 30 days |

**RuPay comparison:** RuPay uses 98 for a duplicate reversal; on Visa a duplicate reversal is simply acknowledged.

**DE 44, extra results:**

| Subfield | Meaning |
|---|---|
| 44.1 | Who answered: issuer, STIP after timeout, STIP because the issuer was down. The acquirer only sees V. |
| 44.2 | AVS: Y full, A address, Z postcode, N none, R retry, U unavailable |
| 44.5 | CVV: 2 pass, 1 fail, 0 not checked |
| 44.8 | Chip cryptogram: 2 pass, 1 fail |
| 44.10 | CVV2: M, N, P, S, U |
| 44.11 | Original response code, sent with 94 |
| 44.13 | CAVV (3-D Secure) result |
| 44.14 | Mastercard merchant advice code (gateway) |
| 44.15 | Last 4 digits of the real PAN for tokens |

### Visa-only fields 62, 63, 126

| Field | What it carries |
|---|---|
| 62.1 ACI | The acquirer asks for a payment program (Y, P, I, R); Visa answers with the result (A, E, V, U...) or N / T if it did not qualify |
| 62.2 | Transaction ID: from the 0110, into every reversal and the clearing record (0153 if wrong) |
| 62.3 | Validation code over key fields (PAN, amount, MCC, entry mode, DE 38, DE 39...) so authorization and clearing match; or a downgrade reason |
| 62.4 / 62.5 | Market (A car rental, H hotel, B bill payment) and stay length in days |
| 62.20 / 62.23 | Merchant verification value; product ID (F Classic, P Gold, I Infinite...) |
| 63.1 | Network: 0002 Visa, 0004 Plus (ATM), 0000 Visa decides |
| 63.3 | Message reason; see the table below |
| 63.4 | Why STIP answered: 9001 signed off, 9011 line down, 9020 timeout, 9022 capacity limit (PACM), 9041 PIN error, 9054 chip cryptogram failed |
| 126.8 / 126.9 | 3-D Secure transaction ID (or token cryptogram) / CAVV |
| 126.10 | CVV2: presence flag (0 not sent, 1 present, 2 illegible, 9 not on card) + whether to return the result + value |
| 126.13 | C stored credential, I instalment, R recurring |
| 126.19 | Currency converted at the terminal (DCC) |

**63.3 message reason codes:**

| Code | Meaning |
|---|---|
| 2501 | Customer cancelled (ATM full reversal) |
| 2502 | Not completed (ATM full reversal) |
| 2503 | No confirmation from the terminal (ATM full reversal) |
| 2504 | Partial dispense (ATM partial reversal) |
| 2104 | Acquirer advice |
| 3900 | Incremental authorization |
| 3901 | Resubmission |
| 3902 | Delayed charge |
| 3903 | Reauthorization |
| 3904 | No-show |
| 5206 | Deferred authorization |

### TLV fields

DE 34 (3-D Secure, device and PSD2 exemption data), 56 (PAR, sender and recipient), 104 (business data: 57 OCT/AFT purpose, 5D instalments, 5F sender, 65 Mastercard data, 70 mini statement), 110 (key data, TR-31), 111, 114, 120, 123 (AVS and token data), 125 (original transaction data for merchant-initiated transactions).

All TLV fields share two rules: accept datasets and tags in any order, and skip tags you don't recognise instead of failing.

---

## 4. Reversals on Visa: the checklist

1. **MTI:** 0400 or 0420. Visa recommends 0420 advices for ATM reversals.
2. **Same values as the original:** STAN, RRN, DE 3, 32, 41, 42, the transaction ID in 62.2, and DE 38 if a response arrived.
3. **DE 90:** original MTI (must be 0100) + STAN + DE 7 + acquirer ID + forwarding ID.
4. **DE 4:** the authorized amount. After a partial approval, the approved amount.
5. **Partial reversal:** DE 95.1 = what stays charged, more than zero and less than DE 4. Example: $200 authorized, $100 spent gives DE 4 = 200, DE 95 = 100.
6. **Leave out:** track data (DE 35, 45), PIN (DE 52, 53).
7. **ATM reason in 63.3:** 2501–2503 for a full reversal, 2504 for a partial dispense. If missing, VisaNet sends 2501.
8. **ATM fee:** DE 28 carries the same fee as the original.
9. **What can come back:** 76 if VisaNet finds no original, 79 if VisaNet had already reversed it, 80 if the original was declined.

**Compared with RuPay:** RuPay answers 98 to a duplicate reversal and accepts late reversals for 3 cutovers. See [note 10](10-rupay-and-switch-operations.md).

---

## 5. Network management and keys

| DE 70 | Meaning |
|---|---|
| 071 / 072 | Sign-on / sign-off |
| 078 / 079 | Start / stop transmission |
| 101 | Key change request |
| 160 / 161 | Ask for a new acquirer / issuer working key |
| 162 / 163 | Visa delivers a new acquirer / issuer working key |
| 301 | Echo test |

Timers and rules:
- Visa sends an **echo at least every 5 minutes**; the endpoint must answer with 0810.
- A delivered key must be acknowledged within **10 seconds**. Visa retries once, then cancels.
- The key comes in DE 105 (or DE 110). Its check value is in DE 48 usage 14: "&" + the first 4 hex digits of zeros encrypted under the new key.
- **Wrong check value:** answer 0810 with DE 39 = 06.
- **Which key is being replaced:** working key 1 or 2, given in DE 53 positions 7–8.

**Compared with RuPay:** sign-on is 001, echo 301, and key exchange 184 (ZPK) / 185 (ZAK), with a 6-character check value in DE 48.

---

## 6. File maintenance (0302 / 0312)

| Field | Values |
|---|---|
| DE 91 action | 1 add, 2 change, 3 delete, 4 replace, 5 inquire |
| DE 101 file | E2 exception file, A2 address, P2 PIN verification, R2 risk limits, PF stop payments, M9 merchant file, TL transaction limit |
| DE 73 | Purge date (YYMMDD) |
| DE 127E.1 | Action code for STIP: 04 / 07 / 41 / 43 pick up, 05 decline, 11 VIP approve, 14 closed, 54 expired, A1–A9 daily limits, XA / XD send to issuer with a default |
| DE 127P.1 | 01 Visa PVV, 04 IBM PIN offset |
| DE 127R | Spending limits per category, one value for issuer available and one for issuer down |

This is how an issuer keeps Visa's stand-in up to date, like the STIP parameters an issuer sets with NPCI on RuPay.

---

## 7. Chip fields (third bitmap)

Visa can carry chip data as separate fields instead of TLV in DE 55. Each maps to an EMV tag:

| Field | Data | EMV tag |
|---|---|---|
| 130 | Terminal capabilities | 9F33 |
| 131 | TVR | 95 |
| 132 | Unpredictable number | 9F37 |
| 134 | Issuer application data (IAD), including CVR | 9F10 |
| 135 | Issuer discretionary data (rest of the IAD) | 9F10 |
| 136 | Cryptogram (ARQC / TC / AAC) | 9F26 |
| 137 | ATC | 9F36 |
| 138 | AIP | 82 |
| 139 / 140 | ARPC + response code, or ARPC + card status update | 91 |
| 142 | Issuer script | 71 / 72 |
| 143 | Script results | 9F5B |
| 144–149 | Transaction type, country, date, amount, currency, cashback amount used in the cryptogram | 9C, 9F1A, 9A, 9F02, 5F2A, 9F03 |
| 152 | New PIN, for an ATM PIN change | |

**Things to remember:**
- The ATC stays the same when the same transaction is retried (for example, after a wrong online PIN).
- In a reversal, the TVR and CVR hold their final values, not the ones from the request.

---

## 8. Practise it in the simulator

Simulator version 1.5.0 adds these Visa rules for Visa cards (PAN starting with 4). Use terminal option **25**, or see `VisaRulesTest`.

| Rule | How the simulator shows it |
|---|---|
| Account verification | 0100 with DE 4 = 0 and DE 25 = 51 gets **85**, an auth code and no hold; DE 25 = 51 with an amount gets 30 |
| Partial approval | 10, DE 4 = approved amount, and DE 54 adds the original amount as amount type **57** |
| Reversal after a partial approval | DE 4 must be the approved amount; the requested amount gets 30 |
| ATM access fee | Every Visa ATM withdrawal carries **DE 28** (D00000000 if no fee); missing gets 30. With a fee, DE 4 = cash + fee and the account is debited both. |
| Partial reversal edits | DE 95 = 0 or DE 95 = DE 4 gets 30 |
| No track or PIN in a reversal | DE 35, 45 or 52 in a reversal gets 30 |
| ATM reversal reason | DE 63 = 2501 (cancelled, 17), 2502 (fault, 22), 2503 (timeout, 68), 2504 (partial dispense); any other value gets 30 |
| Reversal with no original | **76** on Visa (25 on other schemes) |
| Duplicate full reversal | Acknowledged with 00 (RuPay gets 98) |
| Repeat 0101 | 94 if the original was processed; handled as new if not (since 1.4.0) |

Where the simulator responds 30, VisaNet would reject the message with the reject code shown in the host's reason.

**Not modelled:** the binary BCD/EBCDIC encoding, the Visa header, 62.2 transaction IDs, the third bitmap, and file maintenance.

---

## 9. Interview questions this answers

**Q: What is different about a Visa message compared with an ASCII ISO 8583 message?**
It is binary: packed BCD numbers, EBCDIC text, a 22-byte Visa header, and up to three bitmaps. A 16-digit PAN takes 9 bytes.

**Q: Which fields must a Visa reversal carry, and which must it not?**
It carries the same STAN, RRN, DE 3, 32, 41, 42, transaction ID (62.2) and auth code, with DE 90 pointing to the original. DE 4 is the authorized amount, and DE 95 is used for a partial reversal. It carries no track data and no PIN.

**Q: An ATM jammed and gave out only part of the cash. What does the acquirer send?**
A partial reversal (0420) with DE 95 = the amount dispensed and 63.3 = 2504, with DE 28 copied from the original.

**Q: What are 76 and 94?**
Both are sent only by VisaNet. 76: a reversal with no matching original. 94: a duplicate; DE 44.11 holds the original answer. An issuer that sends either is rejected.

**Q: How does partial approval work on Visa?**
The terminal says it supports partial approval with 60.10 = 1. The issuer answers 10 with the approved amount in DE 4 and the original amount in DE 54 (type 57). Any reversal uses the approved amount.

**Q: How do you check a card without charging it?**
Account verification: DE 4 = 0, DE 25 = 51. The answer is 85 (or a decline), and CVV2 or AVS results come back in DE 44.

**Q: Where do you see why STIP answered?**
63.4 in the advice to the issuer (for example 9020 when the issuer timed out). The acquirer only sees V in 44.1.

**Q: How does Visa keep the line and keys healthy?**
An echo (DE 70 = 301) at least every 5 minutes. Dynamic key exchange: 0800 with DE 70 162/163, the key in DE 105 and the check value in DE 48 usage 14, acknowledged within 10 seconds. A PIN key error (81) triggers an automatic key change.
