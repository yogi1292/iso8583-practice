# ATM transaction end to end

> **Version 1.1 · 29 Dec 2026** · [change history](README.md#change-history)

How an ATM cash withdrawal works from card insert to settlement and accounting, the files it produces, and the exceptions QA must test. India and NPCI NFS are the main example.

**Diagrams:** [ATM block diagram](../diagrams/atm-block.png) · [ATM flow diagram](../diagrams/atm-flow.png)

Fee amounts and file names are practice values or common industry names. Check them against current NPCI circulars, RBI rules and your bank's specs.

> **Corrections applied (checked against Mastercard Transaction Processing Rules, 10 June 2025):**
> 1. Cash presented but not collected: the acquirer must **not** auto-reverse (TPR 2.11.1). An earlier draft said the customer is usually credited.
> 2. Balance inquiry processing code: **30** in Mastercard, **31** in Visa and many other specs.
> 3. Cash withdrawals are **never partially approved**: approve or decline the full amount (TPR 2.12).

## 1. Who is involved

| Party | Role |
|---|---|
| **Cardholder** | Uses a debit card at the ATM |
| **ATM** | Owned by the acquiring bank, or by a white-label or managed-service operator (Euronet runs both) |
| **Acquirer ATM switch** | Drives the ATM over **NDC/DDC**, converts to ISO 8583, keeps the logs |
| **HSM** | Translates the PIN block from the ATM key (TPK) to the network key (ZPK), and checks the PIN at the issuer |
| **Network** | **NPCI NFS** for domestic off-us transactions. **Visa / Mastercard / RuPay** for international cards. No network for on-us. |
| **Issuer switch, card management system, core banking** | Check the card, PIN, limits and balance, and debit the account |
| **Cash agency (CIT) / ATM operator** | Loads cash, does the balancing count, fixes faults |

**Three routes:**
- **On-us**: our card at our ATM. Switch → our core banking. No network, no interchange.
- **Off-us acquirer**: another bank's card at our ATM. Switch → NFS → issuer. We **earn** interchange.
- **Off-us issuer**: our card at another bank's ATM. NFS → our switch → core banking. We **pay** interchange.

## 2. End-to-end flow of a cash withdrawal

```
Cardholder   ATM            Acquirer switch      NFS / Visa / MC     Issuer switch / CBS
    | card+PIN |                   |                     |                     |
    |--------->| 1. NDC Txn Request (PIN under TPK)       |                     |
    |          |------------------>| 2. ISO 0200, PIN translated to ZPK        |
    |          |                   |-------------------->| 3. route by BIN     |
    |          |                   |                     |-------------------->| 4. card, PIN, limits,
    |          |                   |                     |                     |    balance -> debit
    |          |                   |                     |<--------------------| 5. 0210 DE39=00
    |          |                   |<--------------------|                     |
    |          |<------------------| 6. NDC Txn Reply: dispense 2 x 500 + print receipt
    |<---------| 7. cash, card, receipt                   |                     |
    |          |------------------>| 8. Solicited status: Ready (success)
    |          |                   |    or device fault -> 9. 0420 reversal / DE 95 partial
```

1. **Card read and PIN.** The ATM reads the chip (or the magnetic stripe as a fallback). The PIN is encrypted inside the PIN pad under the **TPK**.
2. **Transaction request.** The ATM sends an **NDC Transaction Request** to the switch.
3. **ISO conversion.** The switch builds a **0200**. The HSM translates the PIN from the TPK to the **ZPK**.
4. **Routing.** By BIN: on-us goes to core banking, off-us goes to NFS (domestic) or Visa/Mastercard (international).
5. **Issuer checks.** Card status → expiry → PIN (PVV or offset) → chip cryptogram (ARQC) → daily amount and count limits → balance. If all pass, the issuer **debits the account immediately**. ATM is single message, so there's no hold.
6. **0210 response.** DE 39 = 00, with the auth code in DE 38 and the balance in DE 54.
7. **Transaction reply.** The switch tells the ATM to dispense and print the receipt.
8. **Dispense.** The card is returned first, then cash is presented. The ATM sends **Ready** if everything worked, or **device fault** if it didn't.
9. **Exception handling.** No cash or part of the cash dispensed → **0420 reversal** (with DE 95 holding the amount actually dispensed for a partial).

**Key fields in an ATM 0200**
| DE | Value | DE | Value |
|---|---|---|---|
| 2 | PAN | 32 | Acquirer ID |
| 3 | **011000** (withdrawal from savings) / 012000 (from current) / balance inquiry **311000** or **301000** (see the note below the table) | 35 | Track 2 equivalent |
| 4 | Amount | 37 | RRN |
| 7, 11, 12, 13 | Transmission date/time, STAN, local time, local date | 41 / 42 / 43 | Terminal ID, acquirer ID, ATM location |
| 15 | Settlement date (decides the settlement cycle) | 49 | Currency (356) |
| 18 | **6011** (ATM) | 52 | PIN block |
| 22 | 051 (chip + PIN) | 55 | Chip data |
| 25 | 02 (unattended terminal) | Response: 38, 39, **54** (balance), 102 (account) | |

**Balance inquiry processing code: 30 or 31?** Mastercard's spec uses **30** (balance inquiry). Visa and many host and network specs use **31**. Both appear in real projects, so always check the network or host spec you are testing against. In an interview, say: "30 in Mastercard, 31 in Visa and many others; I check the spec."

**No partial approval on cash.** A cash withdrawal is approved or declined for the **full amount** requested. The issuer must never answer 10 (partial approval) to a withdrawal (Mastercard TPR 2.12). Don't confuse this with a **partial dispense**, which is a device problem *after* approval and is fixed with a partial reversal (DE 95).

**Other ATM transactions:** balance inquiry (30/31), mini statement, PIN change, cash deposit (recyclers), fund transfer (40), cardless or UPI cash withdrawal, and DCC on international cards. Euronet is a big DCC provider, so be ready to explain DCC at ATMs.

**Mastercard ATM rules to remember** (more in [note 08](08-mastercard-tpr-key-rules.md)): online PIN is always required; a chip card at a chip ATM must go online (no offline approval); a contactless ATM transaction always needs online PIN; an ATM that gives the card back before the session ends (dip or swipe reader) must ask for the PIN again for each extra transaction; any access fee must be shown on screen with a chance to cancel and sent in DE 28; the ATM must allow at least the equivalent of USD 100 per withdrawal.

**Before any transaction:** the ATM gets its keys from the switch (TMK → TPK) and its configuration (screens, states, denominations). The switch and NFS keep the link up with **0800 sign-on, echo and key exchange**.

## 3. Files and logs an ATM transaction produces

| # | File / log | Who creates it | What's in it | Used for |
|---|---|---|---|---|
| 1 | **EJ (Electronic Journal)** | The ATM, one per ATM per day | Every action: card inserted, PIN entered, request sent, reply, notes picked and dispensed, presented, taken or retracted, faults | **Proof of dispense** in recon and disputes |
| 2 | **Switch transaction log** | Acquirer switch | Every message: 0200/0210/0420, STAN, RRN, terminal ID, response code, timings | Recon, investigation |
| 3 | **Terminal totals / cash counters** | Switch and ATM | Notes loaded, dispensed, rejected and remaining per cassette | Cash balancing |
| 4 | **Admin / balancing report** | ATM (at replenishment) | Counters at cash load and unload, physical count | Cash recon, shortages and overages |
| 5 | **Cash loading (CIT) report** | Cash agency | Amount and denominations loaded, date and time, cassette IDs | Cash GL entries |
| 6 | **ATM status / downtime log** | Switch or monitoring tool | Out of service, cash out, faults, supervisor mode | Uptime SLAs, investigating failed transactions |
| 7 | **Network raw data files** (e.g. **NFS acquirer and issuer raw files** per settlement cycle) | NPCI | Every off-us transaction in the cycle with RRN, STAN, terminal, amount, response code | Matching against the switch log |
| 8 | **NTSL (Net Settlement Report)** + **DSR / settlement summary** per cycle | NPCI | Net amount each bank pays or receives: cash, interchange, switching fees, GST | Settlement and accounting |
| 9 | **Adjustment / dispute reports** | NPCI dispute system | Chargebacks, re-presentments, credit adjustments, pre-arbitration | Dispute settlement |
| 10 | **International network reports** | Visa (V.I.P. SMS → VSS), Mastercard (MDS) | Raw transaction and settlement reports for international ATM transactions | Same as 7 and 8 |
| 11 | **Core banking statements / GL extract** | Core banking | Customer debits, ATM cash GL, settlement account, fee GLs | Recon, accounting |
| 12 | **Recon output reports** | Recon system | Matched, unmatched, exceptions, ageing | Follow-up and correction |

NFS settles in **several cycles a day**. Each cycle has its own raw files and NTSL. DE 15 and the cutover time decide which cycle a transaction falls into.

## 4. Reconciliation

### Acquirer side: 3-way or 4-way recon
Match **EJ ↔ switch log ↔ NFS raw file ↔ core banking / settlement GL** by **terminal ID + RRN + STAN + date + amount**.

| EJ says | Switch / network says | Problem | Action |
|---|---|---|---|
| Dispensed | Approved, no reversal | Matched | None |
| **Not dispensed** | Approved, **no reversal** | Customer debited without getting cash | Raise a **credit adjustment** to the issuer. The customer gets the money back. |
| Not dispensed | Approved + reversed | Matched (reversal worked) | None |
| **Dispensed** | **Reversed** (e.g. late timeout) | Customer got cash for free | Raise a **debit adjustment** with EJ proof |
| Partially dispensed | Approved, full amount | Customer short-paid | Partial reversal (DE 95) or credit adjustment |
| Transaction in EJ | Missing from switch log | Logging or communication problem | Investigate, then fix manually |

### Cash recon (ATM balancing)
`Opening cash + cash loaded − cash dispensed (EJ or counters) = expected cash`, compared with the **physical count** at replenishment.
- **Shortage**: less cash than expected. Check for a missing reversal, a misload, or CIT error or fraud.
- **Overage**: more cash than expected. Usually a failed dispense where the customer should be refunded. This is the evidence for a customer's "cash not received" complaint.

### Issuer side
Match **issuer switch log ↔ NFS issuer raw file ↔ core banking debits**. Look for debits with no network record, network records with no debit, and reversals that weren't posted.

## 5. Settlement

- **On-us**: no network and no interchange. Only internal GL entries.
- **Off-us**: NPCI nets every bank's position each cycle and settles through the banks' **settlement accounts at RBI**.

**Net per cycle:**
- Issuer **pays**: cash withdrawn by its cardholders + interchange + NPCI switching fee + GST
- Acquirer **receives**: cash dispensed to other banks' cards + interchange − its own switching fee and GST

**Interchange (NFS):** a fixed amount per transaction, about **₹19 per financial and ₹7 per non-financial** transaction after the 2025 revision. The issuer pays it to the acquirer.
**Customer charges:** after the free transactions each month, banks charge about **₹23 + GST** per transaction (2025 level).

**Worked example (one cycle, practice values)**
| | Count | Amount (₹) |
|---|---|---|
| Other banks' cards at our ATMs (we're the acquirer) | 100 | 5,00,000 |
| Interchange receivable (100 × ₹19) | | 1,900 |
| Our cards at other banks' ATMs (we're the issuer) | 60 | 3,00,000 |
| Interchange payable (60 × ₹19) | | 1,140 |
| **Net: we receive** | | 5,01,900 − 3,01,140 = **2,00,760** (before switching fees and GST) |

## 6. Accounting entries (examples)

**On-us withdrawal ₹5,000**
```
Dr  Customer account            5,000
    Cr  ATM cash GL                    5,000
```

**Acquirer: another bank's card at our ATM, ₹5,000**
```
Dr  NFS settlement receivable   5,019
    Cr  ATM cash GL                    5,000
    Cr  ATM interchange income            19
-- at settlement --
Dr  RBI settlement account      5,019
    Cr  NFS settlement receivable      5,019
```

**Issuer: our card at another bank's ATM, ₹5,000, customer over the free limit**
```
Dr  Customer account            5,000
    Cr  NFS settlement payable         5,000
Dr  ATM interchange expense        19
    Cr  NFS settlement payable            19
Dr  Customer account            27.14
    Cr  ATM fee income                 23.00
    Cr  GST payable (18%)               4.14
-- at settlement --
Dr  NFS settlement payable      5,019
    Cr  RBI settlement account         5,019
```

**Cash management**
```
Cash loaded:  Dr ATM cash GL           Cr Branch vault / CIT account
Shortage:     Dr ATM shortage suspense  Cr ATM cash GL   (recover from CIT or investigate)
Overage:      Dr ATM cash GL           Cr ATM overage suspense (refund the customer after recon)
Reversal:     the original entries in reverse
```

## 7. Exception cases

| Exception | What happens | How it's handled |
|---|---|---|
| **Account debited, cash not dispensed** | Dispenser fault, or the reversal never arrived | Auto-reversal (0420). If that fails, a recon-based credit adjustment. **RBI rule: refund by T+5 days, otherwise ₹100 compensation per day of delay.** |
| **Partial dispense** | Some notes jammed | **0420 with DE 95** holding the amount actually dispensed. The issuer reverses only the difference. (This is a device failure, so a reversal is correct. It is different from "cash not collected" below.) |
| **Timeout** (issuer approved too late) | The ATM shows a failure and dispenses nothing | The switch sends a 0420. The issuer reverses even though it approved. |
| **Reversal lost or not acknowledged** | No 0430 | **SAF** resends it as a repeat (**0421**) until it's acknowledged |
| **Cash presented but not taken** | The ATM **retracts** the cash after a timeout (where retract is enabled) | **The acquirer must not auto-reverse** when the cardholder failed to collect the cash (Mastercard TPR 2.11.1). The cash was dispensed, so the debit stands. If the customer complains, it's handled as a dispute: EJ shows "presented, not taken, retracted", and the cash count at balancing shows the overage. Note: in India many banks disabled the retract function after "retraction fraud" (pulling out the middle notes so the rest was retracted and auto-reversed). Check the current RBI/NPCI guidance and your bank's setting. |
| **Card captured** | Wrong PIN tries (75), hot card (41/43), card left behind | Capture report. The card is destroyed or returned under the bank's policy |
| **Power or communication failure mid-transaction** | The transaction state is unknown | Check the EJ, then recon. A reversal or adjustment as needed |
| **Wrong denomination loaded** (cassette misload) | Wrong amounts dispensed | Big shortage or overage at balancing. Investigate the CIT load |
| **Duplicate debit** | The same transaction was posted twice | Duplicate check on STAN, RRN and terminal. Refund through recon |
| **Late reversal after cutover** | The reversal falls into the next settlement cycle | Shows as an adjustment in the next cycle's NTSL |
| **EJ missing or corrupt** | No proof of dispense | Use counters and the cash count. Dispute evidence is weak |
| **Key mismatch** | Every PIN transaction fails (55 or a crypto error) | Check key check values (KCV) and reload the keys |
| **Issuer down** | 91, or stand-in (STIP) approval within limits | STIP advices (0120) sent once the issuer is back |
| **Customer dispute: "less cash received"** | | EJ + CCTV + cash count. An overage at balancing supports the customer |
| **Fraud** (skimming, cash trapping, shimming) | Fake cards, missing cash | Fraud monitoring, chip-only rules, ATM security |

**Dispute life cycle (NFS):** the customer complains to the issuer → the issuer raises a **chargeback** → the acquirer checks its EJ and either accepts (**credit adjustment**) or **re-presents** with EJ proof → **pre-arbitration** → **arbitration**. Each step has a time limit.

## 8. What you can say in the interview

> "An ATM withdrawal is a single-message transaction, approved or declined for the full amount, never partially. The ATM sends an NDC request to the acquirer switch, which converts it to an ISO 0200, translates the PIN in the HSM, and routes by BIN: on-us to core banking, off-us through NFS or Visa/Mastercard to the issuer, which debits the account immediately. After dispense, the switch reverses with a 0420 if the dispense failed, with DE 95 for a partial. At end of day we reconcile the EJ, switch log, NFS raw file and core banking, balance the ATM cash, and settle each NFS cycle through the NTSL, with the issuer paying cash plus interchange to the acquirer. The biggest exception is 'debited but cash not dispensed', which must be refunded within T+5 days under the RBI rules. Cash that was presented but not collected is not auto-reversed under Mastercard's rules; that goes through the dispute process with the EJ as evidence."

**Practise it in the simulator:** option 5 asks what the dispenser did (taken, not taken, partial, fault, fault with a lost reversal) and writes the EJ; options 14 and R run the cutover and the reconciliation, which shows MATCHED, WATCH and EXCEPTION lines like the table in section 4. See the main README.

Abbreviations used here are explained in the [glossary](09-glossary.md).
