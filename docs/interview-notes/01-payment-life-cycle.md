# Payment life cycle: an interview answer

> **Version 1.0 · 25 Dec 2026** · [change history](README.md#change-history)

**Short answer to open with:**
> "The payment life cycle is the full journey of a card transaction, from the moment the cardholder pays to the moment the merchant gets the money and the cardholder sees it on their statement. It has three main stages: **authorization, clearing and settlement**. After that, exceptions such as **reversals, refunds and chargebacks** can happen."

## The parties involved
- **Cardholder**: the person paying
- **Merchant**: the shop selling the goods
- **Acquirer**: the merchant's bank, often working through a processor or gateway
- **Card network or scheme**: Visa, Mastercard, RuPay and so on
- **Issuer**: the cardholder's bank, which issued the card

## Stage 1: Authorization (in real time, a few seconds)
1. The cardholder taps, inserts or swipes the card, or enters the card details online.
2. The terminal or gateway sends an authorization request to the **acquirer**, which passes it to the **network** and then to the **issuer**.
3. The issuer checks the card's status, the PIN or CVV, the EMV cryptogram, the available balance or credit limit, its fraud rules and any velocity limits.
4. The issuer sends back an **approval or decline** with a response code (00 = approved, 05 = do not honour, 51 = insufficient funds, and so on) and an auth code.
5. The issuer places a **hold** on those funds. No money moves yet.

**In ISO 8583 terms:** 0100/0110 is an authorization request and response (dual message). 0200/0210 is a financial request and response (single message, typical for debit or ATM).

## Stage 2: Clearing (batch, usually at end of day)
1. The merchant **captures or settles its batch** at end of day.
2. The acquirer sends the clearing records (the final amounts) to the network.
3. The network checks the records and passes them to each issuer.
4. The issuer matches each clearing record to its earlier authorization and **posts** the transaction to the cardholder's account.

The clearing amount can differ from the authorized amount, for example when a tip is added, a hotel or fuel pre-auth is completed, or the transaction was in another currency.

## Stage 3: Settlement (the money actually moves)
1. The network works out the **net positions** between issuers and acquirers.
2. The issuer pays the network, and the network pays the acquirer. The **interchange fee** is kept by the issuer along the way.
3. The acquirer pays the merchant, minus its **merchant discount rate (MDR)**.
4. Settlement usually takes T+1 to T+2.

**In ISO 8583 terms:** 0500/0510 is reconciliation. Settlement totals are compared at end of day.

## Stage 4: Exceptions and post-transaction flows
- **Reversal (0400/0420)**: cancels an authorization. This happens after a timeout, when there's no response, or when the customer cancels before the transaction completes. It releases the hold.
- **Void**: the transaction is cancelled before the batch settles.
- **Refund or credit**: money goes back to the cardholder after settlement.
- **Chargeback or dispute**: the cardholder disputes a charge through the issuer. The steps are chargeback, then representment by the merchant, then pre-arbitration, then arbitration.
- **Network management (0800/0810)**: sign-on, echo tests and key exchange. These keep the link between systems alive.

## One-line flow to say at the end
> **Card → Terminal → Acquirer → Network → Issuer → (approve) → back to terminal → end-of-day clearing → settlement → merchant paid → (optional refund or chargeback)**

## Extra points that impress interviewers (especially for a QA role)
- **Dual message vs single message:** credit cards usually authorize first and clear later. Debit and ATM transactions usually authorize and clear in one 0200 message.
- **Matching keys:** an authorization is linked to its clearing record and its reversal through STAN (DE 11), RRN (DE 37), auth code (DE 38) and transmission date/time (DE 7).
- **What QA tests at each stage:** approval and decline response codes, partial approvals, timeouts that trigger reversals, duplicate transactions, currency conversion (DE 49/51), amount mismatches between authorization and clearing, end-of-day batch totals, and chargeback reason codes.
