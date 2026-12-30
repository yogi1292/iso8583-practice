# Glossary: abbreviations used in these notes

> **Version 1.1 · 30 Dec 2026** · [change history](README.md#change-history)

Each abbreviation has its full form, a short definition, and a use case showing where you meet it in real payments work. Grouped by topic. Within each group, terms are in alphabetical order.

> **About "TVK":** TVK is not a standard industry abbreviation. In ATM and switch projects it is usually a mishearing or a local name for one of the terminal keys: **TPK** (terminal PIN key), **TAK** (terminal authentication/MAC key) or **TMK** (terminal master key). Some vendors use their own names, such as "terminal verification key" for a MAC key. If you hear it in the interview, ask: "Do you mean the terminal PIN key or the MAC key?" That shows you know the key hierarchy.

## 1. ATM and devices

| Term | Full form | What it is | Use case |
|---|---|---|---|
| **ATM** | Automated Teller Machine | Self-service terminal for cash withdrawal, balance inquiry, deposit, PIN change | A customer withdraws ₹5,000; the ATM sends an NDC request to the acquirer switch |
| **BNA** | Bunch Note Acceptor | ATM module that accepts a stack of notes for cash deposit | Cash deposit machines; tests for counterfeit and rejected notes |
| **CDM** | Cash Dispensing Machine (also Cash Dispenser Module) | A machine (or module) that only dispenses cash | White-label cash-only ATMs |
| **CIT** | Cash-in-Transit | The agency that loads cash into ATMs and collects it | The CIT loading report is matched to the ATM cash GL at replenishment |
| **CRM** | Cash Recycler Machine | ATM that takes deposits and reuses the notes for withdrawals | Recon must handle deposits and dispenses from the same cassettes |
| **DDC** | Diebold Direct Connect | Diebold's ATM-to-host message protocol, similar to NDC | Diebold ATMs on the switch use DDC; the switch converts it to ISO 8583 |
| **EJ** | Electronic Journal | The ATM's log of every step: card in, PIN entered, notes dispensed, presented, taken or retracted, faults | Proof of dispense for recon and "cash not received" disputes |
| **EPP** | Encrypting PIN Pad | Tamper-resistant ATM/POS keypad that encrypts the PIN as it is typed | The PIN leaves the EPP already encrypted under the TPK |
| **NDC** | NCR Direct Connect | NCR's ATM-to-host protocol: the host sends screens and states; the ATM sends transaction requests and status messages | Euronet-style switches drive NCR ATMs over NDC, then convert to ISO 8583 0200 |
| **POS** | Point of Sale | The card terminal at a merchant | A shop's terminal sends 0100/0200 to the acquirer |
| **SST** | Self-Service Terminal | General name for ATMs, kiosks and CDMs | Device monitoring dashboards |
| **WLA** | White Label ATM | ATM owned and run by a non-bank company licensed by RBI | Euronet and others run WLAs; transactions go through a sponsor bank to NFS |
| **XFS** | eXtensions for Financial Services (CEN/XFS) | Standard software interface between ATM applications and devices (dispenser, card reader, EPP) | Multi-vendor ATM software controls Diebold and NCR hardware the same way |

## 2. Keys, PIN and security

| Term | Full form | What it is | Use case |
|---|---|---|---|
| **3DES / TDES** | Triple DES | Symmetric encryption used for PIN blocks and keys | PIN blocks are encrypted with a 3DES TPK or ZPK |
| **AES** | Advanced Encryption Standard | Newer symmetric encryption replacing 3DES | Newer key blocks and PIN format 4 |
| **BDK** | Base Derivation Key | The master key from which DUKPT keys for each terminal are derived | Held only in the HSM; the POS never sees it |
| **CVK** | Card Verification Key | Key used to calculate and check CVV/CVC values | The issuer's HSM checks CVV2 on an e-commerce transaction |
| **DUKPT** | Derived Unique Key Per Transaction | Scheme where every transaction uses a new key derived from the BDK and a counter (KSN) | POS terminals: if one key leaks, past transactions stay safe |
| **HSM** | Hardware Security Module | Tamper-proof device that does all key and PIN operations | The switch asks the HSM to translate a PIN from TPK to ZPK |
| **KCV** | Key Check Value | First few hex digits of a key encrypting zeros; used to confirm a key without showing it | After key loading, both sides compare KCVs; a mismatch explains every PIN failing |
| **KSN** | Key Serial Number | Sent with a DUKPT PIN block so the host can derive the same key | Sent in DE 53 or a private field on POS PIN transactions |
| **LMK** | Local Master Key | The HSM's own master key; all other keys are stored encrypted under it | Key database entries are "under LMK" |
| **MAB** | Message Authentication Block | The 8-byte result of the MAC calculation; part of it is sent as the MAC | RuPay: bits 1–32 are the MAC, bits 33–64 the residue |
| **MAC** | Message Authentication Code | A checksum computed with a secret key to prove a message wasn't changed | DE 64/DE 128 on links that require message integrity |
| **PCI DSS** | Payment Card Industry Data Security Standard | Security rules for anyone who stores, processes or transmits card data | Never log the full PAN, CVV or PIN; mask the PAN in logs and test evidence |
| **PCI PIN** | PCI PIN Security Requirements | Rules for handling PINs and keys | Key ceremonies, dual control, split knowledge |
| **PIN** | Personal Identification Number | The cardholder's secret number | Online PIN at ATMs, sent encrypted in DE 52 |
| **PVK** | PIN Verification Key | Key used to calculate and check the PVV | The issuer HSM checks the PIN against the PVV |
| **PVV** | PIN Verification Value | A value derived from the PIN, PAN and PVK, stored by the issuer instead of the PIN | Wrong PVV result means DE 39 = 55 |
| **TAK** | Terminal Authentication Key | Key used to MAC messages between terminal and host | Terminal-to-host message integrity |
| **TMK** | Terminal Master Key | Loaded into the ATM/POS manually (dual control); used to send new working keys | Remote key load: the host sends a new TPK encrypted under the TMK |
| **TPK** | Terminal PIN Key | Working key that encrypts the PIN block between the terminal and the acquirer | The EPP encrypts the PIN under the TPK; the HSM translates it to the ZPK |
| **TR-31** | ANSI X9 TR-31 key block | Standard format for exchanging keys with their usage bound in | Modern key exchange between switch and network |
| **TVK** | Not standard | See the note at the top | Ask which key is meant |
| **ZAK** | Zone Authentication Key | Key shared by a bank and the network to calculate MACs | RuPay MAC in DE 48 tag 099 uses the ZAK; NPCI replaces it online with 0800 DE 70 = 185 |
| **ZMK / ZCMK** | Zone Master Key / Zone Control Master Key | Key shared between two institutions (for example bank and NFS) to exchange working keys | Set up once in a key ceremony |
| **ZPK** | Zone PIN Key | Working key that encrypts PIN blocks between institutions | The PIN travels acquirer → NFS → issuer under ZPKs |

## 3. Card, chip and cardholder verification

| Term | Full form | What it is | Use case |
|---|---|---|---|
| **AAC** | Application Authentication Cryptogram | Chip's decline cryptogram | The card declines offline |
| **AID** | Application Identifier | Identifies the chip application (Visa, Mastercard, RuPay) | The terminal selects the AID, e.g. A0000000031010 for Visa |
| **AIP** | Application Interchange Profile | Tag 82: what the chip supports | Tells the terminal whether offline data authentication is supported |
| **ARPC** | Authorization Response Cryptogram | Issuer's cryptogram proving the response is genuine | Returned in DE 55; the card checks it |
| **ARQC** | Authorization Request Cryptogram | Chip's cryptogram asking for online authorization (tag 9F26) | The issuer validates it; a failure can mean a cloned card |
| **ATC** | Application Transaction Counter | Counter in the chip that increases each transaction (tag 9F36) | Replay detection: a repeated ATC is suspicious |
| **BIN / IIN** | Bank Identification Number / Issuer Identification Number | First 6 or 8 digits of the PAN; identify the issuer and network | The switch routes by BIN: on-us or off-us |
| **CDA / DDA / SDA** | Combined / Dynamic / Static Data Authentication | EMV offline card authentication methods | The terminal checks the card is genuine before going online |
| **CDCVM** | Consumer Device CVM | The phone verifies the cardholder (fingerprint, face) | Contactless with a phone above the CVM limit without a PIN |
| **CSU** | Card Status Update | 4 bytes in tag 91 telling the chip what to do: approve, reset PIN tries, add to or deduct from the offline balance | `80 C4 00 00` = approved, no balance change; the ARPC is calculated over it |
| **CVM** | Cardholder Verification Method | How the cardholder is verified: PIN, signature, CDCVM, none | Contactless above the limit needs a CVM |
| **CVN** | Cryptogram Version Number | Which cryptogram algorithm the card uses | RuPay qSPARC uses CVN 5 (triple DES); test plans run cards with different CVNs |
| **CVR** | Card Verification Results | Card-side flags inside the IAD (9F10): offline PIN result, counters exceeded, and so on | Issuer checks it; a CVR failure is RuPay code E5 |
| **CVV2 / CVC2** | Card Verification Value 2 / Card Verification Code 2 | 3-digit code printed on the card | E-commerce only; must not be asked for on chip transactions |
| **CVV / CVC** | Card Verification Value (Visa) / Card Verification Code (Mastercard) | Check value in the magnetic stripe or chip data | Detects altered track data |
| **EMV** | Europay, Mastercard, Visa | The chip card standard | DE 55 carries the chip data |
| **IAD** | Issuer Application Data (tag 9F10) | Proprietary card data sent to the issuer: key index, CVR, counters | The issuer host validates it and uses it in the ARQC and ARPC |
| **iCVD** | Integrated-chip Card Verification Data | The chip's CVV in the track 2 equivalent data | A wrong iCVD is declined; a standard certification case |
| **iCVV** | Integrated Chip CVV | Different CVV in the chip's track 2 image | Stops chip data being used to make a magstripe clone |
| **NFC** | Near Field Communication | Radio technology used for contactless cards and phones | Tap-to-pay |
| **PAN** | Primary Account Number | The card number (DE 2) | Always masked in logs: 411111******1111 |
| **qSPARC** | Quick Specification for Payment Application of RuPay Chip | RuPay's contact and contactless (dual interface) chip application | Type 1 = purchases; Type 2 adds offline balance (Money Add) |
| **TC** (chip) | Transaction Certificate | Chip's approval cryptogram | Sent in clearing as proof the chip approved |
| **TSI** | Transaction Status Information | Tag 9B: which EMV steps were performed | Debugging chip flows |
| **TVR** | Terminal Verification Results | Tag 95: bits showing what failed in the terminal's checks | Issuer risk decisions; QA checks the bits are set correctly |

## 4. ISO 8583 and messages

| Term | Full form | What it is | Use case |
|---|---|---|---|
| **BCD** | Binary Coded Decimal | Two digits packed into one byte | Some host specs pack numeric fields in BCD |
| **DE** | Data Element | One numbered field in an ISO 8583 message | DE 39 = response code |
| **EBCDIC** | Extended Binary Coded Decimal Interchange Code | IBM character encoding | Some networks (e.g. older Visa links) use EBCDIC instead of ASCII |
| **ISO 8583** | International standard 8583 | The message standard for card transactions | Every authorization, reversal and network message |
| **LLVAR / LLLVAR** | 2-digit / 3-digit length variable field | Variable-length field with a length prefix | DE 2 (LLVAR), DE 55 (LLLVAR) |
| **MTI** | Message Type Indicator | 4-digit type at the start of each message: version, class, function, origin | 0200 request, 0210 response, 0420 reversal advice |
| **RRN** | Retrieval Reference Number | 12-character reference (DE 37) that stays the same through the transaction's life | Matching across switch log, network file and core banking |
| **SAF** | Store and Forward | Queue that keeps sending an advice (e.g. 0420) until it is acknowledged | A reversal with no 0430 is resent as 0421 |
| **STAN** | System Trace Audit Number | 6-digit number (DE 11) the sender assigns to each message | Matching a request to its response and a reversal to its original |
| **TLV** | Tag-Length-Value | Encoding where each item has a tag, length and value | DE 55 EMV data, Mastercard DE 48 subelements |

## 5. Networks, regulators and organizations

| Term | Full form | What it is | Use case |
|---|---|---|---|
| **BBPS** | Bharat Bill Payment System | NPCI's bill payment network | Bill payment at ATMs or apps |
| **IMPS** | Immediate Payment Service | NPCI's 24×7 instant fund transfer | Fund transfer at ATMs |
| **NFS** | National Financial Switch | NPCI's domestic ATM network in India | Another bank's card at our ATM goes through NFS |
| **NPCI** | National Payments Corporation of India | Runs NFS, RuPay, UPI, IMPS | Publishes NFS rules, fees and settlement files |
| **PCI SSC** | PCI Security Standards Council | Body that writes PCI DSS and PIN rules | Compliance audits |
| **RBI** | Reserve Bank of India | India's central bank and payments regulator | T+5 refund rule for failed ATM transactions, ₹100/day compensation |
| **UPI** | Unified Payments Interface | NPCI's real-time account-to-account payment system | UPI cash withdrawal (ICCW) at ATMs |
| **V.I.P.** | VisaNet Integrated Payment system | Visa's authorization system (BASE I for dual message, SMS for single message) | Visa authorization messages |

## 6. Switch, host and bank systems

| Term | Full form | What it is | Use case |
|---|---|---|---|
| **CBS** | Core Banking System | The bank's account system (e.g. Finacle, Flexcube) | The issuer switch asks CBS to debit the account |
| **CMS** | Card Management System | System that issues and manages cards, limits and status | Hot-listing a lost card (DE 39 = 41) |
| **DCF** | Draft Capture File | Acquirer file of captured POS transactions, input to settlement and outgoing clearing | Back office loads the DCF, then builds the outgoing files |
| **DeV / AV / IV** | Device / Acquirer / Issuer Validation | The three kinds of NPCI certification project in the NIV tool | An issuer bank runs IV cases before going live on RuPay |
| **EFT** | Electronic Funds Transfer | Moving money electronically | "EFT switch" = the system routing card transactions |
| **FRM** | Fraud Risk Management | Real-time fraud scoring and rules | Declines suspicious transactions with 59 or similar |
| **GL** | General Ledger | The bank's accounting books | ATM cash GL, settlement GL, fee income GL |
| **LMM** | Liquidity Management Module | NPCI control capping the total issuer transactions it routes for a bank | Over the cap, NPCI declines (compliance code M6) |
| **MID** | Merchant ID | Identifies the merchant (DE 42) | Merchant settlement and MDR |
| **NIV** | Network Integration Validation | NPCI's online test tool that plays acquirer, issuer or network for certification | Pass criteria shown per field: expected, actual, OK / NOK |
| **PIF** | Product Information Form | The bank's form listing what it supports; drives which certification cases apply | Cases not in the PIF are greyed out in NIV |
| **PTLF** | POS Transaction Log File (BASE24 name) | The switch's daily log of every transaction, used by settlement and recon | Back office loads the PTLF with the DCF |
| **STIP** | Stand-In Processing | The network approves or declines for the issuer when the issuer is down | Mastercard approves within issuer limits; the issuer is liable; 0120 advices later |
| **TID** | Terminal ID | Identifies the ATM or POS (DE 41) | Recon key: TID + RRN + STAN + date |

## 7. Clearing, settlement and reconciliation

| Term | Full form | What it is | Use case |
|---|---|---|---|
| **ARD** | Acquirer Reference Data | Mastercard's 23-digit reference for a clearing record (DE 31) | Chargebacks quote the ARD |
| **ARDEF** | Account Range Definition | Visa's BIN / account range file | Loaded daily so the back office knows card type, country and product per BIN |
| **ARN** | Acquirer Reference Number | Visa's 23-digit reference for a clearing record | The customer's bank traces a refund by ARN |
| **CTF** | Collection / Clearing Transaction File | Visa BASE II file; "incoming CTF" is what Visa sends a member each day | Holds TC 05–07 presentments, TC 15 chargebacks, TC 46 VSS reports, header and trailers |
| **DSR** | Daily Settlement Report | Summary of a settlement cycle | Check the amount the bank pays or receives in each cycle |
| **EP100A** | Edit Package report 100A | Mastercard report of clearing records rejected by its edits | Rejected records are fixed and resent; shows in the rejection report |
| **GCMS** | Global Clearing Management System | Mastercard's clearing system | Processes IPM files |
| **IPM** | Integrated Product Messages | Mastercard's clearing file format (ISO 8583-based, 1240/1442/1644/1740) | Incoming T112 file |
| **JV** | Journal Voucher | One accounting entry: date, debit account, credit account, amount, narration | Settlement JVs are posted to the GL, through maker-checker |
| **MPE** | Member Parameter Extract | Mastercard's reference table file (BIN ranges, fees) | Updating BIN tables |
| **NTSL** | Net Settlement Report | NPCI's net position report for each settlement cycle | Accounting entries for NFS settlement |
| **PDS** | Private Data Subelement | Mastercard's tagged subfields in DE 48 of IPM records | PDS 0148 currency exponents, PDS 0158 business activity |
| **RDW** | Record Descriptor Word | 4-byte length prefix on each IPM record | Reading a raw T112 file |
| **RGCS** | RuPay Global Clearing and Settlement | RuPay's clearing and settlement system and its file specification | RuPay incoming and outgoing files follow RGCS formats |
| **SMS / DMS** | Single Message System / Dual Message System | Single: auth and clearing in one message (0200, ATM, debit). Dual: auth (0100) then a separate clearing file | ATM cash is SMS; credit card POS is DMS |
| **T057** | Mastercard bulk file type 057 | Daily currency conversion rate file: buy, mid and sell rate per currency against USD | Loaded daily; INR per EUR = INR per USD / EUR per USD |
| **T067 / T068** | Mastercard bulk file types 067 and 068 | MPE BIN tables: T067 daily update, T068 full replacement | The back office keeps BIN data current without ordering a full file |
| **T112** | Mastercard bulk file type 112 | The incoming IPM clearing file | Presentments, chargebacks and fees for the issuer or acquirer |
| **T+1 / T+5** | Transaction date plus 1 / 5 days | Time limits counted from the transaction date | RBI: failed ATM transaction refunded by T+5 |
| **TCR** | Transaction Component Record | One 168-character record within a Visa transaction (TCR0, TCR1, TCR5) | TCR0 holds the main fields |
| **TC** (Visa clearing) | Transaction Code | Visa BASE II record type: TC05 purchase, TC06 refund, TC07 cash, TC25 reversal | Reading the BASE II file |
| **TQR4** | Mastercard report TQR4 | Report of dispute (chargeback) settlement | Updates dispute cases in the back office |
| **TTUM** | Transfer transaction upload maintenance (core banking bulk upload) | One file that posts many debits or credits at once | Merchant settlement credits are posted through a TTUM file |
| **VCR** | Visa Claims Resolution | Visa's dispute process; TC 33 VCR records report dispute settlement | Back office reads them to update chargeback cases |
| **VSS** | Visa Settlement Service | Visa's settlement reports | Checking the Visa net settlement amount |

## 8. Merchants, e-commerce and transaction types

| Term | Full form | What it is | Use case |
|---|---|---|---|
| **3DS** | 3-D Secure | Online cardholder authentication (OTP, app approval) | India e-commerce must be authenticated |
| **AAV / UCAF** | Accountholder Authentication Value / Universal Cardholder Authentication Field | Mastercard's 3DS proof value and the field that carries it | Sent in DE 48 SE 43 |
| **AVS** | Address Verification Service | Checks the billing address against the issuer's | US/UK card-not-present |
| **CAT** | Cardholder-Activated Terminal | Unattended terminal: fuel pump, kiosk, toll | Fuel (MCC 5542) uses preauth then completion |
| **CAVV** | Cardholder Authentication Verification Value | Visa's 3DS proof value | Sent in Visa DE 126 or similar |
| **CIT / MIT** | Customer-Initiated / Merchant-Initiated Transaction | Who started the payment: the cardholder, or the merchant using stored details | A subscription renewal is an MIT |
| **CNP / CP** | Card Not Present / Card Present | Whether the card was physically at the terminal | E-commerce is CNP; DE 22 and DE 25 show it |
| **COF** | Card on File | Card details stored by the merchant (tokenized in India) | One-click checkout |
| **DCC** | Dynamic Currency Conversion | The merchant or ATM offers to charge in the cardholder's home currency | Euronet is a big DCC provider; no steering allowed |
| **ECI** | Electronic Commerce Indicator | Shows the 3DS result: fully authenticated, attempted, not authenticated | Decides liability shift |
| **MCC** | Merchant Category Code | 4-digit business type (DE 18) | 6011 ATM, 5411 grocery, 5542 fuel, 7011 hotel |
| **MDR** | Merchant Discount Rate | The fee the merchant pays its acquirer per transaction | Merchant settlement = sales − MDR |
| **MOTO** | Mail Order / Telephone Order | Card-not-present transaction taken by phone or mail | DE 25 = 08 in the 1987 spec |
| **MPG ID** | Merchant Payment Gateway Identifier | Identifies the payment gateway in Mastercard DE 48 SE 37 | Required when a gateway is involved |
| **POI** | Point of Interaction | Where the card meets the acceptance device | Rules written for "POI terminals" |

## 9. Rules, disputes and general

| Term | Full form | What it is | Use case |
|---|---|---|---|
| **CB** | Chargeback | The issuer reverses a cleared transaction through the network | Reason code 4808 (authorization-related) |
| **KYC** | Know Your Customer | Identity checks when opening an account or issuing a card | Prepaid card limits depend on KYC level |
| **MDS** | Mastercard Debit Switch | Mastercard's single-message network for debit and ATM | Mastercard ATM transactions |
| **SLA** | Service Level Agreement | Agreed performance targets | ATM uptime, response time |
| **TLID** | Transaction Link ID | Mastercard ID (DE 105 SE 001, from Oct 2025) linking all messages of one transaction | Matching auth, incremental, reversal and clearing |
| **TPR** | Transaction Processing Rules | Mastercard's rulebook for authorization, clearing, POS, ATM, e-commerce | Source for note 08 |
| **Trace ID** | Mastercard Trace ID | DE 48 SE 63 reference used to link reversals, incrementals and India refunds to the original | India domestic refunds must carry it |
| **UAT / SIT** | User Acceptance Testing / System Integration Testing | Test phases before go-live | Network certification with NFS or Visa happens in SIT/UAT |
