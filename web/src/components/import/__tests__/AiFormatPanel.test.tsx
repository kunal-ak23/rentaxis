import { cleanup, fireEvent, render, screen } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { NextIntlClientProvider } from "next-intl";
import en from "../../../../messages/en.json";
import ar from "../../../../messages/ar.json";
import { AiFormatPanel } from "../AiFormatPanel";

/**
 * 9 Dec: "Have your own file? Let AI format it" in the Import portfolio dialog. The
 * panel never imports: it formats, offers the workbook and a dry-run validation.
 */
type Call = { url: string; method: string };
let calls: Call[];
let statusAvailable: boolean;
let formatResponse: { status: number; body: unknown };
let validateResponse: { status: number; body: unknown };

const RESULT = {
    fileName: "roll-formatted.xlsx",
    workbookBase64: btoa("PK fake"),
    rowsPerSheet: { Properties: 1, Units: 4, Tenants: 3, "Tenancy Contracts": 4, Cheques: 5, Parking: 0 },
    flaggedCells: 6,
    noteCount: 2,
    notes: [
        { type: "ASSUMPTION", sheet: null, row: null, column: null, detail: "Dates are day/month/year" },
        { type: "CHECK_CELL", sheet: "Properties", row: 2, column: "Emirate", detail: "AI guess (low confidence)" },
    ],
    assumptions: ["Dates are day/month/year"],
};

beforeEach(() => {
    calls = [];
    statusAvailable = true;
    formatResponse = { status: 200, body: RESULT };
    validateResponse = { status: 200, body: { valid: true, errors: [], warnings: [] } };
    global.fetch = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
        const url = String(input);
        calls.push({ url, method: init?.method ?? "GET" });
        const reply = url.endsWith("/status") ? { status: 200, body: { available: statusAvailable } }
            : url.endsWith("/validate") ? validateResponse : formatResponse;
        return { ok: reply.status < 400, status: reply.status, json: async () => reply.body } as Response;
    }) as unknown as typeof fetch;
    URL.createObjectURL = vi.fn(() => "blob:x");
    URL.revokeObjectURL = vi.fn();
    vi.spyOn(HTMLAnchorElement.prototype, "click").mockImplementation(() => {});
});
afterEach(() => { cleanup(); vi.restoreAllMocks(); });

const renderPanel = (locale: "en" | "ar" = "en") => render(
    <NextIntlClientProvider locale={locale} messages={locale === "en" ? en : ar}><AiFormatPanel /></NextIntlClientProvider>);

const chooseFile = () => {
    const input = screen.getByTestId("ai-format-file") as HTMLInputElement;
    fireEvent.change(input, { target: { files: [new File(["a,b"], "roll.csv", { type: "text/csv" })] } });
};

describe("AiFormatPanel", () => {
    it("formats a file and shows counts, flagged cells and assumptions", async () => {
        renderPanel();
        fireEvent.click(await screen.findByTestId("ai-format-open"));
        chooseFile();
        fireEvent.click(screen.getByTestId("ai-format-submit"));
        await screen.findByTestId("ai-format-result");
        expect(calls).toContainEqual({ url: "/api/proxy/v1/import/portfolio/ai-format", method: "POST" });
        expect(screen.getByTestId("ai-format-count-Cheques")).toHaveTextContent("5");
        expect(screen.getByText("6 cells are highlighted in yellow for you to check")).toBeInTheDocument();
        expect(screen.getAllByText("Dates are day/month/year").length).toBeGreaterThan(0);
        // Nothing was imported: no call to the import endpoint itself.
        expect(calls.some(c => c.url === "/api/proxy/v1/import/portfolio")).toBe(false);
    });

    it("downloads the workbook and validates it as a dry run", async () => {
        renderPanel();
        fireEvent.click(await screen.findByTestId("ai-format-open"));
        chooseFile();
        fireEvent.click(screen.getByTestId("ai-format-submit"));
        fireEvent.click(await screen.findByTestId("ai-format-download"));
        expect(HTMLAnchorElement.prototype.click).toHaveBeenCalled();
        fireEvent.click(screen.getByTestId("ai-format-validate"));
        expect(await screen.findByText(en.AiImportFormat.valid)).toBeInTheDocument();
        expect(calls).toContainEqual({ url: "/api/proxy/v1/import/portfolio/ai-format/validate", method: "POST" });
    });

    it("lists what the import would reject", async () => {
        validateResponse = { status: 200, body: { valid: false, warnings: [], errors: [
            { sheet: "Tenants", row: 2, field: "Email", message: "Email is required" }] } };
        renderPanel();
        fireEvent.click(await screen.findByTestId("ai-format-open"));
        chooseFile();
        fireEvent.click(screen.getByTestId("ai-format-submit"));
        fireEvent.click(await screen.findByTestId("ai-format-validate"));
        const box = await screen.findByTestId("ai-format-validation");
        expect(box).toHaveTextContent("1 problem the import would reject");
        expect(box).toHaveTextContent("Email is required");
    });

    it("is disabled when AI is not configured on the server", async () => {
        statusAvailable = false;
        renderPanel();
        expect(await screen.findByTestId("ai-format-open")).toBeDisabled();
        expect(screen.getByTestId("ai-format-unavailable")).toHaveTextContent(en.AiImportFormat.notConfigured);
    });

    it("shows the server's reason when the file cannot be mapped", async () => {
        formatResponse = { status: 422, body: { error: "The AI could not map this file to the import template: no table." } };
        renderPanel();
        fireEvent.click(await screen.findByTestId("ai-format-open"));
        chooseFile();
        fireEvent.click(screen.getByTestId("ai-format-submit"));
        expect(await screen.findByTestId("ai-format-error")).toHaveTextContent("no table");
    });

    it("refuses a file over 5 MB before uploading it", async () => {
        renderPanel();
        fireEvent.click(await screen.findByTestId("ai-format-open"));
        const big = new File(["x"], "big.xlsx");
        Object.defineProperty(big, "size", { value: 6 * 1024 * 1024 });
        fireEvent.change(screen.getByTestId("ai-format-file"), { target: { files: [big] } });
        expect(await screen.findByTestId("ai-format-error")).toHaveTextContent(en.AiImportFormat.tooLarge);
        expect(screen.getByTestId("ai-format-submit")).toBeDisabled();
    });

    it("speaks Arabic", async () => {
        renderPanel("ar");
        expect(await screen.findByTestId("ai-format-open")).toHaveTextContent(ar.AiImportFormat.open);
        expect(screen.getByTestId("ai-format-teaser")).toHaveTextContent(ar.AiImportFormat.teaser);
    });
});
