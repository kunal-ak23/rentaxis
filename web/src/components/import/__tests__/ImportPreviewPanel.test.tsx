import { cleanup, fireEvent, render, screen, within } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";
import { NextIntlClientProvider } from "next-intl";
import en from "../../../../messages/en.json";
import ar from "../../../../messages/ar.json";
import { ImportPreviewPanel } from "../ImportPreviewPanel";
import { previewFailure, refusalCode, waitForPreview, type ImportPreview, type PreviewPlan } from "@/lib/api/importPreview";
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

    it("polls a workbook preview until it leaves PREVIEWING", async () => {
        const states = ["PREVIEWING", "PREVIEWING", "READY"];
        const get = vi.fn(async () => ({ status: states.shift() } as ImportPreview));
        const p = await waitForPreview(get, "p1", { intervalMs: 1 });
        expect(p.status).toBe("READY");
        expect(get).toHaveBeenCalledTimes(3);
    });
});
