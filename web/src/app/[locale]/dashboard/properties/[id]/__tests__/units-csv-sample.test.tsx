import { cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { NextIntlClientProvider } from "next-intl";
import en from "../../../../../../../messages/en.json";
import ar from "../../../../../../../messages/ar.json";

/**
 * Client demo 2026-12-01: the Units tab's CSV upload offers its sample again, and says
 * what the optional Building / ParkingSpots / DewaPremiseNo columns do.
 */

vi.mock("next/navigation", () => ({
    useParams: () => ({ id: "p1" }),
    useRouter: () => ({ push: vi.fn(), refresh: vi.fn() }),
    usePathname: () => "/en/dashboard/properties/p1",
    useSearchParams: () => new URLSearchParams(),
}));
vi.mock("@/i18n/routing", () => ({
    Link: ({ href, children, ...rest }: { href: string; children: React.ReactNode }) => <a href={href} {...rest}>{children}</a>,
    useRouter: () => ({ push: vi.fn() }),
}));
vi.mock("next-auth/react", () => ({ useSession: () => ({ data: { user: { role: "TENANT_ADMIN", name: "U", tenantId: "t1" } } }) }));

import PropertyDetailPage from "../page";

let requested: string[];
let templateStatus: number;

beforeEach(() => {
    requested = [];
    templateStatus = 200;
    global.fetch = vi.fn(async (input: RequestInfo | URL) => {
        const url = String(input);
        requested.push(url);
        if (url.endsWith("/v1/units/import/template")) {
            return new Response("Building,UnitNumber\n", { status: templateStatus });
        }
        const body = url.endsWith("/v1/properties/p1")
            ? { id: "p1", nameEn: "Sample Vista", emirate: "DUBAI", type: "RESIDENTIAL" }
            : [];
        return new Response(JSON.stringify(body), { status: 200 });
    }) as unknown as typeof fetch;
    URL.createObjectURL = vi.fn(() => "blob:sample");
    URL.revokeObjectURL = vi.fn();
});
afterEach(() => { cleanup(); vi.restoreAllMocks(); });

async function openUpload(messages: typeof en, locale = "en") {
    render(<NextIntlClientProvider locale={locale} messages={messages}><PropertyDetailPage /></NextIntlClientProvider>);
    fireEvent.click(await screen.findByRole("button", { name: messages.MasterData.tabUnits }));
    fireEvent.click(await screen.findByText(messages.MasterData.bulkUploadCsv));
}

describe("Units tab — sample CSV", () => {
    it("offers the sample next to the upload, names every column and downloads it", async () => {
        const click = vi.spyOn(HTMLAnchorElement.prototype, "click").mockImplementation(() => {});
        await openUpload(en);
        const link = await screen.findByTestId("units-download-sample");
        expect(link).toHaveTextContent(en.MasterData.downloadSampleCsv);
        expect(screen.getByText(/Building, UnitNumber, UnitType, Size, AreaUnit, ExpectedRent, Status, ParkingSpots, DewaPremiseNo/))
            .toBeInTheDocument();
        expect(screen.getByTestId("units-csv-help")).toHaveTextContent(en.MasterData.unitCsvHelp);

        fireEvent.click(link);
        await waitFor(() => expect(click).toHaveBeenCalled());
        expect(requested).toContain("/api/proxy/v1/units/import/template");
    });

    it("says so when the sample cannot be downloaded", async () => {
        templateStatus = 500;
        await openUpload(en);
        fireEvent.click(await screen.findByTestId("units-download-sample"));
        expect(await screen.findByRole("alert")).toHaveTextContent(en.MasterData.templateDownloadFailed);
    });

    it("reads in Arabic", async () => {
        await openUpload(ar as typeof en, "ar");
        expect(await screen.findByTestId("units-download-sample")).toHaveTextContent(ar.MasterData.downloadSampleCsv);
        expect(screen.getByTestId("units-csv-help")).toHaveTextContent(ar.MasterData.unitCsvHelp);
    });
});
