# Demo flows (plan Batch A, A2-A8): break testing, 1 Dec 2026

**Where:** local recording stack (web :3004, backend :8084), built from main `8cdc7b5`, organisation
Oasis Crest Properties (fictional seed) plus four fictional TEST- contracts added for the demos:
TEST-Khalid Rahman (A-201 and M-1502, two buildings; M-1502 deposit by transfer and first rent in cash),
TEST-Mariam Saeed (A-202, monthly cheques from June), TEST-Omar Haddad (M-803, quarterly, VAT on rent).
Role: Company Admin unless stated. Browser time zone Asia/Dubai.
Every step was done through the UI (Playwright); no API call bypassed a user flow.

Severity: **High** = wrong money or data loss; **Medium** = wrong or missing information a user relies on,
or a flow that silently does less than it says; **Low** = cosmetic, wording, minor inconsistency.

## Bugs

### 1. Replacement cheques lose the instalment's narration (Medium) - fixed in PR #500 (not merged)

- **Steps (register):** Collection > Cheque register > contract TEST-Mariam Saeed > Oct cheque 630205: Deposit, Bounce,
  then Replace with two cheques (4,000 + 2,000), Narration left blank. Log in to the tenant portal as the tenant > My Payments.
- **Steps (contract tab):** contract A-202 > Cheques tab > a deposited cheque: Withdraw; then Replace with a new
  number and type "Rent - month 6 (replacement)" in the dialog's **Narration** field.
- **Expected:** the replacement is named like the instalment it replaces ("Rent - month 5"), or what was typed.
- **Actual:** the portal lists "Cheque 14" / "Cheque 15"; the contract grid shows "—" in Narration. The contract-tab
  dialog's Narration text only reaches the history note, never the new cheque.
- **Fix:** PR #500: a blank narration on a replacement keeps the replaced cheque's; the Narration field names the new cheque.
- **Visible in demo video 05** (row 14 Narration "—"), so that video is held back until #500 is on main.

### 2. General Ledger: ticking properties one at a time drops picked accounts for good (Medium, owner decision)

- **Steps:** General Ledger > search "advance rent" > Select all matches (2 accounts, one per building) > Property:
  tick Marina Heights (1 account left) > tick Residence Tower too (reads "All properties").
- **Expected:** with every property ticked, both accounts are picked again (or the user is warned before an account is dropped).
- **Actual:** the Residence Tower account stays dropped; ticking Residence Tower alone then leaves 0 accounts. Nothing on
  screen says an account was removed.
- **Note:** pruning accounts of unticked properties is intentional (#104). Keep, restore, or warn is an owner call. The demo
  avoids it by ticking the properties before picking accounts.

### 3. Tenant portal does not show a bounced cheque's unreplaced residual (Medium, owner decision)

- **Steps:** bounce a 7,000 cheque, replace it with 4,000 + 2,000 (the dialog says "residual 1,000.00 stays in rent
  receivable"), open the tenant portal as that tenant.
- **Expected:** the tenant sees the 1,000 they still owe (in Due now, or as its own line).
- **Actual:** Due now lists only the cheques due (Nov + Dec, 14,000); the 1,000 residual appears nowhere on the portal.

### 4. Server messages show ISO dates and say "lease" (Low)

- Terminate with a date before the contract start: "The termination date 2025-12-15 is outside the **lease** term
  (2026-07-01 – 2027-06-30)."
- Settlement dated before the termination date, then Finalize: "The settlement date 2026-11-01 is before the **lease**
  was terminated (2026-11-15)."
- **Expected:** dd/mm/yyyy and "contract", like the rest of the English UI (the terminology rule covers UI strings;
  these come from the backend). The General Ledger period header also shows ISO dates (2025-12-02 to 2026-12-01).

### 5. Settlement draft saves with a date before the termination date (Low)

- **Steps:** terminate on 15/11/2026; on the settlement set the date to 01/11/2026; Save draft.
- **Actual:** the draft saves; only the hint under the field says "On or after the termination date". Finalize is then
  refused by the server (the message in item 4), so no wrong posting - but the error comes late.

### 6. Settlement figures after the deposit is applied and refunded (Low)

- With "Apply the deposit against the balance" ticked, the line reads "Security deposit applied **- 6,000.00**" in green
  while Refund to tenant goes **up** by 6,000 (7,180.82 to 13,180.82). The sign reads backwards.
- After Finalize and paying the 13,180.82 refund (Pay refund > payment voucher > Post), the tiles still show
  **Deposits held 6,000.00** and Receivable balance -7,680.82, though Refund outstanding is 0.00.
- The refund payment voucher's narration says "Deposit refund - ..." for an amount that is mostly rent.

### 7. Cash and transfer rows counted as cheques (Low)

- Post a draft whose rows are transfer + cash + 3 PDCs: the dry run says "5 post-dated cheque entries" and the contract
  header "Pending cheques: 5"; the contract header "Number of cheques" says 3.
- The tenant ledger puts the mode in the cheque columns for non-cheque rows: Cheque No "TT" / "CASH", Payee Bank
  "TRANSFER" / "CASH" (both languages).

### 8. Contract number blank on documents (Low, owner decision)

- The contract PDF shows "Contract No. —"; the contract receipt and the settlement statement use a short id instead.
  No seeded or demo contract has a contract number; is it meant to be generated at posting?

### 9. Smaller items (Low)

- Contract receipt: cash and transfer rows show the due date, not the date the money was received.
- Settlement "Received 37,500" includes the deposit; the receivable balance next to it does not.
- Terminate preview: "Earned 25,150.68" against "recognised so far 25,150.69" (0.01 rounding).
- Record settlement payment dialog has no dialog role (screen readers do not announce it).
- Settlement page requests GET /settlement and gets a 404 before a draft exists (console noise only).
- General Ledger, unit outside the ticked properties (shared link): "The unit is not in the chosen properties" with a
  **Retry** button that cannot help.
- Collections: switching between pills (Deposit / Cheque register) drops the contract filter.
- Arabic: the tab labels "(PACT)" and the account name "Cash Account" stay in Latin script (the account name is data).

## Break scenarios tried that behaved correctly

- **Deposit before the cheque date:** Deposit is disabled on the register row and on the contract tab for a Jan 2027
  cheque; a deposit batch dated in the future shows an error and disables Confirm.
- **Withdraw, then replace, then deposit the replacement** (contract tab): works; the replacement appears on To deposit
  and banks normally (recorded in video 05; held back for bug 1).
- **Replace before deposit for a different amount:** Confirm disabled; "must be replaced for exactly its amount (7,000.00)".
- **Bounce, then replace with two cheques totalling more** (4,000 + 4,000 for 7,000): Confirm disabled, "exceeds the
  bounced amount". **Less** (4,000 + 2,000): allowed, "residual 1,000.00 stays in rent receivable"; statuses Replaced /
  Registered / Registered.
- **Cancel a cheque carrying VAT** (640103, VAT 750): the dialog asks where the VAT goes; moved to 640104, whose VAT
  becomes 1,500; the cancelled row shows VAT 0.00; contract VAT total still 3,000.
- **Double-click on submit buttons:** deposit batch, bounce, bounced replace, terminate confirm, settlement finalize and
  voucher Post each sent one request; no duplicates.
- **Back-dated termination:** a date before the contract start is refused with a clear message; 15/11/2026 (before today)
  works.
- **Settlement dated in the future:** "after today" error shown.
- **Finalise, then try to cancel / replace a cheque:** the returned cheques have no actions; the grid says the rows no
  longer have to add up to the contract value.
- **Apply the deposit, then refund:** Pay refund opens a payment voucher for the whole 13,180.82 (Refunds payable),
  posting needs a bank account for a transfer, and after posting Refund outstanding is 0.00 and Pay refund disappears,
  so the deposit cannot be refunded twice.
- **Cash + transfer + cheques on the receipt and the contract PDF:** both list all five instruments with their modes
  (videos 02, 03).
- **One tenant with two contracts in the tenant ledger:** A-201 and M-1502 in two buildings in one statement; List of
  PDCs and the total (balance + PDCs) correct (video 07).
- **General Ledger, more than 100 matching accounts:** the seed has fewer than 100 accounts (the widest search matches 66),
  so the cap could not be reached; 61 picked accounts apply and load fine.
- **Tenant portal with nothing due** (Ahmed Hassan): "All caught up - no cheques due right now"; history in AED.
  **Overdue** (TEST-Mariam Saeed): Due now 14,000 with "25 days overdue" (5-day grace), upcoming list, no "$" anywhere.
- **Arabic:** every demo page (contract Cheques tab, register, To deposit, Returned, tenant ledger, General Ledger,
  terminate, settlement, tenant portal) renders right-to-left with Arabic labels; Latin text left is data (names,
  narrations, account names) apart from the items in bug 9.
