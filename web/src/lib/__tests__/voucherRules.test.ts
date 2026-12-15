import { describe, expect, it } from "vitest";
import type { Account } from "@/lib/api/ledger";
import {
    ALLOWED_VAT_RATES,
    ATTACHMENT_ACCEPT,
    ATTACHMENT_MAX_BYTES,
    attachmentRefusal,
    canAmendVoucher,
    canEditVoucher,
    canManageAttachments,
    canVoidVoucher,
    commonShares,
    draftRefusal,
    isDateLocked,
    isLineAccountAllowed,
    isPaymentAccountAllowed,
    lineAccountTypes,
} from "@/lib/voucherRules";
import { hasPermission } from "@/lib/rbac";

/**
 * One test per server rule, because the discipline this file exists for is
 * "the UI never offers what the server always refuses" — plans 2 and 3 found
 * seventeen screens that did. Each block names the Java it mirrors.
 */

function account(over: Partial<Account> = {}): Account {
    return {
        id: "a1",
        code: "510100",
        name: "Maintenance",
        nameEn: "Maintenance",
        nameAr: null,
        alias: null,
        accountType: "EXPENSE",
        accountSubType: "DIRECT_EXPENSE",
        parentId: null,
        propertyId: null,
        system: false,
        group: false,
        active: true,
        displayOrder: 0,
        description: null,
        ...over,
    };
}

describe("role gate", () => {
    // VoucherController.java:55 — @PreAuthorize("hasAnyRole('SUPER_ADMIN','TENANT_ADMIN','ACCOUNTANT')")
    it("admits exactly the three roles the controller admits", () => {
        for (const role of ["SUPER_ADMIN", "TENANT_ADMIN", "ACCOUNTANT"] as const) {
            expect(hasPermission(role, "canManageVouchers")).toBe(true);
        }
        for (const role of ["PROPERTY_MANAGER", "TENANT_USER", "RENTER", "SECURITY_GUARD"] as const) {
            expect(hasPermission(role, "canManageVouchers")).toBe(false);
        }
    });
});

describe("line accounts", () => {
    // VoucherService.validate :404-409 and requirePostable :301-305
    it("allows only an active EXPENSE or ASSET leaf on a purchase-invoice line", () => {
        expect(isLineAccountAllowed("PISR", account({ accountType: "EXPENSE" }))).toBe(true);
        expect(isLineAccountAllowed("PISR", account({ accountType: "ASSET" }))).toBe(true);
        expect(isLineAccountAllowed("PISR", account({ accountType: "INCOME" }))).toBe(false);
        expect(isLineAccountAllowed("PISR", account({ accountType: "LIABILITY" }))).toBe(false);
        expect(isLineAccountAllowed("PISR", account({ group: true }))).toBe(false);
        expect(isLineAccountAllowed("PISR", account({ active: false }))).toBe(false);
    });

    // VoucherService.java:324-325 — "A BPV line may be any leaf".
    it("allows any active leaf on a payment-voucher line", () => {
        expect(isLineAccountAllowed("BPV", account({ accountType: "LIABILITY" }))).toBe(true);
        expect(isLineAccountAllowed("BPV", account({ group: true }))).toBe(false);
        expect(isLineAccountAllowed("BPV", account({ active: false }))).toBe(false);
    });

    it("reports the account types a line picker may offer", () => {
        expect(lineAccountTypes("PISR")).toEqual(["EXPENSE", "ASSET"]);
        expect(lineAccountTypes("BPV")).toBeUndefined();
    });
});

describe("payment account", () => {
    // ChequeService.isSettlementAccount (ChequeService.java:1437-1441)
    it("accepts only an active ASSET bank or cash leaf", () => {
        expect(isPaymentAccountAllowed(account({ accountType: "ASSET", accountSubType: "BANK" }))).toBe(true);
        expect(isPaymentAccountAllowed(account({ accountType: "ASSET", accountSubType: "CASH" }))).toBe(true);
        expect(isPaymentAccountAllowed(account({ accountType: "ASSET", accountSubType: "RECEIVABLE" }))).toBe(false);
        expect(isPaymentAccountAllowed(account({ accountType: "EXPENSE", accountSubType: "BANK" }))).toBe(false);
        expect(isPaymentAccountAllowed(account({ accountType: "ASSET", accountSubType: "BANK", group: true }))).toBe(false);
        expect(isPaymentAccountAllowed(account({ accountType: "ASSET", accountSubType: "BANK", active: false }))).toBe(false);
        expect(isPaymentAccountAllowed(null)).toBe(false);
    });
});

describe("VAT rates", () => {
    // VoucherService.ALLOWED_VAT_RATES :56-57 and BPV_VAT_REFUSAL :64-65
    it("offers only 0 and 5", () => {
        expect(ALLOWED_VAT_RATES).toEqual([0, 5]);
    });
});

describe("draftRefusal", () => {
    const expenseLine = { accountId: "a1", amount: 100, vatRate: 5 };

    it("passes a complete purchase invoice", () => {
        expect(
            draftRefusal({ type: "PISR", vendorId: "v1", paymentAccountId: null, lines: [expenseLine] }),
        ).toBeNull();
    });

    // VoucherService.validate :371-379
    it("refuses a purchase invoice with no vendor", () => {
        expect(
            draftRefusal({ type: "PISR", vendorId: "", paymentAccountId: null, lines: [expenseLine] })?.key,
        ).toBe("vendorRequired");
    });

    // VoucherService.validate :380-383
    it("refuses a payment voucher with no payment account", () => {
        expect(
            draftRefusal({ type: "BPV", vendorId: "", paymentAccountId: null, lines: [{ ...expenseLine, vatRate: 0 }] })?.key,
        ).toBe("paymentAccountRequired");
    });

    // VoucherLineInputDTO's @NotNull @Positive amount, and validate :398-400
    it("refuses a line with no account or a non-positive amount", () => {
        expect(
            draftRefusal({ type: "PISR", vendorId: "v1", paymentAccountId: null, lines: [{ accountId: "", amount: 100, vatRate: 5 }] })?.key,
        ).toBe("lineAccountRequired");
        expect(
            draftRefusal({ type: "PISR", vendorId: "v1", paymentAccountId: null, lines: [{ accountId: "a1", amount: 0, vatRate: 5 }] })?.key,
        ).toBe("lineAmountRequired");
    });

    // VoucherInputDTO's @NotEmpty lines
    it("refuses a voucher with no lines", () => {
        expect(draftRefusal({ type: "PISR", vendorId: "v1", paymentAccountId: null, lines: [] })?.key).toBe("noLines");
    });

    // VoucherService.BPV_VAT_REFUSAL — mirrored so the BPV form can never send one.
    it("refuses VAT on a payment-voucher line", () => {
        expect(
            draftRefusal({ type: "BPV", vendorId: "", paymentAccountId: "p1", lines: [{ accountId: "a1", amount: 100, vatRate: 5 }] })?.key,
        ).toBe("bpvNoVat");
    });

    /**
     * Landing in the backend shortly: a BPV line on a vendor's payable account
     * must be this voucher's OWN vendor's payable, and a BPV that settles a
     * payable needs a vendor. Mirrored ahead of the server so the form cannot
     * build the document that is about to be refused.
     */
    /** VoucherService.requirePayableLinesMatchTheVendor compares on the ACCOUNT. */
    it("lets either of two vendors sharing one payable account settle through it", () => {
        const payableAccountIds = ["pay-shared"];
        for (const vendorId of ["v1", "v2"]) {
            expect(
                draftRefusal({
                    type: "BPV", vendorId, paymentAccountId: "p1",
                    lines: [{ accountId: "pay-shared", amount: 100, vatRate: 0 }],
                    payableAccountIds, vendorPayableAccountId: "pay-shared",
                }),
            ).toBeNull();
        }
    });

    it("refuses another vendor's payable on a payment-voucher line", () => {
        const payableAccountIds = ["pay-v1", "pay-v2"];
        expect(
            draftRefusal({
                type: "BPV", vendorId: "v1", paymentAccountId: "p1",
                lines: [{ accountId: "pay-v2", amount: 100, vatRate: 0 }],
                payableAccountIds, vendorPayableAccountId: "pay-v1",
            })?.key,
        ).toBe("otherVendorPayable");
        expect(
            draftRefusal({
                type: "BPV", vendorId: "", paymentAccountId: "p1",
                lines: [{ accountId: "pay-v1", amount: 100, vatRate: 0 }],
                payableAccountIds, vendorPayableAccountId: null,
            })?.key,
        ).toBe("payableNeedsVendor");
        expect(
            draftRefusal({
                type: "BPV", vendorId: "v1", paymentAccountId: "p1",
                lines: [{ accountId: "pay-v1", amount: 100, vatRate: 0 }],
                payableAccountIds, vendorPayableAccountId: "pay-v1",
            }),
        ).toBeNull();
    });

    /**
     * The Java scopes it to BPV twice over: `validate` guards the call with
     * `if (in.docType() == VoucherType.BPV)` and `requirePostable` calls it only
     * from the BPV arm of its switch. A PISR line can never structurally hold a
     * payable today (the picker is EXPENSE/ASSET, payables are LIABILITY), but
     * that is an invariant in a different file — this function states its own.
     */
    it("leaves a purchase invoice alone, whatever its lines sit on", () => {
        const payableAccountIds = ["pay-v1", "pay-v2"];
        expect(
            draftRefusal({
                type: "PISR", vendorId: "v1", paymentAccountId: null,
                lines: [{ accountId: "pay-v2", amount: 100, vatRate: 5 }],
                payableAccountIds, vendorPayableAccountId: "pay-v1",
            }),
        ).toBeNull();
        expect(
            draftRefusal({
                type: "PISR", vendorId: "v2", paymentAccountId: null,
                lines: [{ accountId: "pay-v1", amount: 100, vatRate: 5 }],
                payableAccountIds, vendorPayableAccountId: "pay-v2",
            }),
        ).toBeNull();
    });

    /**
     * Second layer, behind the picker filters: a line loaded from a saved
     * voucher whose account was reclassified or deactivated afterwards. The
     * picker never offered it — it was already on the row — so only this check
     * stands between the accountant and a 400 on submit.
     * VoucherService.validate:404-409 / requireLeaf:422-433.
     */
    it("refuses a line account that is no longer one the server accepts", () => {
        const good = account({ id: "a1", accountType: "EXPENSE" });
        const reclassified = account({ id: "a1", accountType: "INCOME" });
        const deactivated = account({ id: "a1", active: false });
        const grouped = account({ id: "a1", group: true });

        const shape = (a: Account) => ({
            type: "PISR" as const, vendorId: "v1", paymentAccountId: null,
            lines: [{ accountId: "a1", amount: 100, vatRate: 5 }],
            accounts: { a1: a },
            headerPropertyId: "prop-1",
        });

        expect(draftRefusal(shape(good))).toBeNull();
        expect(draftRefusal(shape(reclassified))?.key).toBe("lineAccountNotAllowed");
        expect(draftRefusal(shape(deactivated))?.key).toBe("lineAccountNotAllowed");
        expect(draftRefusal(shape(grouped))?.key).toBe("lineAccountNotAllowed");
        // And it names the line, because an invoice has more than one.
        expect(draftRefusal(shape(reclassified))?.line).toBe(1);
    });

    it("refuses a payment account that is no longer a bank or cash leaf", () => {
        const shape = (a: Account) => ({
            type: "BPV" as const, vendorId: "", paymentAccountId: "p1",
            lines: [{ accountId: "a1", amount: 100, vatRate: 0 }],
            accounts: { p1: a, a1: account({ id: "a1" }) },
            headerPropertyId: "prop-1",
        });
        expect(draftRefusal(shape(account({ id: "p1", accountType: "ASSET", accountSubType: "BANK" })))).toBeNull();
        expect(
            draftRefusal(shape(account({ id: "p1", accountType: "ASSET", accountSubType: "RECEIVABLE" })))?.key,
        ).toBe("paymentAccountNotAllowed");
        expect(
            draftRefusal(shape(account({ id: "p1", accountType: "ASSET", accountSubType: "BANK", active: false })))?.key,
        ).toBe("paymentAccountNotAllowed");
    });

    /** No chart loaded is not a refusal — the server still has the last word. */
    it("does not block when the chart has not loaded", () => {
        expect(
            draftRefusal({
                type: "PISR", vendorId: "v1", paymentAccountId: null,
                lines: [{ accountId: "a1", amount: 100, vatRate: 5 }],
            }),
        ).toBeNull();
    });

    it("names the line on every line-scoped refusal", () => {
        const r = draftRefusal({
            type: "PISR", vendorId: "v1", paymentAccountId: null,
            lines: [
                { accountId: "a1", amount: 100, vatRate: 5 },
                { accountId: "a2", amount: 0, vatRate: 5 },
            ],
        });
        expect(r?.key).toBe("lineAmountRequired");
        expect(r?.line).toBe(2);
    });
});

/**
 * `VoucherService.LINE_PROPERTY_REFUSAL` (finance-ops spec §1, S12/O8): an income
 * or expense line names a property — its own, the header's, or its leaf's — or is
 * marked Shared / head office.
 */
describe("line property", () => {
    const shape = (line: { propertyId?: string | null; shared?: boolean }, over: Partial<Account> = {}, header: string | null = null) => ({
        type: "PISR" as const, vendorId: "v1", paymentAccountId: null,
        lines: [{ accountId: "a1", amount: 100, vatRate: 5, ...line }],
        accounts: { a1: account({ id: "a1", ...over }) },
        headerPropertyId: header,
    });

    it("refuses an expense line with no property anywhere and not marked shared", () => {
        expect(draftRefusal(shape({}))).toEqual({ key: "linePropertyRequired", line: 1 });
    });

    it("accepts the line's own property, the header's, a property-bound leaf, or Shared", () => {
        expect(draftRefusal(shape({ propertyId: "p1" }))).toBeNull();
        expect(draftRefusal(shape({}, {}, "p1"))).toBeNull();
        expect(draftRefusal(shape({}, { propertyId: "p1" }))).toBeNull();
        expect(draftRefusal(shape({ shared: true }))).toBeNull();
    });

    it("leaves balance-sheet lines alone", () => {
        expect(draftRefusal(shape({}, { accountType: "ASSET", accountSubType: "FIXED_ASSET" }))).toBeNull();
    });
});

/**
 * AP item 2, `VoucherService.commonShares` / `requireCommonLine`: a "Common"
 * purchase invoice line spreads its net amount over two or more properties, in
 * equal shares or by typed amounts; the last property absorbs the rounding.
 */
describe("Common lines", () => {
    const two = [{ propertyId: "p1", amount: null }, { propertyId: "p2", amount: null }];

    it("splits equally to the fil, the last property taking the remainder", () => {
        expect(commonShares(1000, "EQUAL", [...two, { propertyId: "p3", amount: null }]))
            .toEqual({ ok: true, shares: [333.33, 333.33, 333.34] });
        expect(commonShares(0.05, "EQUAL", two)).toEqual({ ok: true, shares: [0.02, 0.03] });
        // Too small to give every property a fil.
        expect(commonShares(0.01, "EQUAL", two)).toEqual({ ok: false, key: "commonSharesSum" });
    });

    it("splits by typed amounts, the last taking what is left, or checks a typed last", () => {
        expect(commonShares(1000, "AMOUNT", [{ propertyId: "p1", amount: 600 }, { propertyId: "p2", amount: null }]))
            .toEqual({ ok: true, shares: [600, 400] });
        expect(commonShares(1000, "AMOUNT", [{ propertyId: "p1", amount: 600 }, { propertyId: "p2", amount: 400 }]))
            .toEqual({ ok: true, shares: [600, 400] });
        expect(commonShares(1000, "AMOUNT", [{ propertyId: "p1", amount: 600 }, { propertyId: "p2", amount: 300 }]))
            .toEqual({ ok: false, key: "commonSharesSum" });
        expect(commonShares(1000, "AMOUNT", [{ propertyId: "p1", amount: 1000 }, { propertyId: "p2", amount: null }]))
            .toEqual({ ok: false, key: "commonSharesSum" });
        expect(commonShares(1000, "AMOUNT", [{ propertyId: "p1", amount: null }, { propertyId: "p2", amount: null }]))
            .toEqual({ ok: false, key: "commonShareAmount" });
    });

    it("needs two distinct, chosen properties", () => {
        expect(commonShares(100, "EQUAL", [two[0]])).toEqual({ ok: false, key: "commonNeedsTwoProperties" });
        expect(commonShares(100, "EQUAL", [two[0], { propertyId: "", amount: null }]))
            .toEqual({ ok: false, key: "commonPropertyRequired" });
        expect(commonShares(100, "EQUAL", [two[0], two[0]])).toEqual({ ok: false, key: "commonPropertyTwice" });
    });

    const shape = (line: object, over: Partial<Account> = {}) => ({
        type: "PISR" as const, vendorId: "v1", paymentAccountId: null,
        lines: [{ accountId: "a1", amount: 100, vatRate: 5, ...line }],
        accounts: { a1: account({ id: "a1", ...over }) },
        headerPropertyId: null,
    });

    it("counts as naming a property, and refuses a split that does not work out on its line", () => {
        expect(draftRefusal(shape({ splitMode: "EQUAL", splits: two }))).toBeNull();
        expect(draftRefusal(shape({ splitMode: "EQUAL", splits: [two[0]] })))
            .toEqual({ key: "commonNeedsTwoProperties", line: 1 });
    });

    it("refuses an account bound to one property", () => {
        expect(draftRefusal(shape({ splitMode: "EQUAL", splits: two }, { propertyId: "p1" })))
            .toEqual({ key: "commonAccountPropertyBound", line: 1 });
    });
});

describe("status", () => {
    // VoucherService.requireDraft :353-359
    it("lets only a DRAFT be edited or deleted", () => {
        expect(canEditVoucher("DRAFT")).toBe(true);
        expect(canEditVoucher("POSTED")).toBe(false);
        expect(canEditVoucher("REVERSED")).toBe(false);
    });

    // VoucherService.amend :220-223
    it("lets only a POSTED voucher be amended", () => {
        expect(canAmendVoucher("POSTED")).toBe(true);
        expect(canAmendVoucher("DRAFT")).toBe(false);
        expect(canAmendVoucher("REVERSED")).toBe(false);
    });

    // POST /finance/vouchers/{id}/void (F14-42)
    it("lets only a POSTED voucher be voided", () => {
        expect(canVoidVoucher("POSTED")).toBe(true);
        expect(canVoidVoucher("DRAFT")).toBe(false);
        expect(canVoidVoucher("REVERSED")).toBe(false);
        expect(canVoidVoucher("VOID")).toBe(false);
    });

    // VoucherAttachmentService.requireMutable :134-140
    it("freezes attachments once the voucher is REVERSED", () => {
        expect(canManageAttachments("DRAFT")).toBe(true);
        expect(canManageAttachments("POSTED")).toBe(true);
        expect(canManageAttachments("REVERSED")).toBe(false);
    });
});

describe("period lock", () => {
    // TenantFiscalSettingsService.assertOpen :53-59 — refuses a date NOT AFTER the lock.
    it("treats the lock date itself as locked", () => {
        expect(isDateLocked("2026-08-31", "2026-08-31")).toBe(true);
        expect(isDateLocked("2026-08-30", "2026-08-31")).toBe(true);
        expect(isDateLocked("2026-09-01", "2026-08-31")).toBe(false);
        expect(isDateLocked("2026-09-01", null)).toBe(false);
    });
});

describe("attachments", () => {
    // VoucherAttachmentService :49-52, :73-83
    it("refuses an oversized file and an unlisted type before uploading it", () => {
        // The security ruling landing in the backend: 10MB, and only the three
        // types a file signature can be checked for. HEIC and WEBP are out.
        expect(ATTACHMENT_MAX_BYTES).toBe(10 * 1024 * 1024);
        expect(ATTACHMENT_ACCEPT).toBe("application/pdf,image/png,image/jpeg");
        expect(ATTACHMENT_ACCEPT).not.toContain("heic");
        expect(ATTACHMENT_ACCEPT).not.toContain("webp");
        expect(ATTACHMENT_ACCEPT).not.toContain("video/mp4");

        const big = new File([""], "scan.pdf", { type: "application/pdf" });
        Object.defineProperty(big, "size", { value: ATTACHMENT_MAX_BYTES + 1 });
        expect(attachmentRefusal(big, 0)).toBe("attachmentTooBig");

        for (const [name, type] of [["clip.mp4", "video/mp4"], ["photo.heic", "image/heic"], ["shot.webp", "image/webp"]]) {
            expect(attachmentRefusal(new File(["x"], name, { type }), 0)).toBe("attachmentWrongType");
        }
        for (const type of ["application/pdf", "image/png", "image/jpeg"]) {
            expect(attachmentRefusal(new File(["x"], "f", { type }), 0)).toBeNull();
        }

        const ok = new File(["x"], "scan.pdf", { type: "application/pdf" });
        expect(attachmentRefusal(ok, 0)).toBeNull();
        expect(attachmentRefusal(ok, 10)).toBe("attachmentTooMany");
    });
});
