# DE 25: POS Condition Code (ISO 8583:1987)

> **Version 1.0 · 25 Dec 2026** · [change history](README.md#change-history)

In the **1987 version**, DE 25 is simple: one 2-digit code with **no sub-elements**.

| Attribute | Value |
|---|---|
| Field number | DE 25 (bit 25 in the primary bitmap) |
| Name | Point of Service Condition Code |
| Format | **n2**, numeric |
| Length type | **Fixed** (no length prefix) |
| **Total length** | **2 digits** (1 byte in BCD, 2 bytes in ASCII) |
| Sub-elements | **None** |
| Used in | 0100/0110, 0200/0210, 0220, 0400/0420 and their responses |
| In responses | Usually echoed back from the request |

Note: in ISO 8583:1993 and 2003, DE 25 is the **Message Reason Code** (n4, fixed, 4 digits). Mastercard mostly doesn't use DE 25 and carries this information in DE 61.

## Common values

| Code | Meaning | Typical use |
|---|---|---|
| **00** | Normal presentment | Card and cardholder present at the POS |
| 01 | Customer not present | General card-not-present |
| 02 | Unattended terminal that can keep the card | ATM |
| 03 | Merchant suspicious | The cashier flags the transaction |
| 05 | Customer present, card not present | Cardholder forgot the card, number typed in |
| 06 | Pre-authorization request | Hotel, car rental, fuel |
| 07 | Telephone device request | Phone banking |
| **08** | **Mail or telephone order (MOTO)** | Card-not-present by phone or mail |
| 51 | Account verification | Zero-amount card check |
| **59** | **E-commerce** | Online card-not-present |
| 71 | Card present, magnetic stripe unreadable | Number typed in as a fallback |

These values follow the 1987 standard as Visa BASE I uses it. Your host's spec may use only a subset or add private codes.

## How it works with DE 22 in 1987

In 1987, **DE 22 (POS Entry Mode)** is **n3, fixed length 3, with 2 parts**:
- Positions 1–2: PAN entry mode. 01 = typed in, 02/90 = magnetic stripe, 05 = chip, 07 = contactless, 10 = credential on file.
- Position 3: PIN entry capability. 0 = unknown, 1 = can accept a PIN, 2 = can't accept a PIN.

DE 22 and DE 25 should agree with each other:

| Scenario | DE 22 | DE 25 |
|---|---|---|
| Chip and PIN at POS | 051 | 00 |
| Contactless | 071 | 00 |
| Magnetic stripe swipe | 901 | 00 |
| Typed in because the stripe was unreadable | 011 | 71 |
| MOTO | 012 | 08 |
| E-commerce | 012 | 59 |
| ATM | 051 | 02 |
| Pre-authorization | 051 | 06 |

## Example (ASCII encoding)
```
MTI    0100
DE 22  051
DE 25  00     <- exactly 2 characters, no length prefix
```

## Fields that do have sub-elements (for reference)

### Mastercard DE 61 (POS Data), LLL, ans...26

| Subfield | Name | Length | Example values |
|---|---|---|---|
| 1 | POS terminal attendance | 1 | 0 attended, 1 unattended, 2 no terminal |
| 2 | Reserved | 1 | 0 |
| 3 | POS terminal location | 1 | 0 on premises, 1 off premises, 2 at cardholder (e-commerce), 4 no terminal |
| 4 | POS cardholder presence | 1 | 0 present, 1 not present, 2 MOTO, 4 standing order or recurring, 5 e-commerce |
| 5 | POS card presence | 1 | 0 present, 1 not present |
| 6 | POS card capture capability | 1 | 0 no, 1 yes |
| 7 | POS transaction status | 1 | 0 normal, 4 pre-authorized |
| 8 | POS transaction security | 1 | 0 no concern, 1 suspected fraud |
| 9 | Reserved | 1 | 0 |
| 10 | Cardholder-activated terminal level | 1 | 0 not CAT, 1–9 CAT levels |
| 11 | Terminal input capability | 1 | 2 mag stripe, 5 chip, 6 key entry, 3 contactless |
| 12 | Authorization life cycle | 2 | 00–99 |
| 13 | Country code | 3 | e.g. 840 (USA) |
| 14 | Postal code | up to 10 | e.g. 10001 |

### Visa DE 60 (Additional POS Information), LL, up to 12 positions

| Position | Name | Example values |
|---|---|---|
| 60.1 | Terminal type | 0 unspecified, 3 unattended, 5 e-commerce or electronic cash register |
| 60.2 | Terminal entry capability | 2 mag stripe, 5 chip, 8 contactless |
| 60.3 | Chip condition code | 0 normal, 1–2 fallback after a chip failure |
| 60.4 | Special condition indicator | e.g. 7 for cryptocurrency or quasi-cash |
| 60.5 | Reserved | 00 |
| 60.6 | Chip transaction indicator | 0, 1, 2 |
| 60.7 | Chip card authentication reliability | 0, 1, 2 |
| **60.8** | **MOTO / e-commerce indicator (ECI)** | **01 MOTO, 05 3DS authenticated, 06 attempted, 07 not authenticated** |
| 60.9 | Cardholder ID method | 1 signature, 2 PIN, 4 none |
| 60.10 | Partial authorization indicator | 0 not supported, 1 supported |

The Visa DE 60 and Mastercard DE 61 layouts are the common published formats. Positions and values change between scheme releases, so check the current scheme spec before relying on them.

## Interview answer
> "In ISO 8583:1987, DE 25 is the POS Condition Code: numeric, fixed length 2, with no sub-elements. It's one code for the transaction's condition, for example 00 normal, 08 MOTO, 59 e-commerce. Because two digits can't say much, schemes moved the detail into fields that do have sub-elements: Mastercard uses DE 61, Visa uses DE 60, and ISO 8583:1993 uses a 12-position DE 22. In the 1993 version, DE 25 was reused as a 4-digit Message Reason Code."

## QA test ideas
- Send a 1-digit or 3-digit DE 25. The host should reject it as a format error.
- Send non-numeric characters such as `A1`. The host should reject them.
- Send an unknown value such as `99`. Check whether the host declines it (response code 12 or 30) or ignores it.
- Check that the response echoes DE 25 unchanged.
- Check mismatches with DE 22, for example DE 25 = 59 with DE 22 = 051 (e-commerce with a chip read). The host should flag or decline it.
- Check that DE 25 = 08 or 59 triggers the card-not-present rules (CVV2 required, no PIN accepted).
- If bit 25 is set in the bitmap but the field is missing, the message should fail to parse.
