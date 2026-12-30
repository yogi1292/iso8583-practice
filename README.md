# ISO 8583 practice simulator

> **Version 1.5.0 · 30 Dec 2026** · see [Version history](#version-history)

A small issuer host and terminal written in Java with jPOS. You can use it to practise card authorization testing on your own laptop:
- Sign-on, purchases, cash withdrawals and balance inquiries
- Declines, PIN tries, duplicates, timeouts and reversals
- International transactions and DCC (dynamic currency conversion)
- End-of-day clearing and settlement files for Visa, Mastercard, RuPay and Amex
- Mastercard rules (preauthorization, refunds, cash back, partial approval), ATM dispense outcomes, stand-in advices and reconciliation
- RuPay MAC, online key exchange, encrypted PIN blocks, and other network rules from the RuPay, Mastercard and Visa specs

Every message is printed field by field.

It is a learning tool, not a copy of Visa VTS or Mastercard MTF. Those are licensed tools for network members. This one follows the same ideas so you can practise the test thinking and talk about it in interviews.

## Requirements

- Java 17 or later (tested with Java 24)
- Maven 3.9

## Run it

Open two terminals in this folder.

**Terminal 1, the issuer host:**

```
run-host.cmd
```

**Terminal 2, the terminal / acquirer:**

```
run-terminal.cmd
```

Pick **1** to sign on first. Until you do, the host answers **91** to every transaction, the way a real switch rejects a terminal that hasn't signed on.

Both default to `localhost` port `8583`. To use another port: `run-host.cmd 9000` and `run-terminal.cmd localhost 9000`.

## Run the automated scenarios

```
mvn test
```

This runs 68 JUnit tests. Each test starts a fresh host on a free port, connects a terminal, signs on, and checks one scenario end to end over TCP. Reading these tests is a good way to see how ISO 8583 testing can be automated.
- `IssuerScenariosTest`: domestic authorization, declines, PIN, duplicates, reversals, timeout
- `InternationalAndFilesTest`: foreign currency, DCC, international on/off, and the end-of-day files
- `MastercardRulesTest`: preauthorization, incremental and completion, final authorization, refunds, purchase with cash back, partial approval
- `AtmAndBackOfficeTest`: balance inquiry codes 30 and 31, daily ATM limits, what the dispenser did (EJ and reversals), stand-in advices, reconciliation
- `RuPayAndNetworkTest`: MAC test vectors and RuPay MAC checks, ZPK and ZAK exchange, fields not echoed, duplicate and late reversals, stand-in reasons, Visa 0101 repeats, the T057 rate file
- `VisaRulesTest`: Visa account verification (85), partial approval with the original amount in DE 54, the ATM access fee in DE 28, and the Visa reversal edits (DE 4, DE 95, no track or PIN, DE 63 reason, 76)

## Test cards

| # | Card | PAN | Expiry | PIN | Status | Intl | Balance (INR) | Per-txn limit (INR) |
|---|---|---|---|---|---|---|---|---|
| 1 | Visa, active | 4111111111111111 | 2812 | 1234 | Active | Yes | 25,000.00 | 10,000.00 |
| 2 | Visa, low balance | 4000000000000002 | 2812 | 4321 | Active | Yes | 500.00 | 10,000.00 |
| 3 | Mastercard, expired | 5555555555554444 | 2401 | 1111 | Active | Yes | 10,000.00 | 10,000.00 |
| 4 | Mastercard, blocked | 5105105105105100 | 2812 | 2222 | Blocked | Yes | 10,000.00 | 10,000.00 |
| 5 | RuPay, reported lost | 6521000000000017 | 2812 | 3333 | Lost | Yes | 10,000.00 | 10,000.00 |
| 6 | RuPay, reported stolen | 6521000000000025 | 2812 | 4444 | Stolen | Yes | 10,000.00 | 10,000.00 |
| 7 | RuPay, active | 6521000000000033 | 2812 | 5555 | Active | Yes | 15,000.00 | 10,000.00 |
| 8 | Amex, active | 378282246310005 | 2812 | 6666 | Active | Yes | 50,000.00 | 25,000.00 |
| 9 | Mastercard, intl off | 5200828282828210 | 2812 | 7777 | Active | **No** | 20,000.00 | 10,000.00 |

These are well-known public test numbers and made-up numbers. Never type a real card into any practice tool.

The host keeps balances in memory, so restarting it resets every card. The scheme is worked out from the PAN's first digits: 4 Visa; 51–55 and 2221–2720 Mastercard; 34/37 Amex; 60, 65, 81, 82, 508 RuPay.

## What the host checks, in order

0. **MAC (RuPay cards only):** 0100, 0120/0121, 0200 and 0220 must carry a MAC in DE 48 tag 099 that matches the host's ZAK, or **89**. Responses get a MAC too. Not used for 0800 and 04xx
1. **Format:** DE 2, 3, 4, 7, 11 and 41 must be present, or **30**
2. **Duplicate:** same terminal (DE 41) + STAN (DE 11) + DE 7 seen before, so **94**
3. **Card lookup:** unknown PAN gives **14**
4. **Status:** lost **41**, stolen **43**, blocked **62**
5. **Expiry:** card expired, or DE 14 does not match the card, gives **54**
6. **Processing code (DE 3):** 00 purchase, 01 cash, 09 purchase with cash back (0200 only), 20 refund (0100 only), and balance inquiry as **30** (Mastercard's code) or **31** (Visa's and most host specs) are supported, anything else gives **12**
7. **PIN (DE 52):** the PIN block arrives encrypted under the ZPK (the terminal side encrypts it, as an acquirer switch would) and the host decrypts it. Wrong PIN gives **55**; the 3rd wrong try gives **75** and locks the PIN. Cash and balance inquiry need a PIN, so a missing DE 52 gives **55**
8. **International use:** a foreign currency (DE 49 ≠ 356) or a merchant outside India (DE 19 ≠ 356) on a card with international use turned off gives **57**
9. **Amount and currency:**
   - Zero gives **13**; an unsupported currency gives **13**
   - A foreign currency without DE 6 or DE 10 gives **30**
   - The INR billing amount over the per-transaction limit gives **61**
   - ATM cash (DE 3 = 01): the 6th withdrawal of the day gives **65**; going over INR 20,000 in a day gives **61**. A reversal gives the limit back
   - Billing amount plus issuer fees over the available balance gives **51**
10. **Mastercard rules:** an 0100 that is neither a preauthorization nor a final authorization gives **30**; refunds, cash back, partial approval (**10**) and **87** are covered in "Mastercard rules (options 15 to 20)" below
11. **Visa rules (Visa cards only):** DE 25 = 51 with DE 4 = 0 is an account verification and gets **85** with no hold (with an amount: **30**); an ATM withdrawal without DE 28 (access fee) gets **30**. See "Visa field rules (option 25)" below
12. **Approve with 00:** DE 38 auth code, DE 54 balances. Like a RuPay issuer, the host leaves DE 14, 18, 22, 25, 35, 45, 52, 55, 61 and 63 out of every response
    - A 0100 purchase **places a hold**: available drops, ledger does not (dual message)
    - A 0200 withdrawal **posts at once**: ledger and available both drop (single message)

Stand-in advices (0120, and repeats as 0121) get **0130 with 00**. An advice can't be declined: if the network approved, the host posts it even when that overdraws the account, because the issuer is liable for stand-in approvals. A repeat is acknowledged but not posted twice. If the network declined (DE 39 ≠ 00), nothing is posted. DE 60 should say why the network stood in: RuPay 1001 (issuer signed off), 1002 (timed out), 1003 (small ticket STIP); Mastercard style 101, 102, 103. A missing reason is reported as a compliance exception, but the advice is still posted.

Visa repeat authorizations (**0101**) get **94** if the original was already processed, are handled as new if it never arrived, and get **12** for ATM cash (repeats are not allowed for ATM).

Key exchange (0800, DE 70 = **184** new ZPK, **185** new ZAK): DE 48 = the new key under the ZMK (32 hex) + key check value (6 hex). A KCV that does not match gives **63** and the old key stays.

Reversals (0400/0420) are matched to the original using DE 90:

- Not found: **25**; Visa cards get **76** (unsolicited reversal)
- Already reversed: **00**, and nothing changes (duplicate reversal). RuPay cards get **98** (duplicate reversal)
- Already settled at the end-of-day cutover: **12**. After settlement the money has moved, so the correction is a refund or a chargeback, not a reversal. **RuPay is different:** an issuer may receive a reversal for up to 3 cutovers, so a RuPay reversal is accepted until 3 cutovers have passed
- Full reversal: the hold is released (or, for a 0200, the money is credited back), including the issuer's fee
- Partial reversal: DE 95 holds the amount that stays charged, in the transaction currency. The billing amount and fee are reduced in proportion
- Visa reversals are also checked: DE 4 must be the authorized amount (the approved amount after a partial approval), DE 95 must be more than zero and less than DE 4, no DE 35, 45 or 52, and an ATM reversal's DE 63 must be 2501–2504. A failure gets **30**

## Scenarios to try from the terminal

### Domestic

| Try this | Expect |
|---|---|
| Purchase before signing on | 91 |
| 1 sign-on, then 2 echo test | 0810 with 00 |
| Purchase INR 1,500 on card 1, then balance inquiry | 00; available 23,500.00 but ledger still 25,000.00 |
| Cash withdrawal INR 2,000 on card 1, then balance inquiry | 00; ledger and available both drop |
| Option 6 on card 1 with 31, and on card 9 with 30 | 00 both times: 31 is Visa's balance inquiry code, 30 is Mastercard's |
| Purchase INR 1,000 on card 2 | 51 |
| Purchase on card 3 | 54 |
| Purchase on card 1 with expiry 2711 | 54 (expiry mismatch) |
| Purchase on cards 4, 5, 6 | 62, 41, 43 |
| Purchase on PAN 4999999999999999 | 14 |
| Purchase INR 15,000 on card 1 | 61 |
| Cash withdrawal with PIN 9999 three times, then with 1234 | 55, 55, 75, 75 |
| Purchase, then option 9 (resend unchanged) | 00, then 94 |
| Purchase INR 1,000, then option 7 (full reversal), then 7 again | 00, 0430 00, then 00 with nothing changed |
| Purchase INR 1,000, then option 8 keeping INR 600 | Available goes back up by 400 |
| Option 10 | **76**: card 1 is a Visa card (other schemes get 25) |
| **Purchase of exactly INR 777.00** | See "The timeout scenario" |

### International and DCC

| Try this | Expect |
|---|---|
| Option 11, card 1, USD 100.00 | 00. DE 6 = INR 8,400.00, plus forex markup INR 294.00; hold INR 8,694.00 |
| Option 12, card 1, AED 200.00, PIN 1234 | 00. INR 4,574.00 + INR 160.09 markup posted to the ledger |
| Option 11, card 1, USD 150.00 | 61 (INR 12,600.00 is over the INR 10,000.00 limit) |
| Option 11, card 2, AED 21.50 | 51. INR 491.71 fits the INR 500.00 balance, but not with the markup (INR 508.92) |
| Option 11 or 13 on card 9 | 57 (international use is off) |
| Purchase on card 9 in INR | 00 (domestic is fine) |
| Option 13, card 1, EUR 50.00, choose 1 | Charged in EUR: about INR 4,735.13 including markup |
| Option 13, card 1, EUR 50.00, choose 2 | Charged in INR at the merchant's DCC rate: about INR 4,805.58 including the cross-border fee |
| Option 11, then option 7 | The whole hold is released, including the markup |
| Option 14 | Cutover, which writes the end-of-day files below |

### Mastercard rules (options 15 to 20)

These follow the Mastercard *Transaction Processing Rules* (June 2025), simplified for practice. Each 0100 carries **DE 60** in a 2-character practice layout modelled on Mastercard's DE 48 subelement 61: position 1 = the terminal supports partial approval, position 2 = final authorization. A preauthorization is marked with **DE 25 = 06** instead. In the Asia/Pacific region, every authorization above zero must be one or the other, so an 0100 with neither gets **30**.

| Try this | Expect |
|---|---|
| Option 15, card 1, INR 5,000 (hotel check-in) | 00. Preauthorization: INR 5,000 held |
| Then option 16, INR 2,000 | 00. Incremental: INR 7,000 held in total |
| Then option 16, INR 0 | 00. Total unchanged; only the 30-day chargeback protection period restarts |
| Then option 17, INR 6,500 (check-out) | 0230 with 00. INR 500 of the hold is released; INR 6,500 clears at the cutover |
| Option 15, then option 17 for more than the total | 13. Ask for an incremental preauthorization first |
| Option 4 (final authorization) INR 1,000, then option 17 with INR 900 | 13. A final authorization must clear for exactly the authorized amount |
| Option 18, card 2, INR 2,000 | 00, even though card 2 only has INR 500. Refunds are never answered 51 or 10. Available does not rise until the cutover posts the credit; the clearing file shows it as TC06 |
| Option 19, card 1, purchase 1,000 + cash 500, PIN 1234 | 00. INR 1,500 posted (DE 4 = total, DE 54 = cash) |
| Option 19 with no PIN | 55. Cash back always needs a CVM |
| Option 19 with cash over INR 2,000 | 61 (practice limit; real limits come from RBI circulars) |
| Option 19, card 8 (Amex), purchase 1,000 + cash 500 | **87**. Purchase only: INR 1,000 posted, DE 4 in the response = 1,000, no cash handed over |
| Option 20, card 2, INR 1,000 | **10**. Partial approval of INR 500, the card's whole balance; DE 4 in the response = 500 |
| Option 4, card 2, INR 1,000 | 51. The terminal did not say it supports partial approval |
| Option 5, card 2, INR 1,000 | 51. Cash is never partially approved |

### ATM, stand-in and reconciliation (options 5, 21 and R)

After an approved withdrawal (option 5 or 12), the terminal asks what the dispenser did. Each step goes to the ATM's electronic journal, `output/EJ_TERM0001_<yyyyMMdd>.txt`.

| Try this | Expect |
|---|---|
| Option 5, card 1, INR 1,000, dispenser choice 1 | Cash taken, no reversal |
| Option 5, INR 2,000, choice 2 (cardholder does not take the cash) | The ATM retracts the cash. **No reversal is sent**: Mastercard TPR 2.11.1 forbids an automatic reversal. The debit stands; the EJ shows RETRACTED |
| Option 5, INR 3,000, choice 3, INR 1,000 came out | 0420 with reason 22 and DE 95 = 1,000: INR 2,000 is credited back |
| Option 5, INR 1,500, choice 4 | Full 0420 reversal with reason 22 |
| Option 5, INR 1,500, choice 5 | The reversal is "lost": the customer is debited with no cash. Recon must catch it |
| Option 5 on card 1: INR 8,000, 8,000, then 8,000 | 00, 00, then **61** (daily limit INR 20,000) |
| Option 5 on card 1 six times, INR 100 each | The 6th gets **65** (5 withdrawals a day) |
| Option 21, card 2, cash INR 2,000, stand-in 00, then repeat y | 0130 with 00 twice. Card 2 had INR 500, so the ledger goes to −1,500 (shown as D in DE 54); the repeat is not posted again |
| Option 21 with stand-in 05 | 0130 with 00; nothing posted |
| Option 14, then **R** | The reconciliation report (below) |

**Reconciliation (option R, or `run-recon.cmd`)** reads the EJ, the `AUTHLOG` and the clearing files for today, matches them by RRN, and writes `output/RECON_<yyyyMMdd>.txt`:

```
A. ATM THREE-WAY: EJ <-> issuer auth log (matched by RRN)
RRN          PAN               REQUESTED ISSUER_DEBIT CASH_TAKEN  RETRACTED  RESULT    ACTION
636319000002 411111******1111    1000.00      1000.00    1000.00       0.00  MATCHED   dispensed and debited
636319000003 411111******1111    2000.00      2000.00       0.00    2000.00  WATCH     cash not collected and retracted: the debit stands, no automatic reversal ...
636319000004 411111******1111    3000.00      1000.00    1000.00       0.00  MATCHED   reversal worked: issuer debit matches the cash dispensed
636319000006 411111******1111    1500.00      1500.00       0.00       0.00  EXCEPTION customer debited INR 1,500.00 more than the cash taken: raise a credit adjustment ...

B. DUAL MESSAGE: approved authorizations <-> clearing records (matched by RRN and auth code)
RRN          PAN              CLEARING                   AUTHORIZED      CLEARED  RESULT    ACTION
636319000010 411111******1111 TC05 VISA_BASEII_CLEARING       700.00       700.00  MATCHED   cleared as authorized
```

- **MATCHED**: the money is right. **WATCH**: nothing is wrong yet, but someone must follow it up (retracted cash, an open preauthorization). **EXCEPTION**: an adjustment is needed (debited without cash, cash without a debit, a reversal that never arrived, a clearing amount that differs from the authorization, a clearing record with no approval).
- The report also does **cash balancing** for the ATM: notes out of the cassettes, cash taken, and what should be in the retract bin.
- Try it: edit an amount in a clearing file by hand and run R again. The recon reports an amount mismatch.

### RuPay and network operations (options 22, 23, 24 and T)

| Try this | Expect |
|---|---|
| Option 22, INR 500, MAC choice 1 | 00, and "MAC on the response: OK" |
| Option 22, MAC choice 2 (missing) or 3 (MAC of a different amount) | **89** invalid MAC |
| Option 23, ZPK, check value not damaged | 0810 with 00; then option 5 with the right PIN still gets 00, because both sides use the new ZPK |
| Option 23, ZAK, damage the check value | **63**; both sides keep the old ZAK |
| Option 4 on card 7 (RuPay), option 7, then option 7 again | 00, 0430 00, then **98** |
| Option 4 on card 7, option 14 twice, then option 7 | 00: a late RuPay reversal, within 3 cutovers |
| Option 4 on card 1 (Visa), option 14, then option 7 | **12**: Visa does not take reversals after settlement here |
| Option 4, then option 24 | 0101 repeat gets **94** |
| Option 21 with each stand-in reason | 0130 with 00; the host log names the DE 60 reason |
| Option T, then option 11 in USD | Rates now come from `docs/sample-files/T057_PRACTICE_09012027_01.A001`: USD 83.5000 instead of 84.0000 |

How the MAC is built, the key exchange and the other rules come from the specs summarised in [note 10](docs/interview-notes/10-rupay-and-switch-operations.md).

### Visa field rules (option 25)

Option 25 opens a small menu on the Visa test cards:

| Choice | Expect |
|---|---|
| 1 Account verification (DE 4 = 0, DE 25 = 51) | **85**, an auth code, no hold |
| 2 ATM INR 2,000 with an INR 20 access fee | 00; DE 28 = D00002000, DE 4 = 2,020; the ledger drops INR 2,020. Then option 7 reverses it with DE 63 = 2501 |
| 3 ATM withdrawal without DE 28 | **30** (VisaNet reject code 0308) |
| 4 Partial approval on card 2, then its reversal | **10** with DE 54 type 57 = INR 1,000.00 (original amount); the reversal sends DE 4 = INR 500.00 and gets 00 |
| 5 Purchase, then a reversal carrying track 2 | **30** (VisaNet reject code 0699) |

Also try option 10 (expect **76**: the first card is a Visa card), and option 5 with dispenser choice 3 (partial dispense): the reversal carries DE 63 = **2504**. What each rule means is in [note 11](docs/interview-notes/11-visanet-field-guide.md).

### The timeout scenario

A purchase or withdrawal of exactly INR 777.00 is approved by the host, but the response is sent 5 seconds late. The terminal waits only 3 seconds, so:

1. The terminal gives up and doesn't know whether the issuer approved.
2. It sends an **0420 reversal advice** with **DE 39 = 68** (response received too late) and DE 90 pointing at the original.
3. The late **0110** arrives and the terminal **discards** it, because it is waiting for the 0430.
4. The host processes the 0420 and **releases the hold**.

Do a balance inquiry afterwards: the money is back. This is one of the most common interview scenarios ("what happens if the network times out after the issuer debits the card?") and you can now show it.

## International transactions

When an Indian card is used abroad in the local currency:

| Field | Example (USD 100.00 in New York) | Who sets it |
|---|---|---|
| DE 4 Transaction amount | `000000010000` = USD 100.00 | Acquirer |
| DE 49 Transaction currency | `840` (USD) | Acquirer |
| DE 19 Acquiring institution country | `840` (US) | Acquirer |
| DE 43 Merchant name / location | `PRACTICE STORE  NEW YORK  US` | Acquirer |
| DE 6 Cardholder billing amount | `000000840000` = INR 8,400.00 | Network |
| DE 10 Conversion rate | `40840000` = 84.0000 (first digit = decimal places) | Network |
| DE 51 Billing currency | `356` (INR) | Network |

The issuer then adds its own **forex markup** (3.5% here) on top of DE 6. It checks the limit against DE 6 and the funds against DE 6 plus the markup.

In this simulator the terminal fills DE 6, DE 10 and DE 51 itself, playing the network's part.

Practice exchange rates (INR per unit): USD 84.0000, EUR 91.5000, GBP 108.2000, AED 22.8700, SGD 63.1000. These are fixed made-up rates, not live ones.

## DCC (dynamic currency conversion)

DCC is when a merchant abroad offers to charge you in your **home currency** (INR) instead of theirs. The merchant's DCC provider converts at its own rate, which includes a margin (4% here).

**On the message:**
- DE 4 is in INR and **DE 49 = 356**, because the cardholder chose INR.
- **DE 19 and DE 43 still show a foreign merchant.** It is a cross-border transaction even though the currency is INR.
- **No DE 6 or DE 10 from the network:** the conversion already happened at the terminal.
- DCC details travel in DE 48 in this practice layout: `DCC` + original currency + original amount + DCC rate + margin. Real networks carry DCC indicators in their own network-specific fields, so check your scheme's specification.

**On the issuer side:**
- **No forex markup,** because there is no currency to convert.
- Many Indian banks still charge a **cross-border fee on INR transactions at foreign merchants.** This simulator uses 1%; check your bank's actual fee schedule.

**Why it matters in interviews:**
- The cardholder can pay **twice**: the merchant's DCC margin plus the bank's cross-border fee. Option 13 prints both prices side by side.
- Testers check that DCC transactions are flagged correctly. They should get the cross-border fee, not the forex markup, and international-off cards must still decline them.

## End-of-day files

Option 14 sends **0800 with DE 70 = 201 (cutover)**. The host closes the business day, marks the day's approved transactions as settled, and writes these files to the `output` folder:

| File | What it is | Contents |
|---|---|---|
| `AUTHLOG_<yyyyMMdd>_<seq>.csv` | The issuer's own authorization log (the "switch log") | Every request and decision since the last cutover, approved and declined, with the approved amount and any DE 95 replacement amount |
| `VISA_BASEII_CLEARING_<date>_<seq>.txt` | Visa incoming clearing (BASE II) | One `TC05` record per cleared Visa purchase |
| `VISA_VSS_SETTLEMENT_<date>_<seq>.txt` | Visa settlement summary (VSS) | Totals, interchange, net amount the issuer pays Visa |
| `MC_IPM_T112_CLEARING_<date>_<seq>.txt` | Mastercard incoming clearing (IPM, T112) | One `1240-200` (first presentment) record per purchase |
| `MC_SETTLEMENT_REPORT_<date>_<seq>.txt` | Mastercard settlement position | Same totals as above for Mastercard |
| `RUPAY_CLEARING_<date>_<seq>.txt` | RuPay (NPCI) incoming clearing | One record per RuPay purchase |
| `RUPAY_NTSL_<date>_<seq>.txt` | RuPay NTSL (net settlement report) | Net amount for RuPay |
| `AMEX_SUBMISSION_<date>_<seq>.txt` | Amex submission / clearing detail | One record per Amex purchase |
| `AMEX_SETTLEMENT_<date>_<seq>.txt` | Amex settlement summary | Net amount for Amex |

Two more files are written outside the cutover: the terminal appends to `EJ_TERM0001_<yyyyMMdd>.txt` (the ATM's electronic journal) as ATM withdrawals happen, and option R writes `RECON_<yyyyMMdd>.txt`.

`<seq>` is `01` for the first cutover of the day, `02` for the next, and so on. Schemes with no transactions still get a file with zero records, the way real networks send empty files.

**Clearing files** use a pipe-delimited practice layout:

```
H|VISA|Visa BASE II incoming clearing (practice layout)|BUSINESS_DATE=2026-10-26|FILE_SEQ=01
# D|TXN_CODE|ARN|PAN|AUTH_CODE|RRN|AUTH_DATE_TIME|MCC|MERCHANT|ACQ_COUNTRY|TXN_CCY|TXN_AMOUNT|BILLING_CCY|BILLING_AMOUNT|CONVERSION_RATE|DCC
D|TC05|24000016299000000000014|411111******1111|693362|629923000002|2026-10-26 23:23:56|5411|PRACTICE STORE|840|840|100.00|356|8400.00|84.0000|N
D|TC05|24000016299000000000022|411111******1111|188936|629923000003|2026-10-26 23:23:56|5411|PRACTICE STORE|276|356|4758.00|356|4758.00||Y
T|DETAIL_RECORDS=2|TOTAL_BILLING_AMOUNT=13158.00
```

Things to notice:
- **Only 0100 purchases appear in clearing files.** 0200 cash withdrawals are single message: they were posted when authorized, so they appear only in the settlement report.
- **Reversed transactions don't appear.** A partially reversed one appears with the amount that stayed charged.
- **The ARN** (acquirer reference number) is 23 digits: format digit + acquirer BIN + date (YDDD) + sequence + Luhn check digit. Chargebacks and retrievals use it as the key.
- **The forex markup and cross-border fee are not in the clearing or settlement files.** They are the issuer's own income from the cardholder.
- **Settlement:** issuer pays = purchases + cash + ATM interchange (INR 19.00 per withdrawal) − purchase interchange earned (1.5%). These are practice rates.

### What the real files are called

Bank and processor teams usually know these files by the following names. Names, layouts and delivery differ by network, region and the services your bank subscribes to, so confirm against the specifications you work with.

| Scheme | Clearing | Settlement and reports | Reference data |
|---|---|---|---|
| **Visa** | BASE II incoming and outgoing clearing files, with transaction codes (TC05 sales, TC06 credits, TC07 cash, TC15–17 chargebacks, TC25–27 reversals) | VSS reports such as VSS-110 (settlement summary), VSS-120 (interchange), VSS-130/140 (fees), often delivered in the Edit Package report file | BIN and account range tables |
| **Mastercard** | IPM files through GCMS, commonly known by the bulk type T112. Binary ISO 8583:1993 records: 1240 presentments, 1442 chargebacks, 1644 file header/trailer, 1740 fees | Settlement position and reconciliation reports, delivered as separate bulk files | MPE (Member Parameter Extract) |
| **RuPay (NPCI)** | Domestic clearing raw data files per settlement cycle; RGCS for RuPay global clearing and settlement | NTSL (net settlement report) per cycle; NFS raw data and NTSL for ATM | NPCI BIN and participant files |
| **Amex** | Submission files from acquirers; Amex is closed loop, often issuer and acquirer at once | Settlement and reconciliation files, e.g. the GRRCN reconciliation file for merchants | — |

Real files are fixed-width or binary, not pipe-delimited. Use this simulator's files to practise the ideas: header/detail/trailer structure, record counts, hash totals, matching keys and net settlement.

## Reading the output

Each message prints like this:

```
>>> SENT  0100  Authorization request
    Bitmap  723C448108E08000  -> DEs 2,3,4,7,11,12,13,14,18,22,25,32,37,41,42,43,49
    DE 2   PAN - PRIMARY ACCOUNT NUMBER       411111******1111
    DE 3   PROCESSING CODE                    [000000]
    DE 4   AMOUNT, TRANSACTION                [000000150000]
    ...
```

Practise decoding the bitmap by hand: `7` = `0111`, so bits 2, 3 and 4 are on; `2` = `0010`, so bit 7 is on; and so on. If the first hex digit is 8 or more, bit 1 is on and a secondary bitmap follows (you'll see that on 0800, which carries DE 70).

Details worth noticing:
- **DE 7 is GMT and DE 12/13 are local time,** so they can show different dates.
- **DE 4 is in the minor unit:** `000000150000` = INR 1,500.00.
- **The response drops DE 14 and DE 52,** because sensitive data isn't echoed back.
- **DE 54 holds two 20-character balance entries:** account type + amount type (01 ledger, 02 available) + currency 356 + C/D + 12-digit amount.
- **DE 52 is a real ISO format 0 PIN block,** but it isn't encrypted here. In production the terminal encrypts it under the PIN key and the issuer's HSM verifies it.

## How this differs from real network simulators

| This tool | Real VTS / MTF / RuPay simulators |
|---|---|
| ISO 8583:1987 ASCII layout (jPOS ISO87APackager) for every scheme | Each network has its own spec: Visa BASE I headers and fields 62/63, Mastercard DE 48 subelements and DE 61, RuPay's own field usage; Amex uses 1993-version MTIs |
| 2-byte binary length header only | Network-specific headers |
| Practice keys in clear in the code; PIN blocks under a ZPK; RuPay MAC with a ZAK; ZPK/ZAK exchange | Keys only inside an HSM; ZMK loaded from components; TPK to ZPK translation |
| No EMV (DE 55) | ARQC validation, ARPC in the response |
| Visa rules on Visa cards (85, DE 28, DE 54 type 57, reversal edits, 76) in the ASCII layout | VisaNet: BCD/EBCDIC, 22-byte header, reject codes in a reject header, transaction ID in 62.2 |
| Practice exchange rates and fees, or a T057 file | Daily network rates, real interchange tables |
| Terminal fills DE 6 and DE 10 | The network converts and adds them |
| Pipe-delimited practice files | Fixed-width or binary files in each network's format |
| Balances in memory | Card management system and core banking |

## Practice exercises

Each one is a small, realistic change. Write a JUnit test for it first, then change the code until the test passes.

1. **Hold expiry:** release preauthorization holds after 30 days and final authorization holds after 4 days (the India domestic chargeback protection period), and test it with a clock you can move.
2. **Refund linked to its purchase:** for India domestic refunds, require DE 90 to point to the original purchase, and refuse a refund larger than it.
3. **MCC blocking:** decline gambling (MCC 7995) with 57 (transaction not permitted to cardholder).
4. **Check the network's conversion:** in `AuthEngine`, decline with 30 when DE 6 is not equal to DE 4 × DE 10.
5. **Stand-in limits:** give each card a stand-in limit and make the recon flag stand-in approvals above it.
6. **ARQC check:** add a DE 55 with tags 9F26, 9F02, 9F36 and 9F10 to chip purchases, verify a practice ARQC on the host, decline with E3 when it is wrong, and return tag 91.
7. **Member-requested key change:** let the host ask for a new key (0800, DE 70 = 164 / 165) and install the one the network sends back.
8. **Recon ageing:** make `Reconciliation` read several days of files and flag WATCH items older than their time limit (T+5 for ATM credit adjustments, 30 days for open preauthorizations) as EXCEPTION.

## Talking about it in an interview

You can say something like:

> "To keep my ISO 8583 skills sharp, I built a small issuer host and terminal with jPOS. It handles sign-on, 0100 and 0200, reversals with DE 90 and DE 95, duplicate detection, PIN tries and the timeout-then-reversal flow. It also covers international transactions with DE 6, DE 10 and the forex markup, DCC, and an end-of-day cutover that writes clearing and settlement files for Visa, Mastercard, RuPay and Amex. Following the Mastercard Transaction Processing Rules, it also does preauthorization with incremental authorization and completion, final authorization, refund authorization, purchase with cash back with the 87 response, and partial approval with 10. On the ATM side it handles daily cash limits, partial dispense and dispenser faults with the right reversals, and cash the customer didn't take, which must not be auto-reversed. It accepts stand-in advices (0120 and 0121 repeats), and an end-of-day reconciliation job matches the ATM journal, the issuer log and the clearing files by RRN. On the network side it follows the RuPay spec: a MAC in DE 48 tag 099 with the ZAK, online ZPK and ZAK exchange checked by key check values, PIN blocks encrypted under the ZPK, 98 for duplicate reversals and late reversals for 3 cutovers. For Visa it follows the VisaNet field rules: account verification with 85, the ATM access fee in DE 28, the original amount in DE 54 on a partial approval, the reversal edits on DE 4 and DE 95, ATM reversal reasons 2501–2504, and 76 for a reversal with no original. I automated 68 scenarios with JUnit over TCP."

Then be ready to explain any field, response code, scenario or file in this README.

## Project layout

```
src/main/java/practice/iso/
  IssuerHost.java      TCP server: receive, decide, respond
  AuthEngine.java      The issuer's decision logic (start reading here)
  SchemeFiles.java     End-of-day auth log, clearing and settlement files
  Scheme.java          Visa / Mastercard / RuPay / Amex by PAN, and their file names
  Transaction.java     An approved transaction kept for reversals and files
  Atm.java             The acquirer's ATM logic after approval: dispense outcomes, reversals, EJ file
  Reconciliation.java  End-of-day recon: EJ <-> auth log <-> clearing, with cash balancing
  Card.java            One test card
  CardStore.java       The nine test cards
  PinBlock.java        ISO format 0 PIN block
  Keys.java            ZMK, ZPK and ZAK; triple DES, key check values, ANSI X9.19 retail MAC
  Mac.java             RuPay MAC in DE 48 tag 099: which messages, which fields, sign and verify
  Terminal.java        Interactive menu
  TerminalClient.java  Connection, response matching, late-response handling
  MessageFactory.java  Builds 0800 (incl. key exchange), 0100, 0101, 0120, 0200, 0220, international, DCC, refund, cash back and 0420 messages
  MessagePrinter.java  Prints MTI, bitmap and every data element
  Iso.java             Packager, channel, currencies (and the T057 reader), fees, response code names
src/test/java/practice/iso/
  IssuerScenariosTest.java        15 domestic scenarios
  InternationalAndFilesTest.java  11 international, DCC and file scenarios
  MastercardRulesTest.java        12 Mastercard rules scenarios
  RuPayAndNetworkTest.java        11 RuPay, key, MAC and network scenarios
  VisaRulesTest.java              10 Visa field rule scenarios
  AtmAndBackOfficeTest.java       9 ATM, stand-in and reconciliation scenarios
```

## Version history

| Version | Date | What changed |
|---|---|---|
| 1.5.0 | 30 Dec 2026 | Visa field rules from the VisaNet spec: account verification (85), partial approval with DE 54 type 57, ATM access fee in DE 28, reversal edits (DE 4 = authorized amount, DE 95, no track or PIN), ATM reversal reasons 2501–2504 in DE 63, 76 for an unmatched Visa reversal. Option 25. 68 tests |
| 1.4.0 | 30 Dec 2026 | RuPay and network rules: MAC (DE 48 tag 099, 89), ZPK/ZAK exchange (184/185, KCV, 63), PIN blocks under the ZPK, no echo of sensitive fields, duplicate reversal 98, late RuPay reversals, stand-in reasons in DE 60, Visa 0101 repeats, T057 rate file. Options 22, 23, 24, T. 58 tests |
| 1.3.0 | 29 Dec 2026 | Balance inquiry 30 and 31, ATM dispenser outcomes and EJ, daily ATM limits (61, 65), stand-in advices 0120/0121, reconciliation job. Options 21 and R. 47 tests |
| 1.2.0 | 29 Dec 2026 | Mastercard Transaction Processing Rules: preauthorization, incremental, completion, final authorization, refunds, cash back (87), partial approval (10). Options 15 to 20. 38 tests |
| 1.1.0 | 26 Oct 2026 | International transactions, DCC, end-of-day cutover with clearing and settlement files |
| 1.0.0 | 25 Oct 2026 | Issuer host and terminal: sign-on, purchase, cash, balance inquiry, PIN, duplicates, reversals, timeout |
