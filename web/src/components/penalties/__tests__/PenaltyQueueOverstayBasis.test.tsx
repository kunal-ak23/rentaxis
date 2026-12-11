import { afterEach, describe, expect, it, vi } from "vitest";
import { cleanup, render, screen } from "@testing-library/react";
import { NextIntlClientProvider } from "next-intl";

import ar from "../../../../messages/ar.json";
import en from "../../../../messages/en.json";

const list = vi.hoisted(() => vi.fn());
vi.mock("@/lib/api/leasing", async (orig) => {
    const real = await orig<typeof import("@/lib/api/leasing")>();
    return { ...real, penaltyApi: { ...real.penaltyApi, list: (q: unknown) => list(q) } };
});

import PenaltyQueue from "../PenaltyQueue";

const base = { leaseId: "L", chequeId: null, chequeNumber: null, renterId: "r", renterName: "Mona",
    propertyId: "x", propertyName: "P", description: "Use and occupation", status: "PROPOSED",
    proposedBy: "u", proposedAt: "2026-12-11T10:00:00Z", approvedBy: null, approvedAt: null, journalId: null,
    collectionChequeId: null, collectionStatus: null, resolutionNote: null, vatable: false, vatAmount: 0, expectedVat: 0 };

/** Client answer #14: the charges list shows which rent an overstay was priced from, and any change. */
describe("PenaltyQueue overstay basis column", () => {
    afterEach(() => { cleanup(); vi.clearAllMocks(); });

    const rows = [
        { ...base, id: "o1", reason: "USE_AND_OCCUPATION", amount: 5000,
            overstayBasis: { rent: 60000, rentFrom: "2024-10-01", rentTo: "2025-09-30", dayRate: 164.383562, days: 46,
                computedAmount: 7561.64, overrideReason: "Agreed with the tenant" } },
        { ...base, id: "p2", reason: "OTHER", amount: 100, overstayBasis: null },
    ];

    it("prints the rent, the day rate × days, the computed amount and the change", async () => {
        list.mockResolvedValue({ content: rows, totalElements: 2, totalPages: 1, number: 0, size: 25 });
        render(
            <NextIntlClientProvider locale="en" messages={en}>
                <PenaltyQueue userRole="TENANT_ADMIN" leaseId="L" />
            </NextIntlClientProvider>,
        );
        const cell = await screen.findByTestId("penalty-basis-0");
        expect(cell.textContent).toContain("60,000.00");
        expect(cell.textContent).toContain("164.38");
        expect(cell.textContent).toContain("46 days");
        expect(cell.textContent).toContain("7,561.64");
        expect(screen.getByTestId("penalty-basis-changed-0").textContent).toContain("Agreed with the tenant");
        expect(screen.getByTestId("penalty-basis-1").textContent).toBe("—");
    });

    it("reads in Arabic", async () => {
        list.mockResolvedValue({ content: rows.slice(0, 1), totalElements: 1, totalPages: 1, number: 0, size: 25 });
        render(
            <NextIntlClientProvider locale="ar" messages={ar}>
                <PenaltyQueue userRole="TENANT_ADMIN" leaseId="L" />
            </NextIntlClientProvider>,
        );
        expect((await screen.findByTestId("penalty-basis-0")).textContent).toContain("الإيجار");
        expect(screen.getByTestId("penalty-basis-changed-0").textContent).toContain("عُدِّل من");
    });
});
