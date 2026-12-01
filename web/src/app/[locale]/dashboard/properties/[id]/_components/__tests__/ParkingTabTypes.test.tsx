import { afterEach, describe, expect, it, vi } from "vitest";
import { cleanup, fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { NextIntlClientProvider } from "next-intl";

import en from "../../../../../../../../messages/en.json";
import ar from "../../../../../../../../messages/ar.json";

const api = vi.hoisted(() => ({
    fetchParkingSpots: vi.fn(),
    updateParkingSpot: vi.fn(),
    createParkingSpot: vi.fn(),
    bulkCreateParkingSpots: vi.fn(),
    fetchPropertyUnits: vi.fn(),
    fetchParkingBuildingSummary: vi.fn(),
}));
vi.mock("@/lib/api/facilities", async (orig) => {
    const real = await orig<typeof import("@/lib/api/facilities")>();
    return { ...real, ...api };
});

import { ApiError } from "@/lib/api/facilities";
import { ParkingTab } from "../ParkingTab";

const BUILDINGS = [{ id: "bA", nameEn: "Tower A", nameAr: "البرج أ" }];
const base = {
    propertyId: "p1", level: null, photoUrls: [], covered: true, active: true, held: false, pendingCount: 0,
    createdAt: "", updatedAt: "", feeType: "FREE", feeAmount: 0, buildingIds: [],
    attachedUnitId: null, attachedUnitNumber: null, attachedBuildingName: null,
};
const plain = { ...base, id: "s1", spotNumber: "P-1" };
const typed = { ...base, id: "s2", spotNumber: "V-1", handicap: true, visitor: true, evCharging: false };
const SUMMARY = [
    { buildingId: "bA", buildingName: "Tower A", total: 10, attached: 6, available: 3, handicap: 2, visitor: 1, evCharging: 4 },
    { buildingId: null, buildingName: null, total: 2, attached: 0, available: 1, handicap: 0, visitor: 1, evCharging: 0 },
];

function renderTab(rows: unknown[], messages: typeof en = en, locale = "en") {
    api.fetchParkingSpots.mockResolvedValue({ content: rows, totalElements: rows.length, totalPages: 1, number: 0, size: 10 });
    api.fetchPropertyUnits.mockResolvedValue([]);
    api.fetchParkingBuildingSummary.mockResolvedValue(SUMMARY);
    api.updateParkingSpot.mockResolvedValue(rows[0]);
    api.createParkingSpot.mockResolvedValue(rows[0]);
    api.bulkCreateParkingSpots.mockResolvedValue(rows);
    render(
        <NextIntlClientProvider locale={locale} messages={messages}>
            <ParkingTab propertyId="p1" buildings={BUILDINGS} canManage />
        </NextIntlClientProvider>,
    );
}

const check = (key: string) => fireEvent.click(screen.getByTestId(`spot-type-${key}`));

describe("ParkingTab bay types", () => {
    afterEach(() => { cleanup(); vi.clearAllMocks(); });

    it("shows a badge per type and treats a visitor bay as not bookable", async () => {
        renderTab([plain, typed]);
        const badges = await screen.findByTestId("spot-types-s2");
        expect(within(badges).getByText(en.Facilities.handicap)).toBeInTheDocument();
        expect(within(badges).getByText(en.Facilities.visitor)).toBeInTheDocument();
        expect(within(badges).queryByText(en.Facilities.evCharging)).toBeNull();
        expect(screen.queryByTestId("spot-types-s1")).toBeNull();
        expect(within(badges.closest("tr")!).getByText(en.Facilities.notBookable)).toBeInTheDocument();
    });

    it("sends the ticked types when adding one bay", async () => {
        renderTab([plain]);
        fireEvent.click(await screen.findByText(en.Facilities.addSpot));
        fireEvent.change(screen.getAllByRole("textbox")[0], { target: { value: "E-1" } });
        check("handicap");
        check("evCharging");
        fireEvent.click(screen.getByText(en.Facilities.save));
        await waitFor(() => expect(api.createParkingSpot).toHaveBeenCalled());
        expect(api.createParkingSpot.mock.calls[0][0]).toMatchObject({
            spotNumber: "E-1", handicap: true, visitor: false, evCharging: true,
        });
    });

    it("sends the ticked types for every bay of a bulk add, with the visitor hint", async () => {
        renderTab([plain]);
        fireEvent.click(await screen.findByText(en.Facilities.bulkAddSpots));
        fireEvent.change(screen.getByPlaceholderText("B1-01, B1-02, P10-P20"), { target: { value: "V1-V3" } });
        check("visitor");
        expect(screen.getByText(en.Facilities.visitorHint)).toBeInTheDocument();
        fireEvent.click(screen.getByText(en.Facilities.save));
        await waitFor(() => expect(api.bulkCreateParkingSpots).toHaveBeenCalled());
        expect(api.bulkCreateParkingSpots.mock.calls[0][0]).toMatchObject({
            spotNumbers: ["V1", "V2", "V3"], handicap: false, visitor: true, evCharging: false,
        });
    });

    it("pre-ticks a bay's types on edit and sends the change", async () => {
        renderTab([typed]);
        fireEvent.click((await screen.findAllByLabelText(en.Facilities.editSpot))[0]);
        expect((screen.getByTestId("spot-type-handicap") as HTMLInputElement).checked).toBe(true);
        expect((screen.getByTestId("spot-type-visitor") as HTMLInputElement).checked).toBe(true);
        expect((screen.getByTestId("spot-type-evCharging") as HTMLInputElement).checked).toBe(false);
        check("visitor");
        check("evCharging");
        fireEvent.click(screen.getByText(en.Facilities.save));
        await waitFor(() => expect(api.updateParkingSpot).toHaveBeenCalled());
        expect(api.updateParkingSpot.mock.calls[0]).toEqual(["s2", expect.objectContaining({
            handicap: true, visitor: false, evCharging: true,
        })]);
    });

    it("shows the per-building counts, with the unscoped bays under All towers", async () => {
        renderTab([plain]);
        const table = await screen.findByTestId("parking-building-summary");
        const tower = within(table).getByTestId("parking-summary-bA");
        expect(tower).toHaveTextContent("Tower A");
        expect(within(tower).getAllByRole("cell").map(c => c.textContent)).toEqual(["Tower A", "10", "6", "3", "2", "1", "4"]);
        expect(within(table).getByTestId("parking-summary-all")).toHaveTextContent(en.Facilities.allTowers);
    });

    it("reads in Arabic", async () => {
        renderTab([typed], ar as typeof en, "ar");
        const badges = await screen.findByTestId("spot-types-s2");
        expect(within(badges).getByText(ar.Facilities.handicap)).toBeInTheDocument();
        expect(await screen.findByText(ar.Facilities.summaryTitle)).toBeInTheDocument();
        expect(within(screen.getByTestId("parking-summary-bA")).getByText("البرج أ")).toBeInTheDocument();
    });

    it("says why ticking Visitor on an attached bay is refused, in the user's language", async () => {
        renderTab([typed]);
        api.updateParkingSpot.mockRejectedValue(new ApiError(400, "English fallback",
            JSON.stringify({ message: "English fallback", code: "parking.visitorAttached", args: {} })));
        fireEvent.click((await screen.findAllByLabelText(en.Facilities.editSpot))[0]);
        fireEvent.click(screen.getByText(en.Facilities.save));
        expect(await screen.findByText(en.Common.errors.parking.visitorAttached)).toBeInTheDocument();
    });
});
