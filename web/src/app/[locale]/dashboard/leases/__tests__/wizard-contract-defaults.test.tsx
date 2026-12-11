import { cleanup, render, screen, fireEvent, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";
import { NextIntlClientProvider } from "next-intl";
import en from "../../../../../../messages/en.json";
import type { LineRow } from "@/components/leases/leaseMath";

/**
 * Client, 11 Dec 2026 (#3.1): a new contract starts with a security deposit of the
 * organisation's % of the annual rent (VAT off) and its admin fee (VAT as the
 * charge type says). The deposit follows the rent until the user changes it.
 */

vi.mock("@/i18n/routing", () => ({
    useRouter: () => ({ push: vi.fn() }),
    Link: ({ href, children }: { href: string; children: React.ReactNode }) => <a href={href}>{children}</a>,
}));
vi.mock("next-auth/react", () => ({ useSession: () => ({ data: { user: { role: "TENANT_ADMIN" } } }) }));
vi.mock("@/components/pickers/UnitPicker", () => ({
    UnitPicker: ({ value, onChange, placeholder }: {
        value: string; onChange: (id: string, u: unknown) => void; placeholder?: string;
    }) => (
        <select aria-label={placeholder} value={value} onChange={e => onChange(e.target.value, UNITS.find(u => u.id === e.target.value) ?? null)}>
            <option value="" />
            {UNITS.map(u => <option key={u.id} value={u.id}>{u.unitNumber}</option>)}
        </select>
    ),
}));
vi.mock("@/components/pickers/RenterPicker", () => ({
    RenterPicker: ({ value, onChange, placeholder }: {
        value: string; onChange: (id: string, r: unknown) => void; placeholder?: string;
    }) => (
        <select aria-label={placeholder} value={value} onChange={e => onChange(e.target.value, e.target.value === RENTER.id ? RENTER : null)}>
            <option value="" />
            <option value={RENTER.id}>{RENTER.nameEn}</option>
        </select>
    ),
}));
const defaults = vi.fn();
vi.mock("@/lib/api/leasing", async orig => {
    const m = await orig<typeof import("@/lib/api/leasing")>();
    return {
        ...m,
        chargeTypeApi: {
            ...m.chargeTypeApi,
            list: async () => [
                { id: "ct-rent", code: "RENT", behaviour: "RENT", vatApplicableDefault: false, active: true },
                { id: "ct-dep", code: "SECURITY_DEPOSIT", behaviour: "DEPOSIT", vatApplicableDefault: false, active: true },
                { id: "ct-fee", code: "ADMIN_FEE", behaviour: "FEE", vatApplicableDefault: true, active: true },
            ],
        },
        contractDefaultsApi: { ...m.contractDefaultsApi, get: () => defaults() },
    };
});

/** The grid as rows (JSON), plus a button that sets the deposit by hand. */
vi.mock("@/components/leases/LeaseLinesGrid", () => ({
    default: ({ lines, onChange }: { lines: LineRow[]; onChange: (r: LineRow[]) => void }) => (
        <div>
            <pre data-testid="rows">{JSON.stringify(lines.map(l => ({ c: l.chargeTypeId, a: l.grossAmount, v: l.vatApplicable })))}</pre>
            <button onClick={() => onChange(lines.map(l => (l.chargeTypeId === "ct-dep" ? { ...l, grossAmount: 4000 } : l)))}>deposit-4000</button>
            <button onClick={() => onChange(lines.filter(l => l.chargeTypeId !== "ct-fee"))}>remove-fee</button>
        </div>
    ),
}));

import LeaseWizard from "../LeaseWizard";

const UNITS = [
    { id: "u1", unitNumber: "A-101", propertyId: "p1", propertyName: "Tower", propertyType: "RESIDENTIAL", buildingId: null, buildingName: null, status: "VACANT" },
];
const RENTER = { id: "r1", nameEn: "Omar Tenant", nameAr: "عمر", phone: null, email: null };

const rows = () => JSON.parse(screen.getByTestId("rows").textContent || "[]");

async function toTerms() {
    render(
        <NextIntlClientProvider locale="en" messages={en}>
            <LeaseWizard open onClose={() => {}} onCreated={() => {}} />
        </NextIntlClientProvider>,
    );
    fireEvent.change(screen.getByLabelText("Unit"), { target: { value: "u1" } });
    fireEvent.change(screen.getByLabelText("Tenant"), { target: { value: "r1" } });
    fireEvent.click(screen.getByTestId("wizard-next"));
    await waitFor(() => expect(screen.getByTestId("wizard-start-date")).toBeInTheDocument());
    fireEvent.change(screen.getByTestId("wizard-start-date"), { target: { value: "2026-10-01" } });
    fireEvent.change(screen.getByTestId("wizard-end-date"), { target: { value: "2027-09-30" } });
}
async function setRent(v: string) {
    fireEvent.change(screen.getByTestId("wizard-rent"), { target: { value: v } });
}
async function toLines() {
    fireEvent.click(screen.getByTestId("wizard-next"));
    await waitFor(() => expect(screen.getByTestId("rows")).toBeInTheDocument());
}
async function backToTerms() {
    fireEvent.click(screen.getByText("Back"));
    await waitFor(() => expect(screen.getByTestId("wizard-rent")).toBeInTheDocument());
}

afterEach(() => {
    cleanup();
    vi.clearAllMocks();
});

describe("new contract: the organisation's deposit and admin fee (#3.1)", () => {
    it("prefills a 5% deposit without VAT and the admin fee with VAT", async () => {
        defaults.mockResolvedValue({ depositPercent: 5, adminFee: 1500 });
        await toTerms();
        await setRent("60000");
        await toLines();
        await waitFor(() => expect(rows()).toEqual([
            { c: "ct-rent", a: 60000, v: false },
            { c: "ct-dep", a: 3000, v: false },
            { c: "ct-fee", a: 1500, v: true },
        ]));
        expect(screen.getByTestId("wizard-defaults-hint").textContent).toContain("5%");
    });

    it("re-prices the deposit when the rent changes, until the user edits it", async () => {
        defaults.mockResolvedValue({ depositPercent: 5, adminFee: 1500 });
        await toTerms();
        await setRent("60000");
        await toLines();
        await waitFor(() => expect(rows()).toHaveLength(3));

        await backToTerms();
        await setRent("80000");
        await toLines();
        await waitFor(() => expect(rows()[1]).toEqual({ c: "ct-dep", a: 4000, v: false }));

        // Typing the very amount the rule gave is no edit: the deposit still follows.
        fireEvent.click(screen.getByText("deposit-4000"));
        await backToTerms();
        await setRent("90000");
        await toLines();
        await waitFor(() => expect(rows()[0]).toEqual({ c: "ct-rent", a: 90000, v: false }));
        expect(rows()).toEqual([
            { c: "ct-rent", a: 90000, v: false },
            { c: "ct-dep", a: 4500, v: false },
            { c: "ct-fee", a: 1500, v: true },
        ]);
    });

    it("leaves a deposit the user changed alone, and does not bring back a removed fee", async () => {
        defaults.mockResolvedValue({ depositPercent: 5, adminFee: 1500 });
        await toTerms();
        await setRent("100000");
        await toLines();
        await waitFor(() => expect(rows()[1]).toEqual({ c: "ct-dep", a: 5000, v: false }));
        fireEvent.click(screen.getByText("deposit-4000"));
        fireEvent.click(screen.getByText("remove-fee"));

        await backToTerms();
        await setRent("120000");
        await toLines();
        await waitFor(() => expect(rows()[0].a).toBe(120000));
        expect(rows()).toEqual([
            { c: "ct-rent", a: 120000, v: false },
            { c: "ct-dep", a: 4000, v: false },
        ]);
    });

    it("adds nothing when the defaults are 0 or cannot be read", async () => {
        defaults.mockResolvedValue({ depositPercent: 0, adminFee: 0 });
        await toTerms();
        await setRent("60000");
        await toLines();
        expect(rows()).toEqual([{ c: "ct-rent", a: 60000, v: false }]);
        cleanup();

        defaults.mockRejectedValue(new Error("403"));
        await toTerms();
        await setRent("60000");
        await toLines();
        expect(rows()).toEqual([{ c: "ct-rent", a: 60000, v: false }]);
    });
});
