# Mastercard Transaction Processing Rules: key points for POS and ATM

> **Version 1.1 · 29 Dec 2026** · [change history](README.md#change-history)

A summary, in my own words, of the parts of Mastercard's *Transaction Processing Rules* (TPR, edition of 10 June 2025) that matter most for POS and ATM testing, with the Asia/Pacific and India rules. The manual is Mastercard proprietary, so nothing here is copied from it. Always check the current edition and your network spec before relying on a value.

Section numbers (for example "TPR 2.12") point to where to look in the manual.

## 1. Authorization types: preauthorization vs final authorization

Mastercard wants every authorization to say what kind it is, so the issuer knows how long to hold the funds.

| | Preauthorization | Final authorization | Undefined authorization |
|---|---|---|---|
| **Use it for** | Amount not known yet: hotel, car rental, fuel, restaurant tip | Amount known and final: most retail purchases | Old style, neither flag set |
| **How it's flagged** | DE 61 subfield 7 = 4 | DE 48 SE 61 subfield 5 = 1 | Neither |
| **Can the amount change?** | Yes: incremental auths, and it can clear for less | **No**: must clear for exactly the authorized amount, in the same currency | |
| **Clear within** | 30 calendar days | 7 calendar days (India domestic: **4 days**) | 7 days |
| **Asia/Pacific** | Allowed | Allowed | **Not allowed**: every authorization above zero must be a preauth or a final auth |

**Chargeback protection period (reason code 4808):** if the acquirer clears after the period for that authorization type, the issuer can charge back with 4808 ("authorization-related"). A preauth gets 30 days; a final auth gets 7 (4 in India).

**Interview line:** "A final auth must clear for exactly the authorized amount within 7 days, 4 in India. A preauth can be increased and cleared for less within 30 days. In Asia/Pacific, an undefined authorization isn't allowed."

## 2. Incremental authorization

- Adds to an approved **preauthorization** (hotel extends the stay, car rental keeps the car longer).
- Must link to the original. Mastercard uses the **Trace ID** in DE 48 SE 63 (built from the original's Banknet reference and date). From **17 October 2025** there is also a **Transaction Link ID (TLID)** in DE 105 SE 001 that ties together the whole life of a transaction: auth, incrementals, reversals, clearing.
- A **zero-amount incremental** adds nothing but restarts the 30-day protection period.
- The total cleared must not be more than the total authorized.

## 3. Multiple clearing and completion

- One authorization can be cleared in several pieces (split shipment). DE 25 message reason **1403** = one of several presentments, **1404** = the last one.
- The final cleared total must not exceed the authorized total; any unused amount must be released (reversal).

## 4. Reversals (TPR 2.11)

| Rule | Detail |
|---|---|
| Acquirer must reverse | When a transaction is cancelled or not completed, **within 24 hours** (the cardholder shouldn't see a hold for goods they never got) |
| Full vs partial | DE 95 = 0 or absent: full. DE 95 less than original: partial (keep the new amount) |
| Link | DE 90 (original data elements) plus DE 48 SE 63 Trace ID; multiple partial reversals all point to the **original** authorization |
| Issuer must release | The held amount within **60 minutes** of matching the reversal |
| Final auth cleared for less | No partial reversal needed if the clearing record already carries the lower amount |
| Fuel (MCC 5542) | Exempt from the reversal requirement |
| **ATM: cash not collected** | The acquirer **must not auto-reverse** when the ATM reports that the cardholder failed to take some or all of the dispensed cash. The cash was dispensed; any claim goes through disputes |
| India | No reversal after **4 days** for domestic transactions |

## 5. Partial approval (TPR 2.12)

- The terminal says it can take one: **DE 48 SE 61 subfield 1 = 1**.
- The issuer answers **DE 39 = 10** with the approved amount in DE 6 / DE 4 (by spec), and the cardholder pays the rest another way.
- Issuers must support it on prepaid and debit ranges. In Asia/Pacific it is **not required** for acquirers.
- **Never on cash.** A cash withdrawal is approved or declined for the full amount.
- **Purchase with cash back:** approve the total, decline, or approve the **purchase only** (DE 39 = **87**). Never a partial approval.

## 6. Refunds

| Rule | Detail |
|---|---|
| Processing code | DE 3 = **20** |
| Authorized online | Refunds are sent for online authorization (0100), so the cardholder sees a pending credit at once |
| Issuer answer | Should approve while the account is open. Must **not** answer **51** (insufficient funds) or **10** (partial). A refund needs no PIN |
| Clearing | Within **5 calendar days** of the refund authorization |
| India | A domestic refund must carry the **Trace ID of the original purchase** |
| Reversal of a refund | Only for a genuine clerical error (wrong amount, duplicate) |

**Test cases:** refund on a card with zero balance (must approve); refund on a blocked card (decline is allowed); refund larger than the original (India: reject, it must link to the original); refund reversed the same day; refund cleared on day 6 (late).

## 7. Purchase with cash back

- DE 3 = **09**, DE 4 = purchase + cash, **DE 54** carries the cash amount (amount type 40).
- Face-to-face, card present, with a CVM (PIN). Contactless cash back still needs a PIN.
- Issuer answers: **00** for the total, **87** "purchase amount only, no cash back allowed", or a decline. Never 10.
- The merchant sets a maximum cash back amount; for Debit Mastercard it must not be above **USD 100** or the local equivalent, unless local rules say otherwise.
- India allows **cash at POS without a purchase** under RBI rules, with limits per transaction and per month (check the current circular).

## 8. Contactless and CVM

- **ATM contactless:** online PIN always.
- **Asia/Pacific POS contactless:** above the CVM limit the terminal must support **online PIN** (since April 2023); CDCVM (phone biometrics) also counts.
- A chip transaction must not ask for **CVC2**; CVC2 is for card-not-present.

## 9. DCC (dynamic currency conversion)

- The cardholder must be told the amount in both currencies, the rate and the markup, and must actively choose. **No steering** (no pre-selected DCC button, no "recommended" wording).
- At ATMs, the disclosure screen uses fixed wording set by Mastercard, and the cardholder must be able to decline DCC and still complete the withdrawal.
- DCC must be identifiable in the authorization and clearing records.

## 10. Card-not-present (India)

- India domestic e-commerce and MOTO must be **authenticated** (3-D Secure / additional factor), as required by RBI. Exemptions are listed by RBI (for example small-value contactless and some recurring mandates).
- Stored credentials (COF) and merchant-initiated transactions (MIT) must be flagged so the issuer can tell them from cardholder-initiated ones.
- Payment gateways must be identified: the **MPG ID** in DE 48 SE 37 subfield 5.

## 11. ATM rules (TPR ATM chapters)

| Rule | Detail |
|---|---|
| CVM | **Online PIN** always |
| Chip | A chip card at a chip ATM must go **online** (no offline approval) |
| Chained transactions (TPR 4.16.1) | An ATM that does **not** keep the card inside until the session ends (dip or swipe readers) must ask for the PIN again for every additional financial transaction |
| Access fee (TPR 4.17) | Shown on screen before the cardholder is committed, with a chance to cancel, and sent in **DE 28** |
| Amounts (TPR 7.5.1) | An ATM must let the cardholder take at least the equivalent of **USD 100** per transaction, if the issuer approves |
| Cash not collected | No automatic reversal (see section 4) |
| Partial dispense | Reverse the part not dispensed (DE 95). This is a device failure, which is different from "cash not collected" |

## 12. Stand-in (STIP) and issuer performance

- **Stand-in processing** is mandatory for **Maestro and Cirrus**: when the issuer is down, Mastercard approves or declines on the issuer's behalf using the issuer's parameters, and the **issuer is liable** for what stand-in approves. Advices (0120) are sent when the issuer is back.
- **Issuer failure rate:** Mastercard measures how often an issuer fails to answer in time. Above about **2%** (level 1) or **3%** (level 2) for two months running leads to non-compliance follow-up and possible charges.

## 13. Other rules worth knowing

- **Automated fuel (CAT, MCC 5542):** preauth then completion for the actual fuel pumped; exempt from the reversal rule.
- **Records (TPR 3.15.2):** the acquirer keeps a record of every transaction for at least **13 months**, or longer if the law requires.
- **Merchant location** in DE 43 must be the real location; the MCC must match the business.
- **India:** domestic clearing and settlement happen in India; amounts in INR.

## 14. How this maps to the practice simulator

| Rule | Simulator option | Test |
|---|---|---|
| Asia/Pacific: no undefined authorization (30) | any 0100 without a flag | `authorizationMustBePreauthOrFinal` |
| Preauth, incremental, completion for less | 15, 16, 17 | `preauthIncrementalCompletion` |
| Final auth must clear for the same amount | 4 then 17 | `finalAuthorizationAmountMustMatch` |
| Refund never 51, pending credit, TC06 | 18 | `refundPendingUntilClearing` |
| Purchase with cash back, 87 | 19 | `cashback`, `cashbackNotAllowed` |
| Partial approval 10, never on cash | 20, 5 | `partialApproval`, `noPartialApproval` |
| Cash not collected: no auto-reversal | 5, dispenser choice 2 | `cashNotTakenNoAutoReversal` |
| Stand-in advice posted, issuer liable | 21 | `standInAdviceAlwaysPosted` |
| Balance inquiry code 30 (Mastercard) | 6 | `balanceInquiryBothCodes` |

The simulator's DE 60 flags are a simplified stand-in for Mastercard's DE 48 SE 61; see the main README.

Abbreviations used here are explained in the [glossary](09-glossary.md).
