import { cleanup, fireEvent, render, screen } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { NextIntlClientProvider } from "next-intl";
import en from "../../../../messages/en.json";
import ar from "../../../../messages/ar.json";
import { AiFormatPanel } from "../AiFormatPanel";

vi.mock("@/i18n/routing", () => ({
    Link: ({ href, children, ...rest }: { href: string; children: React.ReactNode }) => (
        <a href={href} {...rest}>{children}</a>
    ),
}));

/**
 * 9 Dec: "Have your own file? Let AI format it" in the Add to Portfolio dialog. The
 * panel never imports: it formats, offers the workbook and a dry-run validation.
 */
type Call = { url: string; method: string; body?: FormData };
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
        calls.push({ url, method: init?.method ?? "GET", ...(init?.body ? { body: init.body as FormData } : {}) });
        const reply = url.endsWith("/status") ? { status: 200, body: { available: statusAvailable } }
            : url.endsWith("/validate") ? validateResponse : formatResponse;
        return { ok: reply.status < 400, status: reply.status, json: async () => reply.body } as Response;
    }) as unknown as typeof fetch;
    URL.createObjectURL = vi.fn(() => "blob:x");
    URL.revokeObjectURL = vi.fn();
    vi.spyOn(HTMLAnchorElement.prototype, "click").mockImplementation(() => {});
});
afterEach(() => { cleanup(); vi.restoreAllMocks(); });

const renderPanel = (locale: "en" | "ar" = "en", target: "portfolio" | "cutover" = "portfolio") => render(
    <NextIntlClientProvider locale={locale} messages={locale === "en" ? en : ar}><AiFormatPanel target={target} /></NextIntlClientProvider>);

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
        expect(calls.map(c => ({ url: c.url, method: c.method }))).toContainEqual({ url: "/api/proxy/v1/import/portfolio/ai-format", method: "POST" });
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
        expect(calls.map(c => ({ url: c.url, method: c.method }))).toContainEqual({ url: "/api/proxy/v1/import/portfolio/ai-format/validate", method: "POST" });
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

    it("says what went wrong in its own words and shows the model's reason only as a labelled detail", async () => {
        formatResponse = { status: 422, body: {
            code: "aiFormat.unmappable",
            error: "The AI could not map this file to the import template: <b>no table</b>." } };
        renderPanel();
        fireEvent.click(await screen.findByTestId("ai-format-open"));
        chooseFile();
        fireEvent.click(screen.getByTestId("ai-format-submit"));
        expect(await screen.findByTestId("ai-format-error-message")).toHaveTextContent(en.AiImportFormat.errors.unmappable);
        const detail = screen.getByTestId("ai-format-error-detail");
        expect(detail).toHaveTextContent(en.AiImportFormat.errorDetail);
        // Plain text: the model's markup is shown, never rendered.
        expect(detail).toHaveTextContent("<b>no table</b>");
        expect(detail.querySelector("b")).toBeNull();
    });

    it.each([
        ["aiFormat.badFile", 400, "badFile"],
        ["aiFormat.aiFailed", 502, "aiFailed"],
        ["aiFormat.busy", 429, "busy"],
    ] as const)("maps %s to its own message in English and Arabic", async (code, status, key) => {
        formatResponse = { status, body: { code, error: "server sentence" } };
        for (const locale of ["en", "ar"] as const) {
            renderPanel(locale);
            fireEvent.click(await screen.findByTestId("ai-format-open"));
            chooseFile();
            fireEvent.click(screen.getByTestId("ai-format-submit"));
            const messages = locale === "en" ? en : ar;
            expect(await screen.findByTestId("ai-format-error-message")).toHaveTextContent(messages.AiImportFormat.errors[key]);
            expect(screen.getByTestId("ai-format-error-detail")).toHaveTextContent("server sentence");
            cleanup();
        }
    });

    it("shows a coded detail sentence in the viewer's language (PR #561 review M1)", async () => {
        formatResponse = { status: 400, body: {
            code: "aiFormat.badFile", detailCode: "import.workbookUnreadable", error: "English server sentence" } };
        renderPanel("ar");
        fireEvent.click(await screen.findByTestId("ai-format-open"));
        chooseFile();
        fireEvent.click(screen.getByTestId("ai-format-submit"));
        expect(await screen.findByTestId("ai-format-error-message")).toHaveTextContent(ar.AiImportFormat.errors.badFile);
        const detail = screen.getByTestId("ai-format-error-detail");
        expect(detail).toHaveTextContent(ar.ImportErrors.import_workbookUnreadable);
        expect(detail).not.toHaveTextContent("English server sentence");
    });

    it("falls back to the status when the response has no code", async () => {
        formatResponse = { status: 400, body: { error: "Select an organisation first" } };
        renderPanel();
        fireEvent.click(await screen.findByTestId("ai-format-open"));
        chooseFile();
        fireEvent.click(screen.getByTestId("ai-format-submit"));
        expect(await screen.findByTestId("ai-format-error-message")).toHaveTextContent("AI formatting failed (status 400)");
        expect(screen.getByTestId("ai-format-error-detail")).toHaveTextContent("Select an organisation first");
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

    it("points a cut-off sheet formatted for the portfolio to the cut-over page", async () => {
        formatResponse = { status: 200, body: { ...RESULT, cutoverSuggested: true, cutoffDate: "" } };
        renderPanel();
        fireEvent.click(await screen.findByTestId("ai-format-open"));
        chooseFile();
        fireEvent.click(screen.getByTestId("ai-format-submit"));
        const hint = await screen.findByTestId("ai-format-cutover-hint");
        expect(hint).toHaveTextContent(en.AiImportFormat.cutoverHintLink);
        expect(hint.querySelector("a")?.getAttribute("href")).toBe("/dashboard/finance/import-batches");
    });

    it("on the cut-over page formats into the cut-over workbook with the typed cut-off date and no portfolio validation", async () => {
        formatResponse = { status: 200, body: { ...RESULT,
            rowsPerSheet: { Properties: 1, Units: 6, Renters: 5, Contracts: 10, Cheques: 13, Parking: 0 },
            cutoverSuggested: false, cutoffDate: "2026-10-06" } };
        renderPanel("en", "cutover");
        expect(await screen.findByTestId("ai-format-teaser")).toHaveTextContent(en.AiImportFormat.cutover.teaser);
        expect(calls[0].url).toBe("/api/proxy/v1/import/portfolio/ai-format/cutover/status");
        fireEvent.click(screen.getByTestId("ai-format-open"));
        chooseFile();
        fireEvent.change(screen.getByTestId("ai-format-cutoff-date"), { target: { value: "2026-10-06" } });
        fireEvent.click(screen.getByTestId("ai-format-submit"));
        await screen.findByTestId("ai-format-result");
        const post = calls.find(c => c.method === "POST");
        expect(post?.url).toBe("/api/proxy/v1/import/portfolio/ai-format/cutover");
        expect(post?.body?.get("cutoffDate")).toBe("2026-10-06");
        expect(screen.getByTestId("ai-format-count-Contracts")).toHaveTextContent("10");
        expect(screen.getByText(/post it as an acquisition on 2026-10-06/)).toBeInTheDocument();
        expect(screen.queryByTestId("ai-format-validate")).toBeNull();
        expect(screen.queryByTestId("ai-format-cutover-hint")).toBeNull();
    });
});
