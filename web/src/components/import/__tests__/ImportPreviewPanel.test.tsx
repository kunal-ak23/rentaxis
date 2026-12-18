import { cleanup, fireEvent, render, screen, within } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";
import { NextIntlClientProvider } from "next-intl";
import en from "../../../../messages/en.json";
import ar from "../../../../messages/ar.json";
import { ImportPreviewPanel } from "../ImportPreviewPanel";
import { partialCounts, previewFailure, refusalCode, waitForPreview, type ImportPreview, type PreviewPlan } from "@/lib/api/importPreview";
import { ApiError } from "@/lib/api/facilities";

/**
 * Ruling 10 Dec 2026: the dry run's screen, shared by the portfolio, cut-over and
 * Units CSV imports — summary cards, the row table filtered by action, and Approve
 * that errors block and warnings do not.
 */

const PLAN: PreviewPlan = {
    summary: {
        PROPERTY: { create: 0, reuse: 1, skip: 0, error: 0 },
        UNIT: { create: 1, reuse: 2, skip: 0, error: 0 },
        CONTRACT: { create: 0, reuse: 0, skip: 1, error: 0 },
    },
    warningCount: 1,
    errorCount: 0,
    canApprove: true,
    errors: [],
    warnings: [{ sheet: "Contracts", row: 2, field: "ContractNumber", message: "already in the system; not imported again" }],
    rows: [
        { sheet: "Properties", row: 2, kind: "PROPERTY", label: "Sample Tower", action: "REUSE", reason: "Uses the existing property", differences: [], errors: [], warnings: [], target: null },
        { sheet: "Units", row: 2, kind: "UNIT", label: "Sample Tower / A-101", action: "REUSE", reason: null, differences: [], errors: [], warnings: [], target: null },
        { sheet: "Units", row: 3, kind: "UNIT", label: "Sample Tower / A-102", action: "REUSE", reason: null,
          differences: [{ field: "ExpectedRent", sheetValue: "25,000.00", storedValue: "21,000.00" }], errors: [], warnings: [], target: null },
        { sheet: "Units", row: 4, kind: "UNIT", label: "Sample Tower / A-103", action: "CREATE", reason: null, differences: [], errors: [], warnings: [], target: null },
        { sheet: "Contracts", row: 2, kind: "CONTRACT", label: "SAMPLE-0001", action: "SKIP", reason: null, differences: [], errors: [],
          warnings: ["already in the system; not imported again"], target: null },
    ],
};

function renderPanel(plan: PreviewPlan, locale: "en" | "ar" = "en", props: Partial<Parameters<typeof ImportPreviewPanel>[0]> = {}) {
    const onApprove = vi.fn();
    const onCancel = vi.fn();
    render(
        <NextIntlClientProvider locale={locale} messages={locale === "en" ? en : ar}>
            <ImportPreviewPanel plan={plan} onApprove={onApprove} onCancel={onCancel} {...props} />
        </NextIntlClientProvider>,
    );
    return { onApprove, onCancel };
}

afterEach(cleanup);

describe("ImportPreviewPanel", () => {
    it("shows a card per kind with its create, reuse, skip and error counts, and the warnings", () => {
        renderPanel(PLAN);
        expect(screen.getByTestId("preview-card-UNIT")).toHaveTextContent("Units");
        expect(screen.getByTestId("preview-UNIT-create")).toHaveTextContent("1");
        expect(screen.getByTestId("preview-UNIT-reuse")).toHaveTextContent("2");
        expect(screen.getByTestId("preview-CONTRACT-skip")).toHaveTextContent("1");
        expect(screen.queryByTestId("preview-card-CHEQUE")).toBeNull();
        expect(screen.getByTestId("preview-card-warnings")).toHaveTextContent("1");
    });

    it("counts and lists the status changes a re-upload makes to existing cheques (owner, 18 Dec 2026)", () => {
        const plan: PreviewPlan = {
            ...PLAN,
            summary: { ...PLAN.summary, CHEQUE: { create: 0, reuse: 2, skip: 1, error: 0 } },
            rows: [
                ...PLAN.rows,
                { sheet: "Cheques", row: 2, kind: "CHEQUE", label: "Unit A5 #1", action: "REUSE",
                  reason: "Cheque TA-1: status IN_HAND → DEPOSITED on 01/06/2026",
                  differences: [{ field: "Status", sheetValue: "DEPOSITED", storedValue: "IN_HAND", changed: true }],
                  errors: [], warnings: [], target: "c1" },
                { sheet: "Cheques", row: 3, kind: "CHEQUE", label: "Unit A5 #2", action: "REUSE",
                  reason: "Cheque TA-2: status DEPOSITED → CLEARED on 01/09/2026",
                  differences: [{ field: "Status", sheetValue: "CLEARED", storedValue: "DEPOSITED", changed: true }],
                  errors: [], warnings: [], target: "c2" },
                { sheet: "Cheques", row: 4, kind: "CHEQUE", label: "Unit A5 #3", action: "SKIP", reason: null,
                  differences: [], errors: [], warnings: ["Cheque TA-3 is already CLEARED, not changed (the sheet says BOUNCED)"],
                  target: "c3" },
            ],
        };
        renderPanel(plan);
        expect(screen.getByTestId("import-preview-status-changes"))
            .toHaveTextContent("2 existing cheques' statuses will be updated");
        expect(screen.getByTestId("preview-CHEQUE-reuse")).toHaveTextContent("2");
        const changes = screen.getAllByTestId("import-preview-differences").map(e => e.textContent);
        expect(changes).toContain("Status: IN_HAND → DEPOSITED");
        expect(changes).toContain("Status: DEPOSITED → CLEARED");
        expect(screen.getByText("Cheque TA-3 is already CLEARED, not changed (the sheet says BOUNCED)")).toBeInTheDocument();
        cleanup();
        renderPanel(plan, "ar");
        expect(screen.getByTestId("import-preview-status-changes")).toHaveTextContent("ستُحدَّث حالة شيكين موجودين");
    });

    it("says nothing of status changes when the file changes none", () => {
        renderPanel(PLAN);
        expect(screen.queryByTestId("import-preview-status-changes")).toBeNull();
    });

    it("lists a reused unit's differences as not changed", () => {
        renderPanel(PLAN);
        expect(screen.getByTestId("import-preview-differences"))
            .toHaveTextContent("ExpectedRent: sheet says 25,000.00, unit has 21,000.00: not changed");
    });

    it("hides a kind whose counts are all zero, and the warnings card when there are none (review of #528, Q4)", () => {
        renderPanel({
            ...PLAN,
            summary: { ...PLAN.summary, CHEQUE: { create: 0, reuse: 0, skip: 0, error: 0 } },
            warningCount: 0,
            warnings: [],
        });
        expect(screen.queryByTestId("preview-card-CHEQUE")).toBeNull();
        expect(screen.getByTestId("preview-card-UNIT")).toBeInTheDocument();
        expect(screen.queryByTestId("preview-card-warnings")).toBeNull();
    });

    it("says what an import writes on an existing record, and a bay's differences as the bay's (review of #528)", () => {
        renderPanel({
            ...PLAN,
            rows: [
                { sheet: "Renters", row: 2, kind: "RENTER", label: "one@example.invalid", action: "REUSE", reason: null,
                  differences: [{ field: "Phone", sheetValue: "+971501234567", storedValue: "", changed: true }],
                  errors: [], warnings: [], target: null },
                { sheet: "Parking", row: 2, kind: "PARKING", label: "Sample Tower / P-001", action: "SKIP", reason: null,
                  differences: [{ field: "Level", sheetValue: "B2", storedValue: "B1" }], errors: [], warnings: [], target: null },
            ],
        });
        const lines = screen.getAllByTestId("import-preview-differences");
        expect(lines[0]).toHaveTextContent("Phone: was blank, filled in from the sheet (+971501234567)");
        expect(lines[0]).not.toHaveTextContent("not changed");
        expect(lines[1]).toHaveTextContent("Level: sheet says B2, bay has B1: not changed");
    });

    it("filters the rows by action", () => {
        renderPanel(PLAN);
        expect(screen.getAllByTestId("import-preview-row")).toHaveLength(5);
        fireEvent.click(screen.getByTestId("preview-filter-REUSE"));
        const rows = screen.getAllByTestId("import-preview-row");
        expect(rows).toHaveLength(3);
        rows.forEach(r => expect(r).toHaveAttribute("data-action", "REUSE"));
        fireEvent.click(screen.getByTestId("preview-filter-ERROR"));
        expect(screen.queryAllByTestId("import-preview-row")).toHaveLength(0);
        expect(screen.getByText("No rows to show.")).toBeInTheDocument();
        fireEvent.click(screen.getByTestId("preview-filter-ALL"));
        expect(screen.getAllByTestId("import-preview-row")).toHaveLength(5);
    });

    it("lets a plan with warnings only be approved, and cancelled", () => {
        const { onApprove, onCancel } = renderPanel(PLAN);
        const approve = screen.getByTestId("import-preview-approve");
        expect(approve).toBeEnabled();
        fireEvent.click(approve);
        expect(onApprove).toHaveBeenCalledTimes(1);
        fireEvent.click(screen.getByTestId("import-preview-cancel"));
        expect(onCancel).toHaveBeenCalledTimes(1);
        expect(screen.queryByTestId("import-preview-blocked")).toBeNull();
    });

    it("blocks Approve while the plan has errors", () => {
        const plan: PreviewPlan = {
            ...PLAN,
            canApprove: false,
            errorCount: 1,
            summary: { ...PLAN.summary, CONTRACT: { create: 0, reuse: 0, skip: 0, error: 1 } },
            rows: [{ sheet: "Contracts", row: 5, kind: "CONTRACT", label: "SAMPLE-0003", action: "ERROR", reason: null,
                     differences: [], errors: ["overlaps an open contract"], warnings: [], target: null }],
        };
        const { onApprove } = renderPanel(plan);
        const approve = screen.getByTestId("import-preview-approve");
        expect(approve).toBeDisabled();
        fireEvent.click(approve);
        expect(onApprove).not.toHaveBeenCalled();
        expect(screen.getByTestId("import-preview-blocked")).toHaveTextContent("1 error must be fixed");
        expect(within(screen.getByTestId("import-preview-rows")).getByText("overlaps an open contract")).toBeInTheDocument();
    });

    it("labels reused rows 'Uses existing' in a neutral style, says they are not duplicates, and shows warnings amber (15 Dec 2026)", () => {
        renderPanel({
            ...PLAN,
            warnings: [{ sheet: "Properties", row: 2, field: "PropertyName", severity: "WARNING",
                message: "Property 'Tower A' already exists, so it is used, not created again." }],
            rows: [
                { ...PLAN.rows[0], label: "Tower A", reason: "Property 'Tower A' already exists, so it is used, not created again." },
                { ...PLAN.rows[4] },
            ],
        });
        const reused = screen.getAllByTestId("import-preview-row").find(r => r.getAttribute("data-action") === "REUSE")!;
        const badge = within(reused).getByText("Uses existing");
        expect(badge.className).toContain("sky");
        expect(badge.className).not.toContain("red");
        expect(within(reused).getByText(/already exists, so it is used/).className).not.toContain("red");
        const skipped = screen.getAllByTestId("import-preview-row").find(r => r.getAttribute("data-action") === "SKIP")!;
        expect(within(skipped).getByText("already in the system; not imported again").className).toContain("amber");
        expect(screen.getByTestId("import-preview-reuse-hint")).toHaveTextContent("not created again");
        expect(screen.getByTestId("preview-filter-REUSE")).toHaveTextContent("Uses existing");
        expect(screen.getByTestId("import-preview-approve")).toBeEnabled();
        expect(screen.queryByTestId("import-preview-blocked")).toBeNull();
    });

    it("says 'Uses existing' in Arabic too", () => {
        renderPanel(PLAN, "ar");
        expect(screen.getByTestId("preview-filter-REUSE")).toHaveTextContent("يُستخدم الموجود");
        expect(screen.getByTestId("import-preview-reuse-hint")).toHaveTextContent("لا تُنشأ مرة أخرى");
    });

    it("shows a refusal above the buttons", () => {
        renderPanel(PLAN, "en", { error: "The data changed since the preview; run the preview again." });
        expect(screen.getByTestId("import-preview-error")).toHaveTextContent("run the preview again");
    });

    it("renders in Arabic", () => {
        renderPanel(PLAN, "ar");
        expect(screen.getByTestId("preview-card-UNIT")).toHaveTextContent("الوحدات");
        expect(screen.getByTestId("import-preview-approve")).toHaveTextContent("الموافقة والاستيراد");
        expect(screen.getByTestId("import-preview-differences")).toHaveTextContent("لم يُغيَّر");
    });
});

/**
 * Partial import (15 Dec 2026), portfolio workbook only: the preview is the dry run.
 * Two panels say what will and will not be added; error rows do not block Approve.
 */
const PARTIAL: PreviewPlan = {
    partial: true,
    summary: {
        PROPERTY: { create: 0, reuse: 1, skip: 0, error: 0 },
        UNIT: { create: 1, reuse: 0, skip: 1, error: 0 },
        CONTRACT: { create: 0, reuse: 0, skip: 0, error: 1 },
        CHEQUE: { create: 0, reuse: 0, skip: 0, error: 1 },
    },
    warningCount: 0,
    errorCount: 2,
    canApprove: true,
    warnings: [],
    errors: [
        { sheet: "Tenancy Contracts", row: 3, field: "EndDate", message: "end date is before the start date" },
        { sheet: "Cheques", row: 4, field: null, code: "import.notAdded",
          args: { sheet: "Cheques", row: "4", parentSheet: "Tenancy Contracts", parentRow: "3" },
          message: "Not added: it needs Tenancy Contracts row 3, which is not added." },
    ],
    rows: [
        { sheet: "Properties", row: 2, kind: "PROPERTY", label: "Tower A", action: "REUSE", reason: null, differences: [], errors: [], warnings: [], target: null },
        { sheet: "Units", row: 2, kind: "UNIT", label: "Tower A / A-101", action: "CREATE", reason: null, differences: [], errors: [], warnings: [], target: null },
        { sheet: "Units", row: 3, kind: "UNIT", label: "Tower A / A-102", action: "SKIP", reason: null, differences: [], errors: [], warnings: [], target: null },
        { sheet: "Tenancy Contracts", row: 3, kind: "CONTRACT", label: "TEST-0003", action: "ERROR", reason: null, differences: [],
          errors: ["end date is before the start date"], warnings: [], target: null },
        { sheet: "Cheques", row: 4, kind: "CHEQUE", label: "TEST-0003 / 100001", action: "ERROR", reason: null, differences: [],
          errors: ["Not added: it needs Tenancy Contracts row 3, which is not added."], warnings: [], target: null },
    ],
};

describe("ImportPreviewPanel partial mode (15 Dec 2026)", () => {
    afterEach(() => vi.restoreAllMocks());

    it("shows 'Will be added' and 'Will not be added' with the right counts", () => {
        renderPanel(PARTIAL, "en", { previewId: "pv-1" });
        const add = screen.getByTestId("import-preview-will-add");
        expect(add).toHaveTextContent("Will be added");
        expect(within(add).getByTestId("will-add-PROPERTY")).toHaveTextContent("Properties");
        expect(within(add).getByTestId("will-add-PROPERTY")).toHaveTextContent("0 new · 1 existing");
        expect(within(add).getByTestId("will-add-UNIT")).toHaveTextContent("1 new · 0 existing");
        expect(within(add).queryByTestId("will-add-CONTRACT")).toBeNull();
        expect(screen.getByTestId("import-preview-will-add-total")).toHaveTextContent("2 rows will be added");
        expect(screen.getByTestId("import-preview-already")).toHaveTextContent("1 row is already in the system");
        const notAdd = screen.getByTestId("import-preview-will-not-add");
        expect(notAdd).toHaveTextContent("Will not be added (fix and re-upload)");
        expect(screen.getByTestId("import-preview-not-added-count")).toHaveTextContent("2 rows will not be added");
        // The table stays below.
        expect(screen.getAllByTestId("import-preview-row")).toHaveLength(5);
    });

    it("lists the error rows under 'Will not be added', a dependent one muted with its cascade reason", () => {
        renderPanel(PARTIAL, "en", { previewId: "pv-1" });
        const rows = screen.getAllByTestId("import-preview-not-added-row");
        expect(rows).toHaveLength(2);
        expect(rows[0]).toHaveTextContent("Tenancy Contracts row 3");
        expect(rows[0]).toHaveTextContent("TEST-0003");
        expect(rows[0]).toHaveTextContent("end date is before the start date");
        expect(rows[0]).not.toHaveAttribute("data-dependent");
        expect(rows[1]).toHaveTextContent("Cheques row 4");
        expect(rows[1]).toHaveTextContent("Not added: it needs Tenancy Contracts row 3, which is not added.");
        expect(rows[1]).toHaveAttribute("data-dependent", "true");
        expect(screen.getByTestId("import-preview-dependent-hint")).toBeInTheDocument();
    });

    it("translates the coded cascade reason in Arabic", () => {
        renderPanel(PARTIAL, "ar", { previewId: "pv-1" });
        const rows = screen.getAllByTestId("import-preview-not-added-row");
        expect(rows[1]).toHaveTextContent("لم يُضف: يحتاج إلى السطر 3 من Tenancy Contracts");
        expect(screen.getByTestId("import-preview-approve")).toHaveTextContent("استيراد سطرين · تخطّي 3");
    });

    it("labels Approve 'Import 2 rows · skip 3' and leaves it enabled despite the error rows", () => {
        const { onApprove } = renderPanel(PARTIAL, "en", { previewId: "pv-1" });
        const approve = screen.getByTestId("import-preview-approve");
        expect(approve).toHaveTextContent("Import 2 rows · skip 3");
        expect(approve).toBeEnabled();
        fireEvent.click(approve);
        expect(onApprove).toHaveBeenCalledTimes(1);
        expect(screen.queryByTestId("import-preview-blocked")).toBeNull();
    });

    it("disables Approve and says nothing valid is left when nothing will be added", () => {
        const plan: PreviewPlan = {
            ...PARTIAL,
            canApprove: false,
            summary: { CONTRACT: { create: 0, reuse: 0, skip: 0, error: 1 }, CHEQUE: { create: 0, reuse: 0, skip: 0, error: 1 } },
            rows: PARTIAL.rows.filter(r => r.action === "ERROR"),
        };
        const { onApprove } = renderPanel(plan, "en", { previewId: "pv-1" });
        const approve = screen.getByTestId("import-preview-approve");
        expect(approve).toBeDisabled();
        expect(approve).toHaveTextContent("Import 0 rows · skip 2");
        fireEvent.click(approve);
        expect(onApprove).not.toHaveBeenCalled();
        expect(screen.getByTestId("import-preview-blocked")).toHaveTextContent("Nothing valid is left to import");
        expect(screen.getByTestId("import-preview-blocked")).not.toHaveTextContent("must be fixed");
        expect(screen.getByTestId("import-preview-will-add")).toHaveTextContent("Nothing in this file will be added.");
    });

    it("downloads the not-added rows from the preview's endpoint as not-added-rows.xlsx", async () => {
        const fetchMock = vi.fn(async () => ({ ok: true, status: 200, blob: async () => new Blob(["xlsx"]) }) as unknown as Response);
        vi.stubGlobal("fetch", fetchMock);
        URL.createObjectURL = vi.fn(() => "blob:not-added");
        URL.revokeObjectURL = vi.fn();
        let saved: string | null = null;
        vi.spyOn(HTMLAnchorElement.prototype, "click").mockImplementation(function (this: HTMLAnchorElement) { saved = this.download; });
        renderPanel(PARTIAL, "en", { previewId: "pv-1" });
        fireEvent.click(screen.getByTestId("import-preview-download-not-added"));
        await vi.waitFor(() => expect(saved).toBe("not-added-rows.xlsx"));
        expect(fetchMock).toHaveBeenCalledWith("/api/proxy/v1/import/portfolio/preview/pv-1/not-added?locale=en");
        expect(screen.queryByTestId("import-preview-download-error")).toBeNull();
        vi.unstubAllGlobals();
    });

    it("says so when the not-added rows can no longer be downloaded (404)", async () => {
        vi.stubGlobal("fetch", vi.fn(async () => ({ ok: false, status: 404, text: async () => "" }) as unknown as Response));
        const click = vi.spyOn(HTMLAnchorElement.prototype, "click");
        renderPanel(PARTIAL, "en", { previewId: "pv-1" });
        fireEvent.click(screen.getByTestId("import-preview-download-not-added"));
        expect(await screen.findByTestId("import-preview-download-error")).toHaveTextContent("could not be downloaded");
        expect(click).not.toHaveBeenCalled();
        vi.unstubAllGlobals();
    });

    it("keeps today's behaviour without partial: an error still blocks Approve, with no partial panels", () => {
        const plan: PreviewPlan = { ...PARTIAL, partial: undefined, canApprove: false };
        renderPanel(plan, "en", { previewId: "pv-1" });
        expect(screen.queryByTestId("import-preview-partial")).toBeNull();
        expect(screen.queryByTestId("import-preview-download-not-added")).toBeNull();
        const approve = screen.getByTestId("import-preview-approve");
        expect(approve).toBeDisabled();
        expect(approve).toHaveTextContent("Approve and import");
        expect(screen.getByTestId("import-preview-blocked")).toHaveTextContent("2 errors must be fixed");
    });
});

describe("importPreview client", () => {
    it("reads the refusal code from an API error body", () => {
        expect(refusalCode(new ApiError(409, "stale", JSON.stringify({ code: "import.previewStale" })))).toBe("import.previewStale");
        expect(refusalCode(new ApiError(500, "boom", "<html>"))).toBeNull();
        expect(refusalCode(new Error("x"))).toBeNull();
    });

    it("reads why a preview FAILED from its plan, and nothing from a READY one (15 Dec 2026)", () => {
        const reason = { sheet: "General", row: null, field: "File", code: "preview.failedRef", args: { reference: "ABCD1234" },
            message: "The preview could not be completed — reference ABCD1234" };
        const failed = { status: "FAILED", plan: { ...PLAN, canApprove: false, errors: [reason] } } as unknown as ImportPreview;
        expect(previewFailure(failed)).toEqual(reason);
        expect(previewFailure({ status: "FAILED", plan: null } as unknown as ImportPreview)).toBeNull();
        expect(previewFailure({ status: "READY", plan: PLAN } as unknown as ImportPreview)).toBeNull();
        expect(en.ImportErrors.preview_failedRef).toContain("{reference}");
        expect(ar.ImportErrors.preview_failedRef).toContain("{reference}");
    });

    it("counts sheet rows, not plan rows: a Units row's BUILDING and UNIT are one row (#555 review)", () => {
        const plan: PreviewPlan = {
            ...PARTIAL,
            rows: [
                { sheet: "Units", row: 2, kind: "BUILDING", label: "Tower A / Block 1", action: "CREATE", reason: null, differences: [], errors: [], warnings: [], target: null },
                { sheet: "Units", row: 2, kind: "UNIT", label: "Tower A / A-101", action: "CREATE", reason: null, differences: [], errors: [], warnings: [], target: null },
                { sheet: "Units", row: 3, kind: "BUILDING", label: "Tower A / Block 2", action: "CREATE", reason: null, differences: [], errors: [], warnings: [], target: null },
                { sheet: "Units", row: 3, kind: "UNIT", label: "Tower A / B-101", action: "ERROR", reason: null, differences: [],
                  errors: ["UnitType is not one of the unit types"], warnings: [], target: null },
                { sheet: "Tenancy Contracts", row: 4, kind: "CONTRACT", label: "Tower A / A-102", action: "SKIP",
                  reason: "No tenant: the unit is imported as vacant", differences: [], errors: [], warnings: [], target: null },
            ],
        };
        expect(partialCounts(plan)).toEqual({ add: 1, skip: 2 });
        renderPanel(plan, "en", { previewId: "pv-1" });
        // Block 2's row is not added, so Block 2 is not under "Will be added".
        expect(within(screen.getByTestId("import-preview-will-add")).getByTestId("will-add-BUILDING"))
            .toHaveTextContent("1 new · 0 existing");
        expect(screen.getByTestId("import-preview-will-add-total")).toHaveTextContent("1 row will be added");
        const rows = screen.getAllByTestId("import-preview-not-added-row");
        expect(rows).toHaveLength(1);
        expect(rows[0]).toHaveTextContent("Tower A / B-101");
        expect(screen.getByTestId("import-preview-not-added-count")).toHaveTextContent("1 row will not be added");
        // A vacant unit's empty contract row is not "already in the system".
        expect(screen.queryByTestId("import-preview-already")).toBeNull();
        expect(screen.getByTestId("import-preview-empty-rows")).toHaveTextContent("1 row has nothing to import");
        expect(screen.getByTestId("import-preview-approve")).toHaveTextContent("Import 1 row · skip 2");
    });

    it("counts a partial Approve's rows: create + reuse added, error + skip skipped", () => {
        expect(partialCounts(PARTIAL)).toEqual({ add: 2, skip: 3 });
        expect(en.ImportErrors.import_notAdded).toContain("{parentSheet}");
        expect(ar.ImportErrors.import_notAdded).toContain("{parentRow}");
    });

    it("polls a workbook preview until it leaves PREVIEWING", async () => {
        const states = ["PREVIEWING", "PREVIEWING", "READY"];
        const get = vi.fn(async () => ({ status: states.shift() } as ImportPreview));
        const p = await waitForPreview(get, "p1", { intervalMs: 1 });
        expect(p.status).toBe("READY");
        expect(get).toHaveBeenCalledTimes(3);
    });
});
