import { cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { NextIntlClientProvider } from "next-intl";

import en from "../../../../messages/en.json";
import ar from "../../../../messages/ar.json";
import { ContractPackDownload, packFileName } from "../ContractPackDownload";

/**
 * Client, 5 Dec 2026: "Download all" fetches the contract pack — one PDF — from
 * GET /leases/{id}/contract-pack, and says so when it cannot.
 */
let status: number;
let urls: string[];
let disposition: string | null;

beforeEach(() => {
    status = 200;
    urls = [];
    disposition = 'attachment; filename="contract-pack-77.pdf"';
    global.fetch = vi.fn(async (url: unknown) => {
        urls.push(String(url));
        return new Response(status === 200 ? new Blob(["%PDF-1.7"], { type: "application/pdf" }) : "{}", {
            status,
            headers: status === 200 && disposition ? { "Content-Disposition": disposition } : {},
        });
    }) as unknown as typeof fetch;
    URL.createObjectURL = vi.fn(() => "blob:pack");
    URL.revokeObjectURL = vi.fn();
});
afterEach(() => { cleanup(); vi.restoreAllMocks(); });

const renderIt = (locale: "en" | "ar" = "en") => render(
    <NextIntlClientProvider locale={locale} messages={locale === "en" ? en : ar}>
        <ContractPackDownload leaseId="lease-1234567890" />
    </NextIntlClientProvider>);

describe("contract pack download", () => {
    it("downloads the pack as one PDF from the pack endpoint, under the server's file name", async () => {
        const names: string[] = [];
        const click = vi.spyOn(HTMLAnchorElement.prototype, "click")
            .mockImplementation(function (this: HTMLAnchorElement) { names.push(this.download); });
        renderIt();
        const button = screen.getByTestId("download-contract-pack");
        expect(button).toHaveTextContent(en.ContractDocuments.downloadPack);

        fireEvent.click(button);
        await waitFor(() => expect(click).toHaveBeenCalled());
        expect(urls).toEqual(["/api/proxy/v1/leases/lease-1234567890/contract-pack"]);
        expect(names).toEqual(["contract-pack-77.pdf"]);
        expect(screen.queryByRole("alert")).toBeNull();
    });

    it("falls back to the lease id when the server names no file, and never takes a path", () => {
        expect(packFileName(null)).toBeNull();
        expect(packFileName('attachment; filename="contract-pack-DRAFT.pdf"')).toBe("contract-pack-DRAFT.pdf");
        expect(packFileName('attachment; filename="../x.pdf"')).toBeNull();
    });

    it("says so in Arabic when the pack cannot be produced", async () => {
        status = 500;
        renderIt("ar");
        expect(screen.getByTestId("download-contract-pack")).toHaveTextContent(ar.ContractDocuments.downloadPack);

        fireEvent.click(screen.getByTestId("download-contract-pack"));
        expect(await screen.findByRole("alert")).toHaveTextContent(ar.ContractDocuments.downloadPackFailed);
    });
});
