# Euronet EFT Switch interview prep

> **Version 1.4 · 30 Dec 2026** · [change history](README.md#change-history)

Walk-in interview: Saturday, 9 January 2027, Thane.
Job focus: EFT switch implementation, ISO 8583, ATM/POS acquiring, debit cards, Visa/ATM simulators, one programming language, production support.

## 1. What they're really hiring for

Euronet runs a large ATM network, does ATM and POS acquiring, offers DCC, and sells its own payments switch software, called **Ren**. Read Euronet's Ren product page before the interview. The role is a switch engineer who can **configure, test and support** card transactions as they pass through a switch. Expect three kinds of questions:

1. **Concepts**: ISO 8583, transaction flows, response codes, keys and PINs
2. **Scenarios**: "What would you do if…" (production support)
3. **Your experience**: your project, simulators you've used, one programming language, SQL and Unix

## 2. EFT switch: core concepts

**"What is an EFT switch?"**
> "An EFT switch is middleware that receives card transactions from channels like ATMs, POS terminals and e-commerce, **validates** them, **routes** them by BIN to the right destination (the issuer, a Visa or Mastercard network, or a domestic network like NPCI/RuPay), **converts formats and protocols**, **translates PINs** through an HSM, **logs** everything, and supports **reversals, store-and-forward, stand-in processing and end-of-day settlement and reconciliation**."

| Function | What to say |
|---|---|
| **Routing** | Uses a **BIN table**: the first 6–8 digits of the PAN decide the destination. On-us cards go to the bank's own core system. Off-us cards go to Visa, Mastercard or NPCI. |
| **Protocol conversion** | ATMs speak **NDC/DDC**, POS terminals speak a terminal protocol, and the switch converts both to ISO 8583 for the networks. |
| **PIN translation** | The PIN block arrives encrypted under the terminal's key (TPK). The HSM re-encrypts it under the zone key for the destination (ZPK). The clear PIN is never visible. |
| **STIP (stand-in processing)** | If the issuer is down, the switch approves or declines **on the issuer's behalf** using its rules and limits, then sends advices (0120) later. |
| **SAF (store and forward)** | Advices and reversals that couldn't be delivered are queued and resent until the other side acknowledges them. |
| **Timeouts and reversals** | No response before the timeout means the switch sends a **0400/0420 reversal** so the customer's money isn't held or deducted. |
| **Network management** | 0800/0810: **sign-on, sign-off, echo test (heartbeat), key exchange**. |
| **Reconciliation** | Matches switch logs against network files and core banking at end of day, and finds mismatches. |

**On-us vs off-us**
- **On-us**: our card at our ATM. The switch sends it straight to our core banking.
- **Off-us**: another bank's card at our ATM (we're the acquirer), or our card at another bank's ATM (we're the issuer). Either way it goes through the network.

## 3. ISO 8583: must-know points

**Message structure:** `[Length header] [MTI] [Primary bitmap] [Secondary bitmap if bit 1 is set] [Data elements]`

- **MTI**: 4 digits for **version, class, function and origin**. For example, in 0200: 0 = 1987 version, 2 = financial, 0 = request, 0 = from the acquirer.
- **Bitmap**: 64 bits that say which fields are present. If bit 1 is set, a secondary bitmap follows for fields 65–128.
- **Field types**: fixed length, **LLVAR** (2-digit length prefix) and **LLLVAR** (3-digit length prefix).
- **Encodings**: ASCII, BCD (packed), EBCDIC, binary. Many problems come from an encoding mismatch.
- **TCP length header**: usually 2 bytes (binary) or 4 bytes (ASCII) before the message.

**MTIs**

| MTI | Purpose |
|---|---|
| 0100/0110 | Authorization (dual message: POS credit, pre-auth) |
| 0120/0130 | Authorization advice (e.g. after STIP) |
| 0200/0210 | Financial (ATM withdrawal, debit POS) |
| 0220/0230 | Financial advice (completion) |
| 0400/0410, 0420/0430 | Reversal and reversal advice |
| 0500/0510 | Reconciliation |
| 0800/0810 | Network management |

**Key data elements (1987)**

| DE | Name | DE | Name |
|---|---|---|---|
| 2 | PAN | 35 | Track 2 |
| 3 | Processing code (00 purchase, 01 withdrawal, 09 purchase with cash back, 20 refund, 30 or 31 balance inquiry (30 in Mastercard, 31 in Visa and many others), 40 transfer) | 37 | RRN |
| 4 | Amount | 38 | Auth code |
| 7 | Transmission date/time | 39 | **Response code** |
| 11 | STAN | 41/42 | Terminal ID / Merchant ID |
| 12/13 | Local time/date | 43 | Merchant name and location |
| 14 | Expiry | 49 | Currency |
| 18 | MCC (6011 = ATM) | 52 | PIN block |
| 22 | POS entry mode | 54 | Additional amounts (balance) |
| 25 | POS condition code | 55 | EMV chip data |
| 28 | Fee/surcharge | 70 | Network management code (001 sign-on, 002 sign-off, 301 echo, 161 key change) |
| 32 | Acquirer ID | 90 | Original data elements (for reversals) |
| | | 95 | Replacement amounts (partial dispense) |

**Response codes**: memorise these.
`00` approved · `05` do not honour · `12` invalid transaction · `13` invalid amount · `14` invalid card · `30` format error · `41` lost card · `43` stolen card · `51` insufficient funds · `54` expired card · `55` wrong PIN · `57` not permitted to cardholder · `58` not permitted to terminal · `61` over withdrawal limit · `65` over frequency limit · `75` PIN tries exceeded · `91` issuer unavailable · `94` duplicate · `96` system malfunction

## 4. ATM acquiring

**Cash withdrawal flow (say it step by step):**
1. The card is inserted, the ATM reads chip or track data, and the customer enters a PIN, which is encrypted at the PIN pad under the TPK.
2. The ATM sends an **NDC transaction request** to the switch.
3. The switch converts it to an **ISO 8583 0200** (processing code 01, MCC 6011) and translates the PIN under the ZPK.
4. It routes by BIN: on-us to core banking, off-us to the network and then the issuer.
5. The issuer checks the PIN, balance and limits and returns a **0210** with DE 39 = 00.
6. The switch sends a **transaction reply** to the ATM, and the ATM dispenses cash.
7. The ATM confirms the dispense. If it fails, the switch sends a **reversal**.

**ATM questions they love:**
- **"Cash not dispensed but account debited?"** The switch sends a **0420 reversal** with the full amount, or the bank raises a reconciliation-based refund if the reversal failed. Check the ATM's electronic journal (EJ) and the switch logs.
- **"Partial dispense?"** The switch sends a **0420 with DE 95 (replacement amounts)** holding the amount actually dispensed. The issuer reverses only the difference.
- **"Timeout after the issuer approved?"** The switch reverses (0420), so even if the issuer approved it, the hold is released.
- **NDC basics**: states, screens, and the transaction request and reply messages. The host controls the ATM. The ATM is "dumb".
- **ATM reconciliation**: cassette counters, cash loaded vs. dispensed, matching EJ to switch logs to core banking.
- **Surcharge**: DE 28. **DCC at ATM**: the cardholder chooses home currency, an exchange rate is applied, and the extra amounts go in DE 6/10/51. Euronet is a big DCC provider, so mention it.

## 5. POS acquiring and EMV

- **Dual message (credit)**: 0100 auth, then clearing later. **Single message (debit)**: 0200.
- **Transaction types**: purchase, pre-auth and completion (0100 then 0220), void, refund (DE 3 = 20), reversal, balance inquiry, cash-back (DE 54).
- **Partial approval (DE 39 = 10)**: only for purchases, and only when the terminal says it supports it. **Never for a cash withdrawal**: cash is approved or declined for the full amount. Purchase with cash back (DE 3 = 09, cash part in DE 54) is approved in full, declined, or approved for the purchase only with **87**. See [note 08](08-mastercard-tpr-key-rules.md).
- **EMV basics**: the card produces an **ARQC** cryptogram, and the issuer checks it and returns an **ARPC** (DE 55). Know these tags:
  `9F26` ARQC · `9F27` cryptogram info · `9F10` issuer app data · `9F37` unpredictable number · `9F36` ATC · `95` TVR · `9A` date · `9C` type · `9F02` amount · `5F2A` currency · `82` AIP · `9F1A` country
- **Fallback**: the chip failed, so the card is swiped. DE 22 = 80 or 90 is flagged as high risk.
- **Contactless**: DE 22 = 07. PIN is skipped below the CVM limit.
- **Terminal batch settlement** at end of day.

## 6. Debit card processing (issuer side)

- **Checks in order**: card status (active, blocked, hot) → expiry → **PIN** (HSM checks the PVV or IBM offset) → **CVV or chip cryptogram** → account linked → **daily limits** (amount and count) → **balance** from core banking → approve and place a hold, or debit.
- **PIN tries exceeded (75)**: block the PIN after N wrong attempts.
- **Card life cycle**: issue, activate, PIN generation, hotlist, replace, renew.

## 7. Security, HSM and keys

| Key | Purpose |
|---|---|
| **ZMK** | Zone master key, shared between the switch and a network. Used to exchange other keys. |
| **ZPK** | Zone PIN key. Encrypts PIN blocks between the switch and the network. |
| **TMK / TPK** | Terminal master key and terminal PIN key for ATMs and POS terminals |
| **PVK / CVK** | PIN verification key and card verification key (issuer side) |
| **BDK / DUKPT** | A unique key per transaction on POS terminals |

- **PIN block format ISO 0**: PIN XOR PAN. Know that it exists.
- **Key exchange**: 0800 with DE 70 = 161 (or similar), with the new key encrypted under the ZMK.
- **Key mismatch** shows up as **PIN errors (55) or cryptographic errors** for all transactions on a link. A classic production support question.
- **PCI DSS**: never log the full PAN, PIN, CVV or track data. Mask the PAN (first 6 and last 4 digits).

## 8. Simulators (Visa / ATM)

They'll ask: *"Which simulators have you used and how?"* Structure your answer like this:
- **What**: an ATM simulator (sends NDC or ISO messages like a real ATM), a Visa simulator (pretends to be VisaNet), a POS or host simulator.
- **How**: set up the connection (IP, port, header format), load test cards and keys, run scripts for each scenario, check DE 39 and the other response fields, check the switch logs and database.
- **What you tested**: approval, each decline code, timeouts that should trigger reversals, partial dispense, duplicate STANs, wrong PIN, PIN tries exceeded, expired card, sign-on and echo, key exchange, format errors (bad length or bitmap).

**The iso8583-practice repo is your practice simulator.** It has an issuer host and a terminal. Run them, send messages, and be ready to say *"I built an ISO 8583 host and terminal simulator in Java to practise message packing and unpacking, bitmaps and response handling."* That's a strong talking point for "knowledge of at least one programming language". It now also covers preauthorization with incremental and completion, final authorization, refund authorization, purchase with cash back (87) and partial approval (10). On the ATM side it has daily cash limits (61 and 65), partial dispense and dispenser faults with the right reversals, retracted cash that is not auto-reversed, stand-in advices (0120 and 0121), and an end-of-day reconciliation job that matches the ATM journal, the issuer log and the clearing files. On the network side it follows the RuPay spec: a MAC in DE 48 tag 099 (89 when it is wrong), online ZPK and ZAK exchange with key check values, PIN blocks encrypted under the ZPK, 98 for a duplicate reversal, reversals accepted for 3 cutovers, stand-in reasons in DE 60, and no echo of sensitive fields. It also handles Visa 0101 repeats and loads Mastercard's T057 rate file. For Visa cards it follows the VisaNet field rules: account verification (85), the ATM access fee in DE 28, the original amount in DE 54 on a partial approval, the reversal edits, ATM reversal reasons 2501–2504 and 76 for a reversal with no original. 68 automated JUnit scenarios.

For timeouts, stand-in, keys, MAC, chip and back-office files, read [note 10](10-rupay-and-switch-operations.md). For Visa's fields one by one, read [note 11](11-visanet-field-guide.md).

## 9. Production support scenarios

Answer with: **check → find the cause → fix → prevent**.

| Scenario | How to answer |
|---|---|
| **Sudden spike in declines** | Check which response code. If it's 91/96, it's an issuer or network link. If it's 55, it's a key problem. If it's 30, a format change. Is it one BIN, one terminal or everything? Check logs and recent changes. |
| **Network link down** | Check whether sign-on and echo are failing (0800). Check the TCP connection with telnet or netstat. Is STIP active? Contact the network, then sign on again. Make sure SAF sends the queued advices after recovery. |
| **All PIN transactions failing** | Most likely a key mismatch after a key exchange. Check the HSM logs and the key check values (KCV) on both sides. |
| **Reconciliation mismatch** | Compare switch, network and core banking records using RRN and STAN. Look for missing reversals, late responses and duplicates. |
| **Customer debited but no cash** | Find the transaction by RRN, PAN (masked), terminal ID and time. Check the EJ, whether a reversal was sent, and whether the issuer acknowledged it. |
| **Slow responses** | Check response times per destination, HSM load, database locks and thread pools. |

**Unix commands they expect:** `grep`, `tail -f`, `awk`, `less`, `ps -ef`, `netstat -an | grep <port>`, `telnet <ip> <port>`, `df -h`, `top`.

**SQL they may ask:**
```sql
-- Declines by response code in the last hour
SELECT resp_code, COUNT(*) FROM txn_log
WHERE txn_time > SYSDATE - 1/24
GROUP BY resp_code ORDER BY 2 DESC;

-- Approved transactions with no matching completion (missing reversal check)
SELECT t.rrn, t.pan_masked, t.amount
FROM txn_log t
WHERE t.mti = '0200' AND t.resp_code = '00'
  AND t.status = 'TIMEOUT'
  AND NOT EXISTS (SELECT 1 FROM txn_log r WHERE r.rrn = t.rrn AND r.mti IN ('0400','0420'));
```

## 10. Questions you're likely to get (practise saying these out loud)
1. Explain your current project and your role in it.
2. What is an EFT switch? What does it do?
3. Explain the ATM withdrawal flow end to end.
4. Explain the ISO 8583 structure. What is a bitmap? How do you decode one?
5. Difference between 0100 and 0200? 0400 and 0420?
6. STAN vs RRN?
7. What happens on a timeout? Partial dispense?
8. What is STIP? What is SAF?
9. How is a PIN protected from the ATM to the issuer?
10. What is DE 55? Name 5 EMV tags.
11. What do response codes 05, 51, 55, 91 and 96 mean?
12. What is BIN routing? On-us vs off-us?
13. Have you used a simulator? Walk us through a test case.
14. The declines spike at 2 AM. What do you do?
15. Write SQL to find failed transactions for one terminal.

**Practice exercise:** decode this bitmap by hand. Hex `7234054128C08000` → convert to binary → list the fields that are set.

## 11. Study plan until 9 January

| Days | Focus |
|---|---|
| Dec 24–26 | ISO 8583 structure, MTIs, key DEs, response codes, bitmap decoding |
| Dec 27–29 | ATM flow, NDC basics, reversals, partial dispense, ATM reconciliation |
| Dec 30–Jan 1 | POS and EMV, DE 55 tags, dual vs single message, debit processing |
| Jan 2–3 | Keys, HSM, PIN translation, STIP, SAF, network management |
| Jan 4–5 | Production support scenarios, Unix and SQL practice |
| Jan 6–7 | Run the repo's host and terminal, prepare the simulator story, read up on Euronet and Ren |
| Jan 8 | Mock interview, revise response codes and MTIs, print your resume |

**On the day:** bring printed copies of your resume. Have one project story ready, framed as Situation → Task → Action → Result. Have 2 questions ready for them, for example *"Which switch product does this team work on (Ren or others), and is the role more implementation or support?"*
