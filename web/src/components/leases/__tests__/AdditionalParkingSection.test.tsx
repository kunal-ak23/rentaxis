import { cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { NextIntlClientProvider } from "next-intl";
import { useState } from "react";

import en from "../../../../messages/en.json";
import ar from "../../../../messages/ar.json";
import AdditionalParkingSection, { bayRows, bayRowsAreValid } from "../AdditionalParkingSection";
import { bayRenewalAmount, renewalRows, toInputs, type LineRow } from "../leaseMath";
import type { ChargeType, LeaseLine } from "@/lib/api/leasing";

/**
 * Client answers #4, #6, #8: an "Additional parking" toggle on the contract form
 * adds ADDITIONAL_PARKING_FEE lines that name a bay, with their own dates and fee.
 */
const types: ChargeType[] = [
    { id: "ct-rent", code: "RENT", nameEn: "Rent", nameAr: "إيجار", role: "RENT_INCOME" as ChargeType["role"], behaviour: "RENT", vatApplicableDefault: false, active: true, displayOrder: 10 },
    { id: "ct-ap", code: "ADDITIONAL_PARKING_FEE", nameEn: "Additional Parking Fee", nameAr: "رسوم موقف إضافي", role: "ADDITIONAL_PARKING_INCOME", behaviour: "FEE", vatApplicableDefault: true, active: true, displayOrder: 65 },
];
const rent: LineRow = { key: 0, chargeTypeId: "ct-rent", grossAmount: 60000, discountAmount: 0, narration: "", vatApplicable: false, creditAccountId: null };

let urls: string[];
beforeEach(() => {
    urls = [];
    global.fetch = vi.fn(async (url: unknown) => {
        urls.push(String(url));
        return new Response(JSON.stringify([
            { id: "bay-7", spotNumber: "B-07", level: "P1", propertyId: "p1" },
            { id: "bay-8", spotNumber: "B-08", level: null, propertyId: "p1" },
        ]), { status: 200 });
    }) as unknown as typeof fetch;
});
afterEach(() => { cleanup(); vi.restoreAllMocks(); });

let latest: LineRow[] = [];
function Harness({ initial, locale = "en" }: { initial: LineRow[]; locale?: "en" | "ar" }) {
    const [rows, setRows] = useState(initial);
    latest = rows;
    return (
        <NextIntlClientProvider locale={locale} messages={locale === "en" ? en : ar}>
            <AdditionalParkingSection rows={rows} chargeTypes={types} propertyId="p1" leaseId="lease-1"
                startDate="2027-03-01" endDate="2028-02-29" onChange={setRows} />
        </NextIntlClientProvider>
    );
}

describe("AdditionalParkingSection", () => {
    it("ticking the toggle adds a bay row on the additional parking charge for the contract's dates", async () => {
        render(<Harness initial={[rent]} />);
        fireEvent.click(screen.getByTestId("additional-parking-toggle"));
        await waitFor(() => expect(urls.length).toBe(1));
        expect(urls[0]).toContain("/api/proxy/v1/parking-spots/available-for-contract?");
        expect(urls[0]).toContain("propertyId=p1");
        expect(urls[0]).toContain("from=2027-03-01");
        expect(urls[0]).toContain("to=2028-02-29");
        expect(urls[0]).toContain("leaseId=lease-1");
        const bays = bayRows(latest);
        expect(bays).toHaveLength(1);
        expect(bays[0]).toMatchObject({ chargeTypeId: "ct-ap", vatApplicable: true, periodStart: "2027-03-01", periodEnd: "2028-02-29" });
        // No bay picked yet: the form refuses to save it.
        expect(bayRowsAreValid(latest, "2027-03-01", "2028-02-29")).toBe(false);
    });

    it("picking a bay, dates and a fee sends the bay and its own period", async () => {
        render(<Harness initial={[rent]} />);
        fireEvent.click(screen.getByTestId("additional-parking-toggle"));
        await screen.findByRole("option", { name: "B-07 · P1" });
        fireEvent.change(screen.getByTestId("additional-parking-bay-0"), { target: { value: "bay-7" } });
        fireEvent.change(screen.getByTestId("additional-parking-from-0"), { target: { value: "2027-09-01" } });
        const bay = bayRows(latest)[0];
        expect(bay).toMatchObject({ parkingSpotId: "bay-7", parkingSpotNumber: "B-07", narration: "Bay B-07", periodStart: "2027-09-01" });
        expect(bayRowsAreValid(latest, "2027-03-01", "2028-02-29")).toBe(true);
        // The draft and renewal bodies drop the rent's period, never the bay's.
        const inputs = toInputs(latest.map(r => (r.parkingSpotId ? { ...r, grossAmount: 1830 } : r)), { keepPeriods: false });
        expect(inputs[0]).toMatchObject({ periodStart: null, periodEnd: null, parkingSpotId: null });
        expect(inputs[1]).toMatchObject({ parkingSpotId: "bay-7", periodStart: "2027-09-01", periodEnd: "2028-02-29", grossAmount: 1830 });
    });

    it("a second row does not offer the bay the first one took", async () => {
        render(<Harness initial={[rent]} />);
        fireEvent.click(screen.getByTestId("additional-parking-toggle"));
        await screen.findByRole("option", { name: "B-07 · P1" });
        fireEvent.change(screen.getByTestId("additional-parking-bay-0"), { target: { value: "bay-7" } });
        fireEvent.click(screen.getByTestId("additional-parking-add"));
        const second = screen.getByTestId("additional-parking-bay-1");
        const offered = Array.from(second.querySelectorAll("option")).map(o => o.getAttribute("value"));
        expect(offered).toEqual(["", "bay-8"]);
    });

    it("unticking removes the bay rows and keeps the rest", async () => {
        render(<Harness initial={[rent]} />);
        fireEvent.click(screen.getByTestId("additional-parking-toggle"));
        await waitFor(() => expect(bayRows(latest)).toHaveLength(1));
        fireEvent.click(screen.getByTestId("additional-parking-toggle"));
        expect(latest).toEqual([rent]);
    });

    it("a bay outside the contract term is refused before saving", () => {
        const row: LineRow = { ...rent, key: 1, chargeTypeId: "ct-ap", parkingSpotId: "bay-7", periodStart: "2027-02-01", periodEnd: "2027-06-30" };
        expect(bayRowsAreValid([rent, row], "2027-03-01", "2028-02-29")).toBe(false);
        expect(bayRowsAreValid([rent, { ...row, periodStart: "2027-03-01" }], "2027-03-01", "2028-02-29")).toBe(true);
    });

    it("reads in Arabic", async () => {
        render(<Harness initial={[rent]} locale="ar" />);
        expect(screen.getByText("مواقف إضافية")).toBeTruthy();
    });
});

describe("renewalRows with an additional bay", () => {
    const line = (over: Partial<LeaseLine>): LeaseLine => ({
        id: "l", seqNo: 1, chargeTypeId: "ct-ap", chargeTypeCode: "ADDITIONAL_PARKING_FEE", chargeTypeName: "Additional Parking Fee",
        behaviour: "FEE", creditAccountId: null, creditAccountCode: null, creditAccountName: null,
        grossAmount: 1830, discountAmount: 0, netAmount: 1830, narration: "Bay B-07", vatApplicable: true,
        periodStart: "2027-09-01", periodEnd: "2028-02-29", recognition: "RENT_LIKE", ...over,
    });

    it("carries a mid-term bay into the new term without its old dates", () => {
        const rows = renewalRows([line({ parkingSpotId: "bay-7", parkingSpotNumber: "B-07" })], "2027-03-01");
        expect(rows).toHaveLength(1);
        expect(rows[0]).toMatchObject({ parkingSpotId: "bay-7", periodStart: null, periodEnd: null });
    });

    it("prices the bay at its day rate over the new term, as the server's bayProposal does (review M4)", () => {
        // 1,830 for 182 days (1 Sep 2027 – 29 Feb 2028) → 365 days: 1,830 × 365 ÷ 182 = 3,670.0549… → 3,670.05.
        const rows = renewalRows([line({ parkingSpotId: "bay-7" })], "2027-03-01",
            { newStart: "2028-03-01", newEnd: "2029-02-28" });
        expect(rows[0].grossAmount).toBe(3670.05);
        expect(bayRenewalAmount(line({ parkingSpotId: "bay-7" }), "2028-03-01", "2029-02-28")).toBe(3670.05);
        // A credit addendum's headline is the base, as on the server.
        expect(bayRenewalAmount(line({ parkingSpotId: "bay-7", currentAmount: 1456, currentGrossAmount: 1456 }),
            "2028-03-01", "2029-02-28")).toBe(2920);
        // Same number of days: unchanged.
        expect(bayRenewalAmount(line({ parkingSpotId: "bay-7" }), "2028-09-01", "2029-03-01")).toBe(1830);
    });

    it("still leaves out an extension's mid-term fee that names no bay", () => {
        expect(renewalRows([line({ parkingSpotId: null })], "2027-03-01")).toHaveLength(0);
    });
});
