import { cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { NextIntlClientProvider } from "next-intl";
import en from "../../../../../../../messages/en.json";
import ar from "../../../../../../../messages/ar.json";

/**
 * B3 (end-to-end run on main, 2026-12-06): an .xlsx dropped on the Units tab's CSV
 * upload answered one "Unit number can be at most 50 characters" per row. The dialog
 * now refuses a non-.csv name before uploading, and shows the server's own refusal
 * (code `import.notCsv`) when a workbook arrives under a .csv name.
 */

vi.mock("next/navigation", () => ({
    useParams: () => ({ id: "p1" }),
    useRouter: () => ({ push: vi.fn(), refresh: vi.fn() }),
    usePathname: () => "/en/dashboard/properties/p1",
    useSearchParams: () => new URLSearchParams(),
}));
vi.mock("@/i18n/routing", () => ({
    Link: ({ href, children, ...rest }: { href: string; children: React.ReactNode }) => <a href={href} {...rest}>{children}</a>,
    useRouter: () => ({ push: vi.fn() }),
}));
vi.mock("next-auth/react", () => ({ useSession: () => ({ data: { user: { role: "TENANT_ADMIN", name: "U", tenantId: "t1" } } }) }));

import PropertyDetailPage from "../page";

const SERVER_NOT_CSV = {
    error: true,
    status: 400,
    code: "import.notCsv",
    message: "This file is not a CSV. Save the sheet as CSV (comma-separated), or use Properties → More → Import Portfolio for an Excel workbook.",
};

let uploads: number;
let approvals: number;
let bulkResponse: () => Response;
let approveResponse: () => Response;

/** Ruling 10 Dec 2026: the upload answers with a preview, and Approve imports it. */
const PREVIEW = {
    previewId: "pv-1", jobId: null, kind: "UNITS_CSV", status: "READY", fileName: "units.csv",
    createdAt: "2026-12-11T00:00:00Z", expiresAt: "2026-12-12T00:00:00Z", result: null,
    plan: {
        summary: { UNIT: { create: 1, reuse: 1, skip: 0, error: 0 } }, warningCount: 0, errorCount: 0, canApprove: true,
        errors: [], warnings: [],
        rows: [
            { sheet: "CSV", row: 2, kind: "UNIT", label: "Sample Vista / 101", action: "REUSE", reason: "Uses existing unit 101: its details are not changed",
              differences: [{ field: "ExpectedRent", sheetValue: "60,000.00", storedValue: "55,000.00" }], errors: [], warnings: [], target: "u0" },
            { sheet: "CSV", row: 3, kind: "UNIT", label: "Sample Vista / 102", action: "CREATE", reason: null, differences: [], errors: [], warnings: [], target: null },
        ],
    },
};

beforeEach(() => {
    uploads = 0;
    approvals = 0;
    bulkResponse = () => new Response(JSON.stringify(PREVIEW), { status: 200 });
    approveResponse = () => new Response(JSON.stringify({ unitsCreated: 1, unitsReused: 1, parkingCreated: 0, parkingAttached: 0, unitIds: ["u0", "u1"] }), { status: 200 });
    global.fetch = vi.fn(async (input: RequestInfo | URL) => {
        const url = String(input);
        if (url.endsWith("/v1/units/bulk/preview")) {
            uploads++;
            return bulkResponse();
        }
        if (url.endsWith("/v1/units/bulk/preview/pv-1/approve")) {
            approvals++;
            return approveResponse();
        }
        if (url.endsWith("/v1/units/bulk/preview/pv-1/cancel")) {
            return new Response(JSON.stringify({ ...PREVIEW, status: "CANCELLED" }), { status: 200 });
        }
        const body = url.endsWith("/v1/properties/p1")
            ? { id: "p1", nameEn: "Sample Vista", emirate: "DUBAI", type: "RESIDENTIAL" }
            : [];
        return new Response(JSON.stringify(body), { status: 200 });
    }) as unknown as typeof fetch;
});
afterEach(() => { cleanup(); vi.restoreAllMocks(); });

async function openUpload(messages: typeof en, locale = "en") {
    render(<NextIntlClientProvider locale={locale} messages={messages}><PropertyDetailPage /></NextIntlClientProvider>);
    fireEvent.click(await screen.findByRole("button", { name: messages.MasterData.tabUnits }));
    fireEvent.click(await screen.findByText(messages.MasterData.bulkUploadCsv));
    return (await screen.findByTestId("units-csv-file")) as HTMLInputElement;
}

function choose(input: HTMLInputElement, name: string) {
    const file = new File(["PK\u0003\u0004 not really a zip"], name);
    fireEvent.change(input, { target: { files: [file] } });
}

function submit(input: HTMLInputElement) {
    fireEvent.submit(input.closest("form")!);
}

describe("Units tab — a workbook on the CSV upload", () => {
    it("refuses an .xlsx by name before uploading, in English", async () => {
        const input = await openUpload(en);
        expect(input.accept).toContain(".csv");
        choose(input, "units.xlsx");
        expect(await screen.findByTestId("units-bulk-error")).toHaveTextContent(en.MasterData.unitCsvNotCsv);
        submit(input);
        await waitFor(() => expect(screen.getByTestId("units-bulk-error")).toHaveTextContent(en.MasterData.unitCsvNotCsv));
        expect(uploads).toBe(0);
        expect(screen.queryByText(/at most 50 characters/)).toBeNull();
    });

    it("refuses an .xls in Arabic", async () => {
        const input = await openUpload(ar as typeof en, "ar");
        choose(input, "UNITS.XLS");
        expect(await screen.findByTestId("units-bulk-error")).toHaveTextContent(ar.MasterData.unitCsvNotCsv);
        submit(input);
        expect(uploads).toBe(0);
    });

    it("shows the server's refusal when a workbook arrives named .csv", async () => {
        bulkResponse = () => new Response(JSON.stringify(SERVER_NOT_CSV), { status: 400 });
        const input = await openUpload(en);
        choose(input, "units.csv");
        expect(screen.queryByTestId("units-bulk-error")).toBeNull();
        submit(input);
        expect(await screen.findByTestId("units-bulk-error")).toHaveTextContent(SERVER_NOT_CSV.message);
        expect(uploads).toBe(1);
    });

    it("shows the server's refusal in Arabic by its code", async () => {
        bulkResponse = () => new Response(JSON.stringify(SERVER_NOT_CSV), { status: 400 });
        const input = await openUpload(ar as typeof en, "ar");
        choose(input, "units.csv");
        submit(input);
        expect(await screen.findByTestId("units-bulk-error")).toHaveTextContent(ar.MasterData.unitCsvNotCsv);
    });

    it("previews a real .csv, imports it on Approve and closes the form", async () => {
        const input = await openUpload(en);
        choose(input, "units.csv");
        submit(input);
        await waitFor(() => expect(uploads).toBe(1));
        // Nothing is imported until Approve: the preview lists the reused unit's difference.
        const preview = await screen.findByTestId("units-preview");
        expect(preview).toHaveTextContent("ExpectedRent: sheet says 60,000.00, unit has 55,000.00: not changed");
        expect(approvals).toBe(0);
        fireEvent.click(screen.getByTestId("import-preview-approve"));
        await waitFor(() => expect(approvals).toBe(1));
        await waitFor(() => expect(screen.queryByTestId("units-csv-file")).toBeNull());
        expect(screen.getByTestId("units-imported")).toHaveTextContent("1 created, 1 existing units reused unchanged");
        expect(screen.queryByTestId("units-bulk-error")).toBeNull();
    });

    it("Cancel drops the preview and imports nothing", async () => {
        const input = await openUpload(en);
        choose(input, "units.csv");
        submit(input);
        await screen.findByTestId("units-preview");
        fireEvent.click(screen.getByTestId("import-preview-cancel"));
        await waitFor(() => expect(screen.queryByTestId("units-preview")).toBeNull());
        expect(approvals).toBe(0);
        expect(screen.getByTestId("units-csv-file")).toBeInTheDocument();
    });

    it("says the data changed when Approve is refused as stale, in Arabic", async () => {
        approveResponse = () => new Response(JSON.stringify({
            error: true, status: 409, code: "import.previewStale", message: "The data changed since the preview; run the preview again.",
        }), { status: 409 });
        const input = await openUpload(ar as typeof en, "ar");
        choose(input, "units.csv");
        submit(input);
        await screen.findByTestId("units-preview");
        fireEvent.click(screen.getByTestId("import-preview-approve"));
        expect(await screen.findByTestId("import-preview-error")).toHaveTextContent(ar.ImportErrors.import_previewStale);
        expect(screen.getByTestId("units-preview")).toBeInTheDocument();
    });

    it("the English and Arabic sentences exist and match the server's", () => {
        expect(en.MasterData.unitCsvNotCsv).toBe(SERVER_NOT_CSV.message);
        expect(ar.MasterData.unitCsvNotCsv).toMatch(/CSV/);
        expect(ar.MasterData.unitCsvNotCsv).not.toBe(en.MasterData.unitCsvNotCsv);
    });
});
