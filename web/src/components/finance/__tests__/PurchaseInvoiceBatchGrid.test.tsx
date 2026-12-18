import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { NextIntlClientProvider } from "next-intl";
import en from "../../../../messages/en.json";
import ar from "../../../../messages/ar.json";

/**
 * Batch purchase invoices: the header vendor fills every row, each row keeps its
 * own vendor, the vendor's default expense account prefills a row's account,
 * Validate shows every row's problems under its row, and Post all reports the
 * invoices it wrote.
 */

vi.mock("@/i18n/routing", () => ({
    Link: ({ href, children, ...rest }: { href: string; children: React.ReactNode }) => (
        <a href={href} {...rest}>
            {children}
        </a>
    ),
}));

const batch = vi.hoisted(() => ({ validate: vi.fn(), post: vi.fn(), defaults: vi.fn() }));
vi.mock("@/lib/api/purchaseInvoiceBatch", async orig => {
    const m = await orig<typeof import("@/lib/api/purchaseInvoiceBatch")>();
    return {
        ...m,
        purchaseInvoiceBatchApi: { validate: batch.validate, post: batch.post },
        defaultExpenseFor: batch.defaults,
    };
});

const upload = vi.hoisted(() => vi.fn());
vi.mock("@/lib/api/vouchers", async orig => {
    const m = await orig<typeof import("@/lib/api/vouchers")>();
    return { ...m, voucherApi: { ...m.voucherApi, attachments: { ...m.voucherApi.attachments, upload } } };
});

import PurchaseInvoiceBatchGrid from "../PurchaseInvoiceBatchGrid";

const VENDORS = [
    { id: "ven-1", nameEn: "Test Vendor One", nameAr: null, active: true, trn: "100000000000003" },
    { id: "ven-2", nameEn: "Test Vendor Two", nameAr: null, active: true, trn: null },
];
const PROPERTIES = [{ id: "prop-a", nameEn: "Tower A" }, { id: "prop-b", nameEn: "Tower B" }];
const ACCOUNTS = [
    { id: "acc-a", code: "D-01-01", name: "Cleaning - Tower A", nameEn: null, nameAr: null, alias: null,
        accountType: "EXPENSE", accountSubType: null, parentId: null, propertyId: "prop-a", system: false,
        group: false, active: true, displayOrder: 0, description: null },
];

function json(body: unknown, status = 200) {
    return Promise.resolve(new Response(JSON.stringify(body), { status, headers: { "Content-Type": "application/json" } }));
}

beforeEach(() => {
    vi.clearAllMocks();
    global.fetch = vi.fn((input: RequestInfo | URL) => {
        const url = String(input);
        if (url.startsWith("/api/proxy/v1/vendors")) return json(VENDORS);
        if (url.startsWith("/api/proxy/v1/properties")) return json(PROPERTIES);
        if (url.startsWith("/api/proxy/v1/finance/accounts/pickable")) return json(ACCOUNTS);
        return json({}, 404);
    }) as typeof fetch;
    batch.defaults.mockResolvedValue({});
});
afterEach(cleanup);

function renderGrid(messages: typeof en = en, locale = "en") {
    return render(
        <NextIntlClientProvider locale={locale} messages={messages}>
            <PurchaseInvoiceBatchGrid />
        </NextIntlClientProvider>,
    );
}

async function ready() {
    renderGrid();
    await screen.findAllByRole("option", { name: "Test Vendor One", hidden: true });
}

describe("batch purchase invoices", () => {
    it("fills every row's vendor from the header, and each row can change its own", async () => {
        await ready();
        fireEvent.click(screen.getByTestId("batch-add-row"));
        fireEvent.click(screen.getByTestId("batch-add-row"));
        fireEvent.change(screen.getByTestId("batch-header-vendor"), { target: { value: "ven-1" } });
        for (const i of [0, 1, 2]) expect(screen.getByTestId(`batch-vendor-${i}`)).toHaveValue("ven-1");

        fireEvent.change(screen.getByTestId("batch-vendor-2"), { target: { value: "ven-2" } });
        expect(screen.getByTestId("batch-vendor-2")).toHaveValue("ven-2");
        expect(screen.getByTestId("batch-vendor-0")).toHaveValue("ven-1");
    });

    it("prefills a row's account from its vendor's default for the row's property", async () => {
        batch.defaults.mockImplementation((_vendor: string, targets: { key: string }[]) =>
            Promise.resolve(Object.fromEntries(targets.map(t => [t.key, "acc-a"]))));
        batch.validate.mockResolvedValue({ valid: true, errors: [], posted: [] });
        await ready();
        fireEvent.change(screen.getByTestId("batch-property-0"), { target: { value: "prop-a" } });
        fireEvent.change(screen.getByTestId("batch-vendor-0"), { target: { value: "ven-1" } });
        await waitFor(() => expect(batch.defaults).toHaveBeenLastCalledWith("ven-1",
            [expect.objectContaining({ propertyId: "prop-a", common: false })]));
        await waitFor(() => expect(screen.getByTestId("batch-account-0").querySelector("input"))
            .toHaveValue("D-01-01 — Cleaning - Tower A"));

        fireEvent.click(screen.getByTestId("batch-validate"));
        await waitFor(() => expect(batch.validate).toHaveBeenCalled());
        const [rows] = batch.validate.mock.calls[0];
        expect(rows[0]).toMatchObject({ vendorId: "ven-1", propertyId: "prop-a", accountId: "acc-a" });
        expect(await screen.findByTestId("batch-status")).toHaveTextContent("The invoice is ready to post.");
    });

    it("shows every row's problems under its row, in the user's words", async () => {
        batch.validate.mockResolvedValue({
            valid: false,
            posted: [],
            errors: [
                { row: 1, field: "invoiceNumber", code: "purchaseBatch.duplicateInBatch", message: "x",
                    args: { invoice: "INV-1", vendor: "Test Vendor One", row: 1 } },
                { row: 1, field: "glDate", code: "purchaseBatch.periodLocked", message: "x",
                    args: { date: "20/08/2026", locked: "31/08/2026" } },
                { row: 0, field: null, code: null, message: "Input VAT needs the supplier's TRN", args: null },
            ],
        });
        await ready();
        fireEvent.click(screen.getByTestId("batch-add-row"));
        fireEvent.click(screen.getByTestId("batch-validate"));

        const second = await screen.findByTestId("batch-row-errors-1");
        expect(second).toHaveTextContent("Invoice INV-1 from Test Vendor One is already on row 1 of this batch.");
        expect(second).toHaveTextContent("The books are locked through 31/08/2026");
        expect(screen.getByTestId("batch-row-errors-0")).toHaveTextContent("Input VAT needs the supplier's TRN");
        expect(screen.getByTestId("batch-invoice-1")).toHaveAttribute("aria-invalid", "true");
        expect(screen.getByTestId("batch-status")).toHaveTextContent("3 problems to fix");
    });

    it("duplicates a row without its invoice number and totals the grid", async () => {
        await ready();
        fireEvent.change(screen.getByTestId("batch-invoice-0"), { target: { value: "INV-1" } });
        fireEvent.change(screen.getByTestId("batch-net-0"), { target: { value: "1000" } });
        fireEvent.change(screen.getByTestId("batch-vat-rate-0"), { target: { value: "5" } });
        fireEvent.click(screen.getByTestId("batch-duplicate-0"));
        expect(screen.getByTestId("batch-invoice-1")).toHaveValue("");
        expect(screen.getByTestId("batch-net-1")).toHaveValue("1000");
        expect(screen.getByTestId("batch-total-net")).toHaveTextContent("2,000.00");
        expect(screen.getByTestId("batch-total-vat")).toHaveTextContent("100.00");
        expect(screen.getByTestId("batch-total-gross")).toHaveTextContent("2,100.00");

        fireEvent.click(screen.getByTestId("batch-remove-1"));
        expect(screen.queryByTestId("batch-row-1")).toBeNull();
        expect(screen.getByTestId("batch-total-gross")).toHaveTextContent("1,050.00");
    });

    it("sends a Common row's properties and lists the invoices Post all wrote, uploading each row's file", async () => {
        batch.post.mockResolvedValue({
            valid: true, errors: [],
            posted: [{ row: 0, voucherId: "v-1", voucherNumber: "PISR-26/1", gross: 315 }],
        });
        upload.mockResolvedValue({});
        await ready();
        fireEvent.change(screen.getByTestId("batch-property-0"), { target: { value: "__common__" } });
        const common = screen.getByTestId("batch-common-0");
        fireEvent.click(common.querySelectorAll("input")[0]);
        fireEvent.click(common.querySelectorAll("input")[1]);
        const file = new File(["%PDF"], "bill.pdf", { type: "application/pdf" });
        fireEvent.change(screen.getByTestId("batch-file-0"), { target: { files: [file] } });

        fireEvent.click(screen.getByTestId("batch-post"));
        expect(await screen.findByTestId("batch-posted")).toHaveTextContent("1 purchase invoice posted");
        expect(screen.getByTestId("batch-posted")).toHaveTextContent("PISR-26/1");
        const [rows] = batch.post.mock.calls[0];
        expect(rows[0]).toMatchObject({ propertyId: null, commonPropertyIds: ["prop-a", "prop-b"] });
        expect(upload).toHaveBeenCalledWith("v-1", "bill.pdf", file);
    });

    it("renders in Arabic", async () => {
        renderGrid(ar as typeof en, "ar");
        expect(await screen.findByTestId("batch-validate")).toHaveTextContent(ar.PurchaseBatch.validate);
        expect(screen.getByTestId("batch-add-row")).toHaveTextContent(ar.PurchaseBatch.addRow);
    });
});
