import { apiGet, apiSend } from "@/lib/api/ledger";
import { ApiError, throwIfNotOk } from "@/lib/api/facilities";

const BASE = "/api/proxy/v1";

/**
 * The dry run every import goes through (ruling 10 Dec 2026): upload, preview what
 * Approve will create, reuse, skip or flag, then Approve or Cancel.
 *
 * Typed from the Java: `core/service/importpreview/ImportPlan.java` (the plan) and
 * `ImportPreviewService.PreviewDTO` (the envelope). Routes:
 * `PortfolioImportController` (`/import/portfolio/preview…`,
 * `/import/portfolio/cutover/preview…`) and `UnitController` (`/units/bulk/preview…`).
 */

export type PreviewKind = "PROPERTY" | "BUILDING" | "UNIT" | "RENTER" | "CONTRACT" | "CHEQUE" | "PARKING";
export type PreviewAction = "CREATE" | "REUSE" | "SKIP" | "ERROR";

export const PREVIEW_KINDS: PreviewKind[] = ["PROPERTY", "BUILDING", "UNIT", "RENTER", "CONTRACT", "CHEQUE", "PARKING"];
export const PREVIEW_ACTIONS: PreviewAction[] = ["CREATE", "REUSE", "SKIP", "ERROR"];

/**
 * "Sheet says X, unit has Y: not changed", or, with `changed`, a value the import
 * writes on the existing record (a blank tenant phone filled in from the sheet).
 */
export type PreviewDifference = { field: string; sheetValue: string; storedValue: string; changed?: boolean };

export type PreviewRow = {
    sheet: string;
    row: number | null;
    kind: PreviewKind;
    label: string;
    action: PreviewAction;
    reason: string | null;
    differences: PreviewDifference[];
    errors: string[];
    warnings: string[];
    target: string | null;
    state?: string | null;
};

export type PreviewCounts = { create: number; reuse: number; skip: number; error: number };

export type PreviewIssue = {
    sheet: string | null;
    row: number | null;
    field: string | null;
    message: string;
    severity?: string | null;
    code?: string | null;
    args?: Record<string, string> | null;
};

export type PreviewPlan = {
    summary: Partial<Record<PreviewKind, PreviewCounts>>;
    warningCount: number;
    errorCount: number;
    rows: PreviewRow[];
    errors: PreviewIssue[];
    warnings: PreviewIssue[];
    canApprove: boolean;
};

export type PreviewStatus = "PREVIEWING" | "READY" | "APPROVED" | "CANCELLED" | "STALE" | "FAILED";

export type ImportPreview = {
    previewId: string;
    jobId: string | null;
    kind: "PORTFOLIO" | "CUTOVER" | "UNITS_CSV";
    status: PreviewStatus;
    fileName: string | null;
    createdAt: string;
    expiresAt: string;
    plan: PreviewPlan | null;
    result: Record<string, unknown> | null;
};

/**
 * Why a preview FAILED (15 Dec 2026): the server stores the reason as the plan's one
 * error (`preview.failedRef` with a `reference`). Null when it stored none.
 */
export function previewFailure(p: ImportPreview): PreviewIssue | null {
    if (p.status !== "FAILED") return null;
    return p.plan?.errors?.[0] ?? null;
}

/** The stable code of a refusal (`import.previewStale`, …), when the body carries one. */
export function refusalCode(e: unknown): string | null {
    if (!(e instanceof ApiError) || !e.body) return null;
    try {
        const parsed = JSON.parse(e.body) as { code?: unknown };
        return typeof parsed.code === "string" ? parsed.code : null;
    } catch {
        return null;
    }
}

export const STALE_CODE = "import.previewStale";

async function postFile<T>(path: string, fields: Record<string, string | undefined>, file: File): Promise<T> {
    const fd = new FormData();
    fd.append("file", file);
    for (const [k, v] of Object.entries(fields)) if (v) fd.append(k, v);
    const res = await fetch(`${BASE}${path}`, { method: "POST", body: fd });
    await throwIfNotOk(res);
    return res.json() as Promise<T>;
}

type Started = { previewId: string; jobId: string };
type Approved = { previewId: string; jobId: string; started: boolean };

function workbook(base: string) {
    return {
        /** Upload; the preview runs on the import executor. Poll {@link get} until READY. */
        start: (file: File) => postFile<Started>(base, {}, file),
        get: (previewId: string) => apiGet<ImportPreview>(`${base}/${previewId}`),
        /** Starts the import on the preview's own job; poll the import's status route with `jobId`. */
        approve: (previewId: string) => apiSend<Approved>("POST", `${base}/${previewId}/approve`),
        cancel: (previewId: string) => apiSend<ImportPreview>("POST", `${base}/${previewId}/cancel`),
    };
}

export const importPreviewApi = {
    portfolio: workbook("/import/portfolio/preview"),
    cutover: workbook("/import/portfolio/cutover/preview"),
    /** Synchronous: the preview comes back with the upload, and Approve answers with the result. */
    unitsCsv: {
        preview: (file: File, propertyId: string, buildingId?: string) =>
            postFile<ImportPreview>("/units/bulk/preview", { propertyId, buildingId }, file),
        get: (previewId: string) => apiGet<ImportPreview>(`/units/bulk/preview/${previewId}`),
        approve: (previewId: string) =>
            apiSend<{ unitsCreated: number; unitsReused: number; parkingCreated: number; parkingAttached: number; unitIds: string[] }>(
                "POST", `/units/bulk/preview/${previewId}/approve`),
        cancel: (previewId: string) => apiSend<ImportPreview>("POST", `/units/bulk/preview/${previewId}/cancel`),
    },
};

/** Poll a workbook preview until it leaves PREVIEWING. */
export async function waitForPreview(
    get: (id: string) => Promise<ImportPreview>,
    previewId: string,
    opts: { intervalMs?: number; timeoutMs?: number; signal?: AbortSignal } = {},
): Promise<ImportPreview> {
    const interval = opts.intervalMs ?? 1000;
    const deadline = Date.now() + (opts.timeoutMs ?? 10 * 60_000);
    for (;;) {
        if (opts.signal?.aborted) throw new DOMException("Aborted", "AbortError");
        const p = await get(previewId);
        if (p.status !== "PREVIEWING") return p;
        if (Date.now() > deadline) throw new Error("The preview is taking too long; try again.");
        await new Promise((r) => setTimeout(r, interval));
    }
}
