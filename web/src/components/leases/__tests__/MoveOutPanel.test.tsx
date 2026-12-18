import { cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { NextIntlClientProvider } from "next-intl";

import en from "../../../../messages/en.json";
import ar from "../../../../messages/ar.json";
import MoveOutPanel, { needsReason, requestOf } from "../MoveOutPanel";
import type { UserRole } from "@/lib/rbac";
import type { MoveOutCase } from "@/lib/api/moveOut";

/**
 * The vacating SOP's move-out case on the contract: the capture fields, the standard vs
 * applied penalty with its reason, the documents checklist, the NOC answer, and who may
 * submit / approve.
 */
const moveOutCase = (over: Partial<MoveOutCase> = {}): MoveOutCase => ({
    id: "c1", leaseId: "lease-1", contractNumber: "C-1", propertyId: "p1", propertyName: "Tower A", unitNumber: "101",
    renterName: "Test Tenant", renterNameAr: null, kind: "EARLY_TERMINATION", status: "SUBMITTED",
    noticeDate: "2026-09-01", noticeChannel: "EMAIL", requestedMoveOutDate: "2026-09-30",
    contractStart: "2026-01-01", expiryDate: "2026-12-31",
    contractRent: 36000, monthlyRent: 3000, dayRate: null, rentBasis: null, rentBasisFrom: null, rentBasisTo: null,
    daysNotified: 29, thresholdDays: null, penaltyDays: null, penaltyMonths: 1,
    penaltyBasis: "OPTION_A", standardPenalty: 3000, appliedPenalty: 2500, penaltyOverrideReason: "Long-standing tenant",
    pdcsReturned: 2, pulloutFeeEach: 250, standardPullout: 500, appliedPullout: 500, pulloutOverrideReason: null,
    totalCharges: 3000, notes: null, tenantNetTotal: 1200, pdcsHeldCount: 2, pdcsHeldAmount: 9000,
    documents: [{ id: "d1", kind: "DEWA_CLEARANCE", name: "dewa.pdf", fileType: "application/pdf", fileSize: 10, uploadedAt: null }],
    missingDocuments: ["GAS_CLEARANCE", "INSPECTION_REPORT"], documentsRequired: false,
    nocBlockers: [{ code: "MOVE_OUT_CASE_OPEN", message: "waiting", amount: 3000, args: {}, items: [] }],
    createdBy: "maker", createdByName: "Maya", createdAt: null,
    submittedBy: "maker", submittedByName: "Maya", submittedAt: null,
    approvedBy: null, approvedByName: null, approvedAt: null,
    rejectedBy: null, rejectedByName: null, rejectedAt: null, rejectionReason: null,
    lastEditedBy: "maker", lastEditedByName: "Maya", editorIds: ["maker"],
    cancelledBy: null, cancelledByName: null, cancelledAt: null, cancelReason: null,
    ...over,
});

let current: MoveOutCase | null;
let posts: Array<{ url: string; body: unknown }>;

beforeEach(() => {
    current = moveOutCase();
    posts = [];
    global.fetch = vi.fn(async (url: unknown, init?: RequestInit) => {
        const u = String(url);
        if (init?.method === "POST") {
            posts.push({ url: u, body: init.body ? JSON.parse(String(init.body)) : undefined });
            if (u.endsWith("/preview")) {
                return new Response(JSON.stringify(moveOutCase({ id: null, status: null, appliedPenalty: 3000, penaltyOverrideReason: null })), { status: 200 });
            }
            return new Response(JSON.stringify(current), { status: 200 });
        }
        if (u.endsWith("/move-out-case")) {
            return current ? new Response(JSON.stringify(current), { status: 200 }) : new Response(null, { status: 204 });
        }
        return new Response("{}", { status: 404 });
    }) as unknown as typeof fetch;
});
afterEach(() => { cleanup(); vi.restoreAllMocks(); });

const renderIt = (role: UserRole, userId = "someone-else", locale: "en" | "ar" = "en") => render(
    <NextIntlClientProvider locale={locale} messages={locale === "en" ? en : ar}>
        <MoveOutPanel leaseId="lease-1" endDate="2026-12-31" userRole={role} userId={userId} />
    </NextIntlClientProvider>);

describe("move-out panel", () => {
    it("shows the SOP's capture fields, the changed penalty's reason and the NOC answer", async () => {
        renderIt("ACCOUNTANT");
        const panel = await screen.findByTestId("moveout-case");
        expect(panel).toHaveTextContent("Tower A");
        expect(panel).toHaveTextContent("Test Tenant");
        expect(panel).toHaveTextContent("101");
        expect(screen.getByTestId("moveout-days")).toHaveTextContent("29");
        expect(screen.getByTestId("moveout-case-standard")).toHaveTextContent("3,000.00");
        expect(screen.getByTestId("moveout-case-applied")).toHaveTextContent("2,500.00");
        expect(screen.getByTestId("moveout-penalty-reason-shown")).toHaveTextContent("Long-standing tenant");
        expect(screen.getByTestId("moveout-net")).toHaveTextContent(en.MoveOut.debit);
        expect(screen.getByTestId("moveout-pdcs")).toHaveTextContent("9,000.00");
        expect(screen.getByTestId("moveout-noc-blockers")).toHaveTextContent(en.MoveOut.nocBlockers.MOVE_OUT_CASE_OPEN);
        expect(screen.getByTestId("moveout-docs-missing")).toHaveTextContent(en.MoveOut.docsWarning);
    });

    it("accounts approve someone else's case", async () => {
        renderIt("ACCOUNTANT", "checker");
        fireEvent.click(await screen.findByTestId("moveout-approve"));
        await waitFor(() => expect(posts.map(p => p.url)).toContain("/api/proxy/v1/move-out-cases/c1/approve"));
    });

    it("the submitter cannot approve their own case, and a property manager never can", async () => {
        renderIt("TENANT_ADMIN", "maker");
        expect(await screen.findByTestId("moveout-other-approver")).toBeInTheDocument();
        expect(screen.queryByTestId("moveout-approve")).toBeNull();
        cleanup();
        renderIt("PROPERTY_MANAGER", "checker");
        await screen.findByTestId("moveout-case");
        expect(screen.queryByTestId("moveout-approve")).toBeNull();
    });

    it("whoever drafted or last changed the figures cannot approve, even if someone else submitted", async () => {
        current = moveOutCase({ createdBy: "drafter", lastEditedBy: "editor", submittedBy: "maker" });
        renderIt("ACCOUNTANT", "drafter");
        expect(await screen.findByTestId("moveout-other-approver")).toBeInTheDocument();
        expect(screen.queryByTestId("moveout-approve")).toBeNull();
        cleanup();
        renderIt("ACCOUNTANT", "editor");
        expect(await screen.findByTestId("moveout-other-approver")).toBeInTheDocument();
        expect(screen.queryByTestId("moveout-approve")).toBeNull();
    });

    it("an earlier editor cannot approve or withdraw after someone else re-saved", async () => {
        current = moveOutCase({ createdBy: "maker", lastEditedBy: "pm", submittedBy: "pm", editorIds: ["maker", "early-editor", "pm"] });
        renderIt("ACCOUNTANT", "early-editor");
        expect(await screen.findByTestId("moveout-other-approver")).toBeInTheDocument();
        expect(screen.queryByTestId("moveout-approve")).toBeNull();
        expect(screen.queryByTestId("moveout-cancel")).toBeNull();
    });

    it("a submitted case is withdrawn only by accounts, with a reason", async () => {
        renderIt("PROPERTY_MANAGER", "checker");
        await screen.findByTestId("moveout-case");
        expect(screen.queryByTestId("moveout-cancel")).toBeNull();
        cleanup();
        renderIt("ACCOUNTANT", "maker");
        await screen.findByTestId("moveout-case");
        expect(screen.queryByTestId("moveout-cancel")).toBeNull();
        cleanup();
        renderIt("ACCOUNTANT", "checker");
        fireEvent.click(await screen.findByTestId("moveout-cancel"));
        expect(screen.getByTestId("moveout-cancel-confirm")).toBeDisabled();
        fireEvent.change(screen.getByTestId("moveout-cancel-reason"), { target: { value: "Tenant renewed" } });
        fireEvent.click(screen.getByTestId("moveout-cancel-confirm"));
        await waitFor(() => expect(posts.find(p => p.url === "/api/proxy/v1/move-out-cases/c1/cancel")?.body)
            .toEqual({ note: "Tenant renewed" }));
    });

    it("a requester cancels their own draft", async () => {
        current = moveOutCase({ status: "DRAFT", submittedBy: null });
        renderIt("PROPERTY_MANAGER", "maker");
        expect(await screen.findByTestId("moveout-cancel")).toBeInTheDocument();
    });

    it("a changed figure needs a reason before it saves", async () => {
        current = null;
        renderIt("PROPERTY_MANAGER");
        fireEvent.click(await screen.findByTestId("moveout-start"));
        fireEvent.change(screen.getByTestId("moveout-kind"), { target: { value: "EARLY_TERMINATION" } });
        fireEvent.change(screen.getByTestId("moveout-notice"), { target: { value: "2026-09-01" } });
        fireEvent.change(screen.getByTestId("moveout-date"), { target: { value: "2026-09-30" } });
        expect(await screen.findByTestId("moveout-standard-penalty", {}, { timeout: 2000 })).toHaveTextContent("3,000.00");
        fireEvent.change(screen.getByTestId("moveout-penalty"), { target: { value: "2500" } });
        expect(screen.getByTestId("moveout-penalty-reason-needed")).toBeInTheDocument();
        expect(screen.getByTestId("moveout-save")).toBeDisabled();
        fireEvent.change(screen.getByTestId("moveout-penalty-reason"), { target: { value: "Long-standing tenant" } });
        expect(screen.getByTestId("moveout-save")).toBeEnabled();
        fireEvent.click(screen.getByTestId("moveout-save"));
        await waitFor(() => expect(posts.some(p => p.url === "/api/proxy/v1/leases/lease-1/move-out-case")).toBe(true));
        const saved = posts.find(p => p.url === "/api/proxy/v1/leases/lease-1/move-out-case")!.body as Record<string, unknown>;
        expect(saved).toMatchObject({ kind: "EARLY_TERMINATION", appliedPenalty: 2500, penaltyOverrideReason: "Long-standing tenant" });
    });

    it("renders in Arabic", async () => {
        renderIt("ACCOUNTANT", "checker", "ar");
        expect(await screen.findByTestId("moveout-status")).toHaveTextContent(ar.MoveOut.statuses.SUBMITTED);
        expect(screen.getByTestId("moveout-approve")).toHaveTextContent(ar.MoveOut.approve);
    });
});

describe("move-out form helpers", () => {
    it("needs a reason only when the figure differs from the standard", () => {
        expect(needsReason("", 3000, "")).toBe(false);
        expect(needsReason("3000", 3000, "")).toBe(false);
        expect(needsReason("2500", 3000, "")).toBe(true);
        expect(needsReason("2500", 3000, "goodwill")).toBe(false);
    });

    it("a normal vacating sends no option and no pull-out figure", () => {
        const r = requestOf({
            kind: "NORMAL_VACATING", noticeDate: "2026-10-01", noticeChannel: "PHONE", requestedMoveOutDate: "2026-12-31",
            penaltyOption: "OPTION_B", appliedPenalty: "", penaltyOverrideReason: " ", appliedPullout: "10",
            pulloutOverrideReason: "", notes: "",
        });
        expect(r).toMatchObject({ penaltyOption: null, appliedPenalty: null, penaltyOverrideReason: null, appliedPullout: null });
    });
});
