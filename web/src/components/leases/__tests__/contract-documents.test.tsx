import { cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { NextIntlClientProvider } from "next-intl";

import en from "../../../../messages/en.json";
import ar from "../../../../messages/ar.json";
import { ContractDocuments } from "../ContractDocuments";

/**
 * Executed copy at posting (Kunal, 2026-09-28): the lease's documents list the
 * signed contract and the executed copy; an admin can issue a missing copy.
 */
let docs: Array<{ id: string; type: string; createdAt: string; reference?: string }>;
let posts: string[];
let issueStatus: number;

beforeEach(() => {
    docs = [{ id: "d1", type: "CONTRACT", createdAt: "2026-04-01T08:00:00Z" }];
    posts = [];
    issueStatus = 200;
    global.fetch = vi.fn(async (url: unknown, init?: RequestInit) => {
        const u = String(url);
        if (init?.method === "POST") {
            posts.push(u);
            if (issueStatus === 200) docs = [...docs, { id: "d2", type: "EXECUTED_COPY", createdAt: "2026-04-02T08:00:00Z" }];
            return new Response("{}", { status: issueStatus });
        }
        return new Response(JSON.stringify(docs), { status: 200 });
    }) as unknown as typeof fetch;
});
afterEach(() => { cleanup(); vi.restoreAllMocks(); });

const renderIt = (canIssue: boolean, locale: "en" | "ar" = "en") => render(
    <NextIntlClientProvider locale={locale} messages={locale === "en" ? en : ar}>
        <ContractDocuments leaseId="lease-1" canIssue={canIssue} />
    </NextIntlClientProvider>);

describe("contract documents", () => {
    it("lists the executed copy first, then the signed contract", async () => {
        docs = [...docs, { id: "d2", type: "EXECUTED_COPY", createdAt: "2026-04-02T08:00:00Z" },
            { id: "d3", type: "ADDENDUM", createdAt: "2026-05-01T08:00:00Z" }];
        renderIt(false);
        await screen.findByTestId("contract-documents");
        const rows = screen.getAllByRole("listitem");
        expect(rows).toHaveLength(2);
        expect(rows[0]).toHaveTextContent(en.ContractDocuments.executedCopy);
        expect(rows[1]).toHaveTextContent(en.ContractDocuments.signedContract);
        expect(screen.queryByTestId("issue-executed-copy")).toBeNull();
    });

    it("lists an issued NOC with the contract's documents", async () => {
        docs = [...docs, { id: "d4", type: "NOC", createdAt: "2027-02-22T08:00:00Z" }];
        renderIt(false);
        expect(await screen.findByTestId("contract-doc-NOC")).toHaveTextContent(en.ContractDocuments.noc);
    });

    it("lists each additional bay's parking contract under its number and bay (changeset 219)", async () => {
        docs = [...docs, { id: "d6", type: "PARKING_CONTRACT", createdAt: "2027-03-01T08:00:00Z", reference: "12-P1 · B-07" }];
        renderIt(false);
        expect(await screen.findByTestId("contract-doc-PARKING_CONTRACT")).toHaveTextContent("Parking contract 12-P1 · B-07");
    });

    it("lists a revoked NOC under its own label", async () => {
        docs = [...docs, { id: "d5", type: "NOC_REVOKED", createdAt: "2027-03-01T08:00:00Z" }];
        renderIt(false);
        expect(await screen.findByTestId("contract-doc-NOC_REVOKED")).toHaveTextContent(en.ContractDocuments.nocRevoked);
    });

    it("an admin issues a missing executed copy and sees it listed", async () => {
        renderIt(true);
        fireEvent.click(await screen.findByTestId("issue-executed-copy"));
        await waitFor(() => expect(screen.getByTestId("contract-doc-EXECUTED_COPY")).toBeInTheDocument());
        expect(posts).toEqual(["/api/proxy/v1/leases/lease-1/executed-copy"]);
        expect(screen.queryByTestId("issue-executed-copy")).toBeNull();
    });

    it("says why when no copy is due (Arabic)", async () => {
        issueStatus = 409;
        renderIt(true, "ar");
        fireEvent.click(await screen.findByTestId("issue-executed-copy"));
        expect(await screen.findByRole("alert")).toHaveTextContent(ar.ContractDocuments.notDue);
        expect(screen.getByText(ar.ContractDocuments.signedContract)).toBeInTheDocument();
    });

    it("calls an unsigned contract just 'Contract' (R3 minor 4)", async () => {
        render(<NextIntlClientProvider locale="ar" messages={ar}>
            <ContractDocuments leaseId="lease-1" canIssue={false} leaseStatus="PENDING_SIGNATURE" />
        </NextIntlClientProvider>);
        expect(await screen.findByTestId("contract-doc-CONTRACT")).toHaveTextContent(ar.ContractDocuments.contract);
        expect(screen.queryByText(ar.ContractDocuments.signedContract)).toBeNull();
    });

    it("shows nothing before a contract exists to someone who cannot save one", async () => {
        docs = [];
        const { container } = renderIt(false);
        await waitFor(() => expect(global.fetch).toHaveBeenCalled());
        expect(container).toBeEmptyDOMElement();
    });

    // 27 Nov (owner): a signed lease with no saved contract can be frozen as it stands.
    it("an admin saves the contract of a signed lease that has none", async () => {
        docs = [];
        global.fetch = vi.fn(async (url: unknown, init?: RequestInit) => {
            const u = String(url);
            if (init?.method === "POST") {
                posts.push(u);
                docs = [{ id: "d9", type: "CONTRACT", createdAt: "2026-11-27T08:00:00Z" }];
                return new Response("{}", { status: 200 });
            }
            return new Response(JSON.stringify(docs), { status: 200 });
        }) as unknown as typeof fetch;
        renderIt(true);
        expect(await screen.findByTestId("save-signed-hint")).toHaveTextContent("Save it now");
        fireEvent.click(screen.getByTestId("save-signed-contract"));
        expect(await screen.findByTestId("contract-doc-CONTRACT")).toHaveTextContent("Signed contract");
        expect(posts).toEqual(["/api/proxy/v1/leases/lease-1/contract/save-signed"]);
        expect(screen.queryByTestId("save-signed-contract")).toBeNull();
    });

    /**
     * Break-it R4 layout4 F1 / brand4 F3: a download that failed (404 on an
     * unreadable file, a 5xx, the network) did nothing at all — no file, no word.
     */
    it.each([["en", en], ["ar", ar]] as const)("says so when a download fails (%s)", async (locale, messages) => {
        global.fetch = vi.fn(async (url: unknown) => {
            const u = String(url);
            if (u.includes("/download")) return new Response(JSON.stringify({ message: "x" }), { status: 404 });
            return new Response(JSON.stringify(docs), { status: 200 });
        }) as unknown as typeof fetch;
        renderIt(false, locale);
        fireEvent.click(await screen.findByRole("button", { name: new RegExp(messages.ContractDocuments.download) }));
        expect(await screen.findByRole("alert")).toHaveTextContent(messages.ContractDocuments.downloadFailed);
    });

    it("says so when the network drops mid-download", async () => {
        global.fetch = vi.fn(async (url: unknown) => {
            if (String(url).includes("/download")) throw new TypeError("Failed to fetch");
            return new Response(JSON.stringify(docs), { status: 200 });
        }) as unknown as typeof fetch;
        renderIt(false);
        fireEvent.click(await screen.findByRole("button", { name: new RegExp(en.ContractDocuments.download) }));
        expect(await screen.findByRole("alert")).toHaveTextContent(en.ContractDocuments.downloadFailed);
    });

    /**
     * tutorials/bugs/11: Preview -> Confirm & Save generated the contract, but the
     * list was fetched once per lease id and stayed empty until a reload. The page
     * passes a key that moves with the lease (status, version, contract number); a
     * new key fetches again.
     */
    it("fetches again when the lease moves, so a generated contract appears without a reload", async () => {
        docs = [];
        const view = (key: string) => (
            <NextIntlClientProvider locale="en" messages={en}>
                <ContractDocuments leaseId="lease-1" canIssue={false} leaseStatus="DRAFT" refreshKey={key} />
            </NextIntlClientProvider>);
        const { rerender } = render(view("DRAFT-1"));
        await waitFor(() => expect(global.fetch).toHaveBeenCalledTimes(1));
        expect(screen.queryByTestId("contract-documents")).toBeNull();

        docs = [{ id: "d1", type: "CONTRACT", createdAt: "2026-09-29T08:00:00Z" }];
        rerender(view("PENDING_SIGNATURE-2"));
        expect(await screen.findByTestId("contract-doc-CONTRACT")).toBeInTheDocument();
    });
});
