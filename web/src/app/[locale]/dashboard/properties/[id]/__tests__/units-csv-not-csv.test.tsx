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
let bulkResponse: () => Response;

beforeEach(() => {
    uploads = 0;
    bulkResponse = () => new Response(JSON.stringify([{ id: "u1" }]), { status: 200 });
    global.fetch = vi.fn(async (input: RequestInfo | URL) => {
        const url = String(input);
        if (url.endsWith("/v1/units/bulk")) {
            uploads++;
            return bulkResponse();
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

    it("still uploads a real .csv and closes the form", async () => {
        const input = await openUpload(en);
        choose(input, "units.csv");
        submit(input);
        await waitFor(() => expect(uploads).toBe(1));
        await waitFor(() => expect(screen.queryByTestId("units-csv-file")).toBeNull());
        expect(screen.queryByTestId("units-bulk-error")).toBeNull();
    });

    it("the English and Arabic sentences exist and match the server's", () => {
        expect(en.MasterData.unitCsvNotCsv).toBe(SERVER_NOT_CSV.message);
        expect(ar.MasterData.unitCsvNotCsv).toMatch(/CSV/);
        expect(ar.MasterData.unitCsvNotCsv).not.toBe(en.MasterData.unitCsvNotCsv);
    });
});
