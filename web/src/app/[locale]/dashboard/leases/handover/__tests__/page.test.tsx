import { cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
vi.mock("next-intl", async () => (await import("@/test/intlMock")).englishIntl());
const h = vi.hoisted(() => ({ query: "" }));
vi.mock("next/navigation", () => ({ useSearchParams: () => new URLSearchParams(h.query) }));
vi.mock("@/i18n/routing", () => ({
    Link: ({ href, children, ...rest }: { href: string; children: React.ReactNode }) => <a href={href} {...rest}>{children}</a>,
}));
vi.mock("@/components/finance/useNameLookup", () => ({
    useNameLookup: () => ({ options: [{ id: "p1", label: "Marina" }], loading: false }),
}));
vi.mock("@/lib/api/handover", async () => {
    const actual = await vi.importActual<typeof import("@/lib/api/handover")>("@/lib/api/handover");
    return { ...actual, handoverApi: { get: vi.fn(), list: vi.fn(), advance: vi.fn(), returnFile: vi.fn() } };
});
import { handoverApi, type HandoverRow } from "@/lib/api/handover";
import ContractFilesPage from "../page";

const list = handoverApi.list as unknown as ReturnType<typeof vi.fn>;
const row = (id: string, stage: HandoverRow["stage"]): HandoverRow => ({
    leaseId: id, contractNumber: `GLA/${id}`, leaseStatus: "ACTIVE", renterName: `Tenant ${id}`, renterNameAr: null,
    unitNumber: `U-${id}`, propertyId: "p1", propertyName: "Marina", propertyNameAr: null,
    startDate: "2026-10-01", endDate: "2027-09-30", postedAt: "2026-09-20T08:00:00Z", stage, stageSince: null,
});
const page = (content: unknown[]) => ({ content, totalElements: content.length, totalPages: 1, number: 0, size: 25 });

beforeEach(() => {
    h.query = "";
    list.mockReset();
    list.mockResolvedValue(page([row("1", "WITH_LEASING")]));
});
afterEach(cleanup);

describe("contract files page", () => {
    it("opens on With leasing and links each row to the contract's handover panel", async () => {
        render(<ContractFilesPage />);
        const link = await screen.findByRole("link", { name: "GLA/1" });
        expect(link).toHaveAttribute("href", "/dashboard/leases/1?tab=handover");
        expect(list).toHaveBeenCalledWith({ stage: "WITH_LEASING", page: 0, size: 25 });
        expect(screen.getByTestId("handover-stage-WITH_LEASING")).toHaveAttribute("aria-pressed", "true");
        expect(screen.getByTestId("handover-row-1")).toHaveTextContent("With leasing");
    });

    it("filters by stage, property and search", async () => {
        render(<ContractFilesPage />);
        await screen.findByRole("link", { name: "GLA/1" });
        fireEvent.click(screen.getByTestId("handover-stage-SUBMITTED_TO_ACCOUNTS"));
        await waitFor(() => expect(list).toHaveBeenLastCalledWith(expect.objectContaining({ stage: "SUBMITTED_TO_ACCOUNTS" })));
        fireEvent.click(screen.getByTestId("handover-stage-ALL"));
        await waitFor(() => expect(list).toHaveBeenCalledTimes(3));
        expect(list.mock.lastCall?.[0].stage).toBeUndefined();
        fireEvent.change(screen.getByTestId("handover-property-filter"), { target: { value: "p1" } });
        await waitFor(() => expect(list).toHaveBeenLastCalledWith(expect.objectContaining({ propertyId: "p1" })));
        fireEvent.change(screen.getByTestId("handover-search"), { target: { value: "U-1" } });
        await waitFor(() => expect(list).toHaveBeenLastCalledWith(expect.objectContaining({ q: "U-1", page: 0 })));
    });

    it("takes the stage from the link", async () => {
        h.query = "stage=FILED";
        render(<ContractFilesPage />);
        await waitFor(() => expect(list).toHaveBeenCalledWith(expect.objectContaining({ stage: "FILED" })));
    });

    it("says so when the list cannot load", async () => {
        list.mockRejectedValue(new Error("down"));
        render(<ContractFilesPage />);
        expect(await screen.findByRole("alert")).toHaveTextContent("Couldn't load the contract files.");
    });
});
