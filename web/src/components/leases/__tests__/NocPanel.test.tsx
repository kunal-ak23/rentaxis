import { cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { NextIntlClientProvider } from "next-intl";

import en from "../../../../messages/en.json";
import ar from "../../../../messages/ar.json";
import NocPanel from "../NocPanel";
import type { UserRole } from "@/lib/rbac";
import type { NocBlocker, NocEligibility, NocRequest } from "@/lib/api/noc";

/**
 * The contract's NOC panel (final settlement brief, 4 Dec 2026): the eligibility alert or
 * "Request NOC"; then Check / Approve / Reject only for the right person; download once issued.
 */
const pendingCheques: NocBlocker = {
    code: "PENDING_CHEQUES", message: "2 cheques pending: #123 (15/01/2027) AED 10,000.00, #124 (15/04/2027) AED 10,000.00",
    amount: 20000, args: { count: 2, amount: "20,000.00", detail: "" },
    items: [
        { id: "c1", reference: "#123", date: "2027-01-15", amount: 10000, mode: "PDC", status: "REGISTERED", description: null },
        { id: "c2", reference: "#124", date: "2027-04-15", amount: 10000, mode: "PDC", status: "REGISTERED", description: null },
    ],
};
const balance: NocBlocker = {
    code: "BALANCE_OUTSTANDING", message: "Balance AED 2,500.00 outstanding", amount: 2500,
    args: { amount: "2,500.00" }, items: [],
};

const request = (over: Partial<NocRequest> = {}): NocRequest => ({
    id: "n1", leaseId: "lease-1", contractNumber: "GLA/12", renterName: "Test Renter", renterNameAr: null,
    propertyId: "p1", propertyName: "Marina", unitNumber: "101", status: "REQUESTED", reason: "TERMINATION",
    moveOutDate: "2027-02-15", notes: null, requestedBy: "maker", requestedByName: "Maya", requestedAt: "2027-02-20T08:00:00Z",
    checkedBy: null, checkedByName: null, checkedAt: null, checkNote: null,
    approvedBy: null, approvedByName: null, approvedAt: null,
    rejectedBy: null, rejectedByName: null, rejectedAt: null, rejectedStage: null, rejectionReason: null,
    nocNumber: null, issuedOn: null, documentId: null, ...over,
});

let eligibility: NocEligibility;
let history: NocRequest[];
let posts: Array<{ url: string; body: unknown }>;
let postResponse: { status: number; body: unknown };

beforeEach(() => {
    eligibility = { leaseId: "lease-1", eligible: true, blockers: [], receivableBalance: -5239.73,
        suggestedReason: "TERMINATION", suggestedMoveOutDate: "2027-02-15", current: null };
    history = [];
    posts = [];
    postResponse = { status: 200, body: request() };
    global.fetch = vi.fn(async (url: unknown, init?: RequestInit) => {
        const u = String(url);
        if (init?.method === "POST") {
            posts.push({ url: u, body: init.body ? JSON.parse(String(init.body)) : undefined });
            return new Response(JSON.stringify(postResponse.body), { status: postResponse.status });
        }
        if (u.endsWith("/noc/eligibility")) return new Response(JSON.stringify(eligibility), { status: 200 });
        if (u.endsWith("/noc")) return new Response(JSON.stringify(history), { status: 200 });
        return new Response("{}", { status: 404 });
    }) as unknown as typeof fetch;
});
afterEach(() => { cleanup(); vi.restoreAllMocks(); });

const renderIt = (role: UserRole, userId = "someone-else", locale: "en" | "ar" = "en") => render(
    <NextIntlClientProvider locale={locale} messages={locale === "en" ? en : ar}>
        <NocPanel leaseId="lease-1" userRole={role} userId={userId} />
    </NextIntlClientProvider>);

describe("NOC panel", () => {
    it("alerts with the reasons and amounts instead of offering a request while something is owed", async () => {
        eligibility = { ...eligibility, eligible: false, blockers: [balance, pendingCheques], receivableBalance: 2500 };
        renderIt("PROPERTY_MANAGER");
        const alert = await screen.findByTestId("noc-blocked");
        expect(alert).toHaveTextContent(en.Noc.blockedTitle);
        expect(screen.getByTestId("noc-blocker-BALANCE_OUTSTANDING")).toHaveTextContent("Balance AED 2,500.00 outstanding");
        const cheques = screen.getByTestId("noc-blocker-PENDING_CHEQUES");
        expect(cheques).toHaveTextContent("2 cheques pending");
        expect(cheques).toHaveTextContent("#123 · 15/01/2027");
        expect(cheques).toHaveTextContent("#124 · 15/04/2027");
        expect(screen.queryByTestId("noc-request")).toBeNull();
        expect(screen.getByTestId("noc-refresh")).toBeInTheDocument();
    });

    it("shows the alert in Arabic", async () => {
        eligibility = { ...eligibility, eligible: false, blockers: [pendingCheques] };
        renderIt("TENANT_ADMIN", "x", "ar");
        expect(await screen.findByTestId("noc-blocked")).toHaveTextContent(ar.Noc.blockedTitle);
        expect(screen.getByTestId("noc-blocker-PENDING_CHEQUES")).toHaveTextContent("شيكان معلقان");
    });

    it("offers Request NOC when clear, with the suggested reason and date, and a credit is only a note", async () => {
        renderIt("PROPERTY_MANAGER");
        expect(await screen.findByTestId("noc-eligible")).toHaveTextContent(en.Noc.eligible);
        expect(screen.getByTestId("noc-credit")).toHaveTextContent("5,239.73");
        fireEvent.click(screen.getByTestId("noc-request"));
        expect((screen.getByTestId("noc-reason") as HTMLSelectElement).value).toBe("TERMINATION");
        expect((screen.getByTestId("noc-move-out") as HTMLInputElement).value).toBe("2027-02-15");
        eligibility = { ...eligibility, current: request() };
        fireEvent.click(screen.getByTestId("noc-submit"));
        await waitFor(() => expect(posts).toHaveLength(1));
        expect(posts[0]).toEqual({ url: "/api/proxy/v1/leases/lease-1/noc",
            body: { reason: "TERMINATION", moveOutDate: "2027-02-15", notes: null } });
        expect(await screen.findByTestId("noc-requested")).toHaveTextContent(en.Noc.waitingCheck);
    });

    it("a role that cannot request sees the state but no button", async () => {
        renderIt("TENANT_USER");
        await screen.findByTestId("noc-eligible");
        expect(screen.queryByTestId("noc-request")).toBeNull();
    });

    it("lists the server's reasons when the request is refused at the gate", async () => {
        postResponse = { status: 400, body: { error: true, code: "noc.blocked", message: "The NOC cannot be requested",
            args: { step: "requested", blockers: [balance] } } };
        renderIt("TENANT_ADMIN");
        fireEvent.click(await screen.findByTestId("noc-request"));
        fireEvent.click(screen.getByTestId("noc-submit"));
        const refusal = await screen.findByTestId("noc-refusal");
        expect(refusal).toHaveTextContent("Balance AED 2,500.00 outstanding");
    });

    it("the requester cannot check their own request; a checker can check or reject", async () => {
        eligibility = { ...eligibility, current: request() };
        const first = renderIt("ACCOUNTANT", "maker");
        expect(await screen.findByTestId("noc-not-yours")).toHaveTextContent(en.Noc.notYours);
        expect(screen.queryByTestId("noc-check")).toBeNull();
        first.unmount();

        renderIt("ACCOUNTANT", "checker");
        fireEvent.click(await screen.findByTestId("noc-check"));
        await waitFor(() => expect(posts.map(p => p.url)).toEqual(["/api/proxy/v1/noc-requests/n1/check"]));
    });

    it("a property manager cannot check", async () => {
        eligibility = { ...eligibility, current: request() };
        renderIt("PROPERTY_MANAGER", "other");
        await screen.findByTestId("noc-requested");
        expect(screen.queryByTestId("noc-check")).toBeNull();
        expect(screen.queryByTestId("noc-reject")).toBeNull();
    });

    it("rejecting needs a reason", async () => {
        eligibility = { ...eligibility, current: request() };
        renderIt("TENANT_ADMIN", "admin");
        fireEvent.click(await screen.findByTestId("noc-reject"));
        const confirm = screen.getByTestId("noc-reject-confirm") as HTMLButtonElement;
        expect(confirm.disabled).toBe(true);
        fireEvent.change(screen.getByLabelText(en.Noc.rejectReason), { target: { value: "Keys not returned" } });
        expect(confirm.disabled).toBe(false);
        fireEvent.click(confirm);
        await waitFor(() => expect(posts).toEqual([{ url: "/api/proxy/v1/noc-requests/n1/reject", body: { note: "Keys not returned" } }]));
    });

    it("approval is offered to an admin who neither requested nor checked, and not to the checker", async () => {
        eligibility = { ...eligibility, current: request({ status: "CHECKED", checkedBy: "checker", checkedByName: "Chen",
            checkedAt: "2027-02-21T08:00:00Z" }) };
        const asChecker = renderIt("TENANT_ADMIN", "checker");
        expect(await screen.findByTestId("noc-checked")).toHaveTextContent(en.Noc.waitingApproval);
        expect(screen.getByTestId("noc-trail")).toHaveTextContent("Checked by Chen");
        expect(screen.queryByTestId("noc-approve")).toBeNull();
        expect(screen.getByTestId("noc-not-yours")).toBeInTheDocument();
        asChecker.unmount();

        const asAccountant = renderIt("ACCOUNTANT", "third");
        await screen.findByTestId("noc-checked");
        expect(screen.queryByTestId("noc-approve")).toBeNull();
        asAccountant.unmount();

        renderIt("TENANT_ADMIN", "approver");
        fireEvent.click(await screen.findByTestId("noc-approve"));
        await waitFor(() => expect(posts.map(p => p.url)).toEqual(["/api/proxy/v1/noc-requests/n1/approve"]));
    });

    it("says who must act when the server refuses the same person twice", async () => {
        eligibility = { ...eligibility, current: request({ status: "CHECKED", checkedBy: "checker" }) };
        postResponse = { status: 400, body: { error: true, code: "noc.approverIsChecker", message: "x", args: {} } };
        renderIt("TENANT_ADMIN", "approver");
        fireEvent.click(await screen.findByTestId("noc-approve"));
        expect(await screen.findByTestId("noc-error")).toHaveTextContent(en.Noc.errors.approverIsChecker);
    });

    it("an issued NOC shows its number and downloads", async () => {
        eligibility = { ...eligibility, current: request({ status: "APPROVED", nocNumber: "NOC-27/4", issuedOn: "2027-02-22",
            checkedBy: "checker", checkedByName: "Chen", checkedAt: "2027-02-21T08:00:00Z",
            approvedBy: "approver", approvedByName: "Amal", approvedAt: "2027-02-22T08:00:00Z", documentId: "doc-1" }) };
        renderIt("PROPERTY_MANAGER");
        expect(await screen.findByTestId("noc-issued")).toHaveTextContent("NOC-27/4 issued on");
        expect(screen.getByTestId("noc-trail")).toHaveTextContent("Approved by Amal");
        expect(screen.getByTestId("noc-download")).toBeInTheDocument();
    });

    it("an issued NOC offers the security letter beside the certificate; no other state does", async () => {
        eligibility = { ...eligibility, current: request({ status: "APPROVED", nocNumber: "NOC-27/4", issuedOn: "2027-02-22",
            checkedBy: "checker", approvedBy: "approver", documentId: "doc-1" }) };
        const issued = renderIt("PROPERTY_MANAGER");
        expect(await screen.findByTestId("noc-security-letter")).toHaveTextContent(en.Noc.securityLetter);
        expect(screen.getByTestId("noc-download")).toBeInTheDocument();
        issued.unmount();

        // Waiting for approval: neither the certificate nor the letter.
        eligibility = { ...eligibility, current: request({ status: "CHECKED", checkedBy: "checker" }) };
        const waiting = renderIt("TENANT_ADMIN", "admin");
        await screen.findByTestId("noc-checked");
        expect(screen.queryByTestId("noc-security-letter")).toBeNull();
        waiting.unmount();

        // Revoked: the contract is free to ask again, and there is no letter.
        eligibility = { ...eligibility, current: null };
        history = [request({ status: "REVOKED", nocNumber: "NOC-27/4", revokedByName: "Amal",
            revokedAt: "2027-03-01T08:00:00Z", revocationReason: "Wrong move-out date" })];
        renderIt("TENANT_ADMIN", "admin");
        await screen.findByTestId("noc-last-revoked");
        expect(screen.queryByTestId("noc-security-letter")).toBeNull();
    });

    it("the security letter button fetches the letter, not the certificate", async () => {
        eligibility = { ...eligibility, current: request({ status: "APPROVED", nocNumber: "NOC-27/4", issuedOn: "2027-02-22",
            checkedBy: "checker", approvedBy: "approver", documentId: "doc-1" }) };
        renderIt("ACCOUNTANT");
        const calls: string[] = [];
        const inner = global.fetch;
        global.fetch = vi.fn(async (url: unknown, init?: RequestInit) => {
            if (String(url).includes("/security-letter")) {
                calls.push(String(url));
                return new Response("%PDF-", { status: 200, headers: {
                    "Content-Disposition": 'attachment; filename="NOC-security-letter-2027-02-003.pdf"' } });
            }
            return inner(url as string, init);
        }) as unknown as typeof fetch;
        const names: string[] = [];
        const click = HTMLAnchorElement.prototype.click;
        HTMLAnchorElement.prototype.click = function (this: HTMLAnchorElement) { names.push(this.download); };
        URL.createObjectURL = vi.fn(() => "blob:x");
        URL.revokeObjectURL = vi.fn();
        try {
            fireEvent.click(await screen.findByTestId("noc-security-letter"));
            await waitFor(() => expect(calls).toEqual(["/api/proxy/v1/noc-requests/n1/security-letter"]));
            await waitFor(() => expect(names).toEqual(["NOC-security-letter-2027-02-003.pdf"]));
        } finally {
            HTMLAnchorElement.prototype.click = click;
        }
    });

    it("an admin revokes an issued NOC with a reason; a property manager cannot", async () => {
        const approved = request({ status: "APPROVED", nocNumber: "NOC-27/4", issuedOn: "2027-02-22",
            checkedBy: "checker", approvedBy: "approver", documentId: "doc-1" });
        eligibility = { ...eligibility, current: approved };
        const asManager = renderIt("PROPERTY_MANAGER");
        await screen.findByTestId("noc-issued");
        expect(screen.queryByTestId("noc-revoke")).toBeNull();
        asManager.unmount();

        renderIt("TENANT_ADMIN", "admin");
        fireEvent.click(await screen.findByTestId("noc-revoke"));
        const confirm = screen.getByTestId("noc-revoke-confirm") as HTMLButtonElement;
        expect(confirm.disabled).toBe(true);
        fireEvent.change(screen.getByLabelText(en.Noc.revokeReason), { target: { value: "Wrong move-out date" } });
        fireEvent.click(confirm);
        await waitFor(() => expect(posts).toEqual([{ url: "/api/proxy/v1/noc-requests/n1/revoke",
            body: { note: "Wrong move-out date" } }]));
    });

    it("shows the revoked NOC and offers a new request", async () => {
        history = [request({ status: "REVOKED", nocNumber: "NOC-27/4", revokedByName: "Amal",
            revokedAt: "2027-03-01T08:00:00Z", revocationReason: "Wrong move-out date" })];
        renderIt("PROPERTY_MANAGER");
        const note = await screen.findByTestId("noc-last-revoked");
        expect(note).toHaveTextContent("NOC-27/4 was revoked by Amal");
        expect(note).toHaveTextContent("Wrong move-out date. You can request a new NOC");
        expect(screen.getByTestId("noc-request")).toBeInTheDocument();
    });

    it("names the tenant's other contracts that owe, in Arabic too", async () => {
        const other: NocBlocker = { code: "OTHER_CONTRACTS", message: "1 other contract of this tenant owes money: GLA/13 · Unit 102 (balance AED 7,510.27)",
            amount: 7510.27, args: { count: 1, amount: "7,510.27", detail: "" },
            items: [{ id: "l2", reference: "GLA/13 · Unit 102", date: null, amount: 7510.27, mode: null, status: "TERMINATED",
                description: "balance AED 7,510.27; 1 bounced cheque not replaced", bounced: 1, balanceUnknown: false },
                { id: "l3", reference: "GLA/14 · Unit 103", date: null, amount: null, mode: null, status: "ACTIVE",
                description: "balance cannot be checked (receivable not mapped)", bounced: 0, balanceUnknown: true }] };
        eligibility = { ...eligibility, eligible: false, blockers: [other] };
        const enView = renderIt("TENANT_ADMIN");
        const li = await screen.findByTestId("noc-blocker-OTHER_CONTRACTS");
        expect(li).toHaveTextContent("1 other contract of this tenant owes money");
        const lines = screen.getAllByTestId("noc-other-contract");
        expect(lines[0]).toHaveTextContent("GLA/13 · Unit 102: Balance AED 7,510.27 outstanding; 1 bounced cheque not replaced");
        expect(lines[1]).toHaveTextContent("GLA/14 · Unit 103: balance cannot be checked (rent receivable account not set up)");
        expect(li).not.toHaveTextContent("null");
        enView.unmount();
        renderIt("TENANT_ADMIN", "x", "ar");
        expect(await screen.findByTestId("noc-blocker-OTHER_CONTRACTS")).toHaveTextContent("عقد آخر لهذا المستأجر");
        expect(screen.getAllByTestId("noc-other-contract")[0]).toHaveTextContent("شيك مرتجع");
    });

    it("a manager sees a contract in a building they do not manage only as a count, in Arabic too", async () => {
        const other: NocBlocker = { code: "OTHER_CONTRACTS",
            message: "2 other contracts of this tenant owe money: GLA/13 · Unit 102 (1 bounced cheque not replaced), 1 other contract in a building you do not manage owes money",
            amount: 0, args: { count: 2, amount: "0.00", detail: "" },
            items: [{ id: "l2", reference: "GLA/13 · Unit 102", date: null, amount: null, mode: null, status: "ACTIVE",
                description: "1 bounced cheque not replaced", bounced: 1, balanceUnknown: false },
                { id: null, reference: null, date: null, amount: null, mode: null, status: null,
                description: "1 other contract in a building you do not manage owes money", redactedCount: 1 }] };
        eligibility = { ...eligibility, eligible: false, blockers: [other] };
        const enView = renderIt("PROPERTY_MANAGER");
        const li = await screen.findByTestId("noc-blocker-OTHER_CONTRACTS");
        expect(li).toHaveTextContent("2 other contracts of this tenant owe money");
        expect(screen.getAllByTestId("noc-other-contract")).toHaveLength(1);
        expect(screen.getByTestId("noc-other-elsewhere")).toHaveTextContent(/^1 other contract in a building you do not manage owes money$/);
        expect(li).not.toHaveTextContent("null");
        enView.unmount();
        renderIt("PROPERTY_MANAGER", "x", "ar");
        expect(await screen.findByTestId("noc-other-elsewhere")).toHaveTextContent("عقد آخر في مبنى لا تديره عليه مبالغ مستحقة");
    });

    it("shows the last rejection with its reason before a new request", async () => {
        history = [request({ status: "REJECTED", rejectedByName: "Chen", rejectedAt: "2027-02-21T08:00:00Z",
            rejectionReason: "Keys not returned", rejectedStage: "REQUESTED" })];
        renderIt("PROPERTY_MANAGER");
        expect(await screen.findByTestId("noc-last-rejected")).toHaveTextContent("Keys not returned");
        expect(screen.getByTestId("noc-request")).toBeInTheDocument();
    });
});
