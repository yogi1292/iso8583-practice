# Card-not-present (CNP) transactions

> **Version 1.0 · 25 Dec 2026** · [change history](README.md#change-history)

**Short answer to open with:**
> "A **card-not-present** transaction is one where the merchant never physically sees or reads the card. The cardholder gives the card details online, by phone, by mail, or through a card stored on file. Because no chip, magnetic stripe or PIN is involved, the issuer can't check that the physical card is there. So CNP relies on other checks: **CVV2, AVS and 3-D Secure**. It carries **higher fraud risk**, and if it isn't authenticated, the **merchant usually bears the fraud liability**."

## Types of CNP transactions
- **E-commerce**: online checkout, websites and apps
- **MOTO**: mail order or telephone order
- **Card-on-file (stored credential)**: a merchant uses a card it has saved, such as a one-click payment
- **Recurring or instalment**: subscriptions, EMIs and bills, which the merchant starts with no cardholder present
- **In-app or tokenized wallet**: Apple Pay or Google Pay in an app. It's still CNP, but it comes with a token and a cryptogram.

## How CNP differs from card-present POS

| Aspect | **Card present (POS)** | **Card not present** |
|---|---|---|
| How the card is read | Chip, contactless, swipe | Typed in, saved on file, or a token |
| Cardholder verification | PIN, signature, CDCVM, or none for small contactless payments | CVV2/CVC2, 3-D Secure (OTP, biometrics), AVS |
| Card authentication | EMV cryptogram (ARQC) in DE 55 | None by default. 3DS supplies a CAVV/AAV instead. |
| Track or chip data | DE 35 (Track 2), DE 55 (ICC data) | **Not present** |
| PIN block | DE 52 for PIN transactions | **Not present** |
| Who bears fraud liability | Mostly the issuer, if EMV was used | The merchant, **unless 3DS succeeded**. Then it shifts to the issuer. |
| Fraud risk and fees | Lower | Higher, with higher interchange |
| Typical chargeback reason | Counterfeit or lost and stolen card | "Fraud – card absent environment" (Visa 10.4, Mastercard 4837) |
| Amount timing | Usually final when the card is used | Often authorized now and captured later, for example when goods ship |

## ISO 8583 data elements for CNP

The core fields are generic ISO 8583. Fields marked **(scheme)** differ by network, so always confirm them against the Visa BASE I or Mastercard CIS/DMS spec you're working with.

### Core fields

| DE | Name | What it holds in CNP |
|---|---|---|
| **MTI** | Message type | 0100 (authorization), 0200 (financial). Same as POS. |
| **DE 2** | PAN | The card number, typed in or taken from storage. It can be a **network token** instead. |
| **DE 3** | Processing code | 00xxxx for a purchase, 20xxxx for a refund |
| **DE 4** | Amount | The transaction amount |
| **DE 7 / 11 / 37** | Date/time, STAN, RRN | Same as POS |
| **DE 14** | Expiry date | **Required**, because there's no track data to read it from |
| **DE 18** | MCC | For example 5999, or 5964/5969 for direct marketing and MOTO |
| **DE 22** | POS entry mode | **01** = typed in by hand or by a key-entry system (MOTO, e-commerce). **81** = e-commerce PAN entry (Mastercard). **10** = credential on file. Card present uses **05/07** (chip/contactless), **90/91** (swipe), **02**. |
| **DE 25** | POS condition code | **08** = mail or telephone order. **59** = e-commerce (Visa). 00 = normal (card present). |
| **DE 35 / 45 / 52 / 55** | Track 2, Track 1, PIN, chip data | **Absent** in CNP. If they turn up, the transaction is badly formed. |
| **DE 43** | Merchant name and location | Often a URL or a phone number for CNP merchants |
| **DE 49** | Currency code | Matters especially for cross-border e-commerce |

### Scheme-specific CNP fields (scheme)

| Purpose | **Visa (BASE I)** | **Mastercard** |
|---|---|---|
| POS environment and cardholder presence | DE 60 (DE 60.8 = MOTO/ECI indicator: 01 MOTO, 05 3DS authenticated, 06 attempted, 07 non-authenticated) | **DE 61**: SF 4 cardholder presence (2 = MOTO, 4 = standing order or recurring, 5 = e-commerce). SF 5 card presence (1 = card not present). |
| CVV2 / CVC2 value | DE 126.10 | DE 48 SE 92 |
| CVV2 / CVC2 result in the response | DE 44.10 | DE 48 SE 87 |
| 3DS cryptogram (CAVV / AAV / UCAF) | DE 126.9 | DE 48 SE 43 |
| ECI / security level | DE 60.8 | DE 48 SE 42 (SLI) |
| AVS data (billing address) | DE 123 | DE 120 / DE 48 SE 82 |
| AVS result in the response | DE 44.2 | DE 48 SE 83 |
| Recurring, instalment or stored credential | DE 126.13 (POS environment: R = recurring, I = instalment, C = credential on file) | DE 48 SE 22 / DE 61 SF 4 |

## Example: e-commerce authorization (simplified)
```
MTI  0100
DE 2   4111111111111111
DE 3   000000            Purchase
DE 4   000000002500      25.00
DE 11  000123
DE 14  2812              Expiry Dec 2028
DE 18  5999
DE 22  010               Manual / e-commerce entry
DE 25  59                E-commerce (Visa)
DE 37  634614000123
DE 49  840               USD
DE 60.8 05               3DS authenticated
DE 126.9  <CAVV>
DE 126.10 <CVV2>
-- No DE 35, DE 52, DE 55
```

## QA test ideas for CNP
- **CVV2:** correct, wrong, and missing (wrong should decline with response code N7 on Visa). Also check that the CVV2 is **never logged or stored**, which PCI DSS forbids.
- **3DS:** run each ECI value (05/06/07) and an invalid or missing CAVV. Check which party bears liability in each case.
- **AVS:** full match, ZIP-only match, and no match. Check that the response result codes come back.
- **Entry mode:** DE 22 = 01, 81 and 10 should each route and pass fraud rules correctly.
- **Badly formed requests:** a CNP request that carries DE 35 or DE 55, or is missing DE 14, should be rejected.
- **Expiry date:** expired card (response code 54) and a wrong expiry date.
- **Recurring:** the first transaction is customer-initiated with CVV2. Later ones are merchant-initiated with no CVV2 and should be linked to the original transaction ID.
- **Refunds:** a refund (DE 3 = 20) on a CNP purchase.
