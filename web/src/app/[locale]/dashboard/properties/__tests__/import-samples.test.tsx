import { cleanup, fireEvent, render, screen } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { NextIntlClientProvider } from "next-intl";
import en from "../../../../../../messages/en.json";

/**
 * Client demo 2026-12-01: Add to Portfolio keeps a downloadable sample beside the upload.
 */
vi.mock("@/i18n/routing", () => ({
    Link: ({ href, children, ...rest }: { href: string; children: React.ReactNode }) => <a href={href} {...rest}>{children}</a>,
}));
vi.mock("next-auth/react", () => ({ useSession: () => ({ data: { user: { role: "TENANT_ADMIN" } } }) }));
vi.mock("@/components/ui/Pagination", () => ({ Pagination: () => null }));
import PropertiesPage from "../page";

let requested: string[];
beforeEach(() => {
    requested = [];
    global.fetch = vi.fn(async (input: RequestInfo | URL) => {
        requested.push(String(input));
        return { ok: true, status: 200, json: async () => [], text: async () => "[]", blob: async () => new Blob(["x"]) };
    }) as unknown as typeof fetch;
    URL.createObjectURL = vi.fn(() => "blob:sample");
    URL.revokeObjectURL = vi.fn();
    vi.spyOn(HTMLAnchorElement.prototype, "click").mockImplementation(() => {});
});
afterEach(() => { cleanup(); vi.restoreAllMocks(); });

const renderPage = () => render(<NextIntlClientProvider locale="en" messages={en}><PropertiesPage /></NextIntlClientProvider>);

describe("Add to Portfolio — sample", () => {
    it("the portfolio import offers its workbook template", async () => {
        renderPage();
        await screen.findByTestId("properties-more-menu");
        fireEvent.click(screen.getByTestId("properties-more"));
        fireEvent.click(screen.getByTestId("properties-import-portfolio"));
        fireEvent.click(await screen.findByText(en.MasterData.downloadTemplate));
        await vi.waitFor(() => expect(requested).toContain("/api/proxy/v1/import/portfolio/template"));
    });
});
