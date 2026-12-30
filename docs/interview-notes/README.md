# Interview notes

Study notes on ISO 8583 and card payments, written as interview answers.

Each note starts with its version and the date it last changed. A note's version goes up by 0.1 each time its content changes; the [change history](#change-history) below says what changed.

| File | Version | Topic |
|---|---|---|
| [01-payment-life-cycle.md](01-payment-life-cycle.md) | 1.0 (25 Dec 2026) | Payment life cycle: authorization, clearing, settlement, exceptions |
| [02-stan-vs-rrn.md](02-stan-vs-rrn.md) | 1.0 (25 Dec 2026) | STAN (DE 11) vs RRN (DE 37) |
| [03-card-not-present.md](03-card-not-present.md) | 1.0 (25 Dec 2026) | Card-not-present transactions and their ISO 8583 fields |
| [04-de25-pos-condition-code.md](04-de25-pos-condition-code.md) | 1.0 (25 Dec 2026) | DE 25 POS Condition Code (1987), with DE 22, Visa DE 60, Mastercard DE 61 |
| [05-euronet-eft-switch-interview-prep.md](05-euronet-eft-switch-interview-prep.md) | 1.3 (30 Dec 2026) | Euronet EFT Switch interview prep and study plan |
| [06-visa-mastercard-clearing-files.md](06-visa-mastercard-clearing-files.md) | 1.1 (30 Dec 2026) | Visa BASE II and Mastercard IPM clearing files, with [sample files](../sample-files/README.md) |
| [07-atm-end-to-end.md](07-atm-end-to-end.md) | 1.1 (29 Dec 2026) | ATM transaction end to end: flow, files, recon, settlement, accounting, exceptions, with [block](../diagrams/atm-block.png) and [flow](../diagrams/atm-flow.png) diagrams |
| [08-mastercard-tpr-key-rules.md](08-mastercard-tpr-key-rules.md) | 1.1 (29 Dec 2026) | Mastercard Transaction Processing Rules: key points for POS and ATM (preauth, final auth, refunds, cash back, partial approval, reversals) |
| [09-glossary.md](09-glossary.md) | 1.1 (30 Dec 2026) | Glossary: every abbreviation (NDC, DDC, TPK, ZPK, EJ, NFS, NTSL, STIP...) with its meaning and a use case |
| [10-rupay-and-switch-operations.md](10-rupay-and-switch-operations.md) | 1.1 (30 Dec 2026) | RuPay and switch operations: timeouts, stand-in reasons, repeats, keys and key exchange, MAC, issuer compliance, chip on the issuer host, NIV certification, back-office files (BIN, T057, CTF), accounting |
| [11-visanet-field-guide.md](11-visanet-field-guide.md) | 1.0 (30 Dec 2026) | VisaNet field guide: encoding, matching, every key field, DE 39 and DE 44 codes, reversals, network management, file maintenance, chip fields, compared with RuPay, Mastercard and the simulator |

## Change history

| Date | Document | Version | What changed |
|---|---|---|---|
| 30 Dec 2026 | 11 VisaNet field guide | 1.0 | New: from VisaNet authorization-only spec chapters 1–4 |
| 30 Dec 2026 | 10 RuPay and switch operations | 1.1 | Link to note 11 for the Visa field rules |
| 30 Dec 2026 | 05 Euronet interview prep | 1.4 | Simulator talking point: Visa field rules, 68 tests; link to note 11 |
| 30 Dec 2026 | 10 RuPay and switch operations | 1.0 | New: from the RuPay switching, MAC, chip and test plan specs, NIV guide, Mastercard CIS, VisaNet and back-office training |
| 30 Dec 2026 | 09 Glossary | 1.1 | 25 new terms: ZAK, MAB, CSU, CVN, CVR, IAD, iCVD, qSPARC, DCF, PTLF, NIV, PIF, DeV/AV/IV, LMM, ARDEF, CTF, EP100A, JV, RGCS, T057, T067/T068, T112, TQR4, TTUM, VCR |
| 30 Dec 2026 | 06 Visa and Mastercard clearing files | 1.1 | TC 05 TCR 0 checked against the BASE II manual (positions 145 and 146 split); TC 16 is not a refund; what a real incoming CTF contains; pointer to BIN and currency files |
| 30 Dec 2026 | 05 Euronet interview prep | 1.3 | Simulator talking point updated (RuPay MAC, key exchange, 58 tests); link to note 10 |
| 30 Dec 2026 | Sample files README | 1.1 | Added the practice T057 rate file; CSV position 146 named |
| 29 Dec 2026 | 05 Euronet interview prep | 1.2 | Simulator talking point: ATM limits, dispense outcomes, stand-in, reconciliation |
| 29 Dec 2026 | 07 ATM end to end | 1.1 | "Practise it in the simulator" paragraph |
| 29 Dec 2026 | 08 Mastercard TPR key rules | 1.1 | Three more rows in the simulator mapping |
| 29 Dec 2026 | 07 ATM end to end | 1.0 | New, with the ATM block and flow diagrams |
| 29 Dec 2026 | 08 Mastercard TPR key rules | 1.0 | New |
| 29 Dec 2026 | 09 Glossary | 1.0 | New |
| 29 Dec 2026 | 05 Euronet interview prep | 1.1 | Balance inquiry is 30 or 31; partial approval added |
| 27 Dec 2026 | 06 Visa and Mastercard clearing files | 1.0 | New, with the sample files (sample files README 1.0) |
| 25 Dec 2026 | 01 to 05 | 1.0 | First versions |
| 27 Oct 2026 | Card-Payments-QA-Reference.docx | 1.0 | Card payments QA reference document |

The simulator has its own version history at the end of the [main README](../../README.md#version-history).
