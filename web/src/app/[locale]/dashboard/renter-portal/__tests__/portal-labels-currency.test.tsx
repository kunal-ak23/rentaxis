import { cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { NextIntlClientProvider } from "next-intl";
import en from "../../../../../../messages/en.json";

/**
 * Client demo feedback (27 Nov): the tenant portal home must name payments by
 * their narration ("Rent 2 of 4", "Parking fee") rather than a bare number,
 * and must never show "$" (the rent card used a dollar-sign icon).
 */

vi.mock("next-auth/react", () => ({
    useSession: () => ({ data: { user: { name: "Sample Renter One", role: "RENTER" } } }),
}));
vi.mock("@/i18n/routing", () => ({
    Link: ({ href, children, ...rest }: { href: string; children: React.ReactNode }) => (
        <a href={href} {...rest}>{children}</a>
    ),
    useRouter: () => ({ push: vi.fn() }),
}));
vi.mock("@/app/[locale]/dashboard/meetings/CreateMeetingModal", () => ({ default: () => null }));
vi.mock("@/components/renewals/RenewalBanner", () => ({ default: () => null }));

import RenterPortalPage from "../page";

const LEASE = {
    id: "lease-1", unitId: "u1", renterId: "r1", unitIdentifier: "A-101",
    renterName: "Sample Renter One", startDate: "2026-01-01", endDate: "2026-12-31",
    status: "PENDING_SIGNATURE", rentAmount: 60000, depositAmount: 5000, ejariNumber: "E-1",
    paymentTerms: 3, propertyName: "Sample Heights", hasContract: true,
};

function payment(over: Record<string, unknown>) {
    return {
        id: "c1", leaseId: "lease-1", installmentNumber: 1, dueDate: "2026-03-01",
        amount: 21000, status: "REGISTERED", mode: "PDC", chequeNumber: "000101",
        bankName: "ENBD", narration: null, propertyName: "Sample Heights", unitIdentifier: "A-101",
        renterName: "Sample Renter One", due: false, overdue: false, daysOverdue: 0,
        gracePeriodDays: 5, penaltyOutstanding: 0, payable: 21000, payableOnline: false,
        onlineEnabled: false, penaltyAssessmentId: null, failureReason: null,
        clearedAt: null, statusChangedAt: null,
        ...over,
    };
}

beforeEach(() => {
    const payments = [
        payment({ id: "c1", installmentNumber: 1, narration: "Rent 1 of 2" }),
        payment({ id: "c2", installmentNumber: 2, dueDate: "2026-06-01", narration: "Parking fee", amount: 1500 }),
        payment({ id: "c3", installmentNumber: 3, dueDate: "2026-09-01", narration: null }),
    ];
    global.fetch = vi.fn(async (url: RequestInfo | URL) => {
        const href = String(url);
        const body = href.includes("/leases/my-leases")
            ? [LEASE]
            : href.includes("/online-payments/my-payments")
              ? payments
              : href.includes("/meetings/my")
                ? { content: [], totalElements: 0, totalPages: 0, number: 0, size: 5 }
                : [];
        return { ok: true, status: 200, json: async () => body };
    }) as unknown as typeof fetch;
});

afterEach(() => {
    cleanup();
    vi.clearAllMocks();
});

describe("Tenant portal home — payment names and currency", () => {
    it("names each plan row by its narration, falling back to the numbered label", async () => {
        render(
            <NextIntlClientProvider locale="en" messages={en}>
                <RenterPortalPage />
            </NextIntlClientProvider>,
        );
        fireEvent.click(await screen.findByText(/Payment Plan/i));

        await waitFor(() => expect(screen.getByTestId("plan-label-c1")).toHaveTextContent("Rent 1 of 2"));
        expect(screen.getByTestId("plan-label-c2")).toHaveTextContent("Parking fee");
        expect(screen.getByTestId("plan-label-c3")).toHaveTextContent("Cheque 3");
    });

    it("never renders a dollar sign or dollar icon", async () => {
        const { container } = render(
            <NextIntlClientProvider locale="en" messages={en}>
                <RenterPortalPage />
            </NextIntlClientProvider>,
        );
        fireEvent.click(await screen.findByText(/Payment Plan/i));
        await waitFor(() => expect(screen.getByTestId("plan-label-c1")).toBeInTheDocument());

        expect(container.textContent).toMatch(/AED\s*60,000/);
        expect(container.textContent).not.toContain("$");
        expect(container.querySelector(".lucide-dollar-sign, .lucide-circle-dollar-sign")).toBeNull();
    });
});
