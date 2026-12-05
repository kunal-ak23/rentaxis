import { cleanup, render, screen, fireEvent, waitFor } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { NextIntlClientProvider } from "next-intl";
import en from "../../../../../../messages/en.json";
import type { LineRow } from "@/components/leases/leaseMath";

/**
 * Gap #65: the wizard started the grace field at 0 and always sent it, and an
 * explicit 0 beats the property's collection policy on the server — so a
 * building's "5 days" never reached a lease drafted here. Client meeting
 * 1 Dec 2026: the "grace before overdue" field left the form altogether; a new
 * contract sends null and inherits the property's default. In its place: the
 * contract's grace period (two dates inside the term) with its addendum tick box,
 * and duration buttons beside the end date.
 */

vi.mock("@/i18n/routing", () => ({
    useRouter: () => ({ push: vi.fn() }),
    Link: ({ href, children }: { href: string; children: React.ReactNode }) => <a href={href}>{children}</a>,
}));
vi.mock("next-auth/react", () => ({ useSession: () => ({ data: { user: { role: "TENANT_ADMIN" } } }) }));
// The server pickers reduced to a plain <select> over a fixed page of results,
// handing onChange the option object as the real pickers do.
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

const createDraft = vi.fn();
vi.mock("@/lib/api/leasing", async orig => {
    const m = await orig<typeof import("@/lib/api/leasing")>();
    return {
        ...m,
        chargeTypeApi: {
            ...m.chargeTypeApi,
            list: async () => [{ id: "ct-rent", code: "RENT", behaviour: "RENT", vatApplicableDefault: false, active: true }],
        },
        leaseApi: {
            ...m.leaseApi,
            createDraft: (body: unknown) => {
                createDraft(body);
                return Promise.resolve({ id: "l1", lines: [] });
            },
            cheques: async () => [],
        },
    };
});

/** The grid reduced to one button that fills in a valid rent line. */
vi.mock("@/components/leases/LeaseLinesGrid", () => ({
    default: ({ lines, onChange }: { lines: LineRow[]; onChange: (r: LineRow[]) => void }) => (
        <button onClick={() => onChange(lines.map(l => ({ ...l, chargeTypeId: "ct-rent", grossAmount: 51000 })))}>fill-rent</button>
    ),
}));

import LeaseWizard from "../LeaseWizard";

const UNITS = [
    { id: "u1", unitNumber: "A-101", propertyId: "p1", propertyName: "Tower", propertyType: "RESIDENTIAL", buildingId: null, buildingName: null, status: "VACANT" },
];
const RENTER = { id: "r1", nameEn: "Omar Tenant", nameAr: "عمر", phone: null, email: null };

beforeEach(() => {
    global.fetch = vi.fn(async (url: unknown) => {
        if (String(url).includes("/rent-settings/p1")) {
            return { ok: true, status: 200, json: async () => ({ gracePeriodDays: 5 }) } as Response;
        }
        return { ok: false, status: 404, json: async () => ({}) } as Response;
    }) as unknown as typeof fetch;
});

afterEach(() => {
    cleanup();
    vi.clearAllMocks();
});

async function toTermsStep() {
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
    fireEvent.change(screen.getByTestId("wizard-rent"), { target: { value: "60000" } });
}

const value = (id: string) => (screen.getByTestId(id) as HTMLInputElement).value;

async function saveCharges() {
    fireEvent.click(screen.getByTestId("wizard-next"));
    await waitFor(() => expect(screen.getByText("fill-rent")).toBeInTheDocument());
    fireEvent.click(screen.getByText("fill-rent"));
    fireEvent.click(screen.getByTestId("wizard-next"));
    await waitFor(() => expect(createDraft).toHaveBeenCalledTimes(1));
    return createDraft.mock.calls[0][0] as {
        gracePeriodDays: number | null; graceStartDate: string | null; graceEndDate: string | null;
        graceClauseInAddendum: boolean; endDate: string;
    };
}

describe("lease wizard: grace before overdue inherits the property's default (#65)", () => {
    it("has no grace-days field and sends null", async () => {
        await toTermsStep();
        expect(screen.queryByTestId("grace-days-input")).toBeNull();

        const body = await saveCharges();
        expect(body.gracePeriodDays).toBeNull();
        expect(body.graceStartDate).toBeNull();
        expect(body.graceEndDate).toBeNull();
        expect(body.graceClauseInAddendum).toBe(false);
    });
});

describe("lease wizard: term in months (Anil, 5 Dec 2026)", () => {
    const months = () => screen.getByTestId("wizard-term-months");
    /** Type a count and leave the box, as an operator does. */
    const typeMonths = (text: string) => {
        fireEvent.change(months(), { target: { value: text } });
        fireEvent.blur(months());
    };

    it("shows 12 months and the total days for the default term", async () => {
        await toTermsStep();
        expect(value("wizard-end-date")).toBe("2027-09-30");
        expect(value("wizard-term-months")).toBe("12");
        expect(value("wizard-term-total-days")).toBe("365");
        expect(screen.queryByTestId("wizard-term-preset-45d")).toBeNull();
    });

    it("typing the months sets the end date from the start date when the box is left", async () => {
        await toTermsStep();
        fireEvent.change(screen.getByTestId("wizard-start-date"), { target: { value: "2027-01-01" } });
        typeMonths("14");
        expect(value("wizard-end-date")).toBe("2028-02-29");
        expect(value("wizard-term-total-days")).toBe("425");
        typeMonths("3");
        expect(value("wizard-end-date")).toBe("2027-03-31");
    });

    it("does not move the end date on each keystroke; Enter applies it", async () => {
        await toTermsStep();
        fireEvent.change(months(), { target: { value: "1" } });
        expect(value("wizard-end-date")).toBe("2027-09-30");
        fireEvent.change(months(), { target: { value: "14" } });
        expect(value("wizard-end-date")).toBe("2027-09-30");
        fireEvent.keyDown(months(), { key: "Enter" });
        expect(value("wizard-end-date")).toBe("2027-11-30");
        expect(value("wizard-term-months")).toBe("14");
    });

    it("a 31 January start + 3 months ends on 30 April", async () => {
        await toTermsStep();
        fireEvent.change(screen.getByTestId("wizard-start-date"), { target: { value: "2027-01-31" } });
        typeMonths("3");
        expect(value("wizard-end-date")).toBe("2027-04-30");
    });

    it("a later start date keeps the typed months", async () => {
        await toTermsStep();
        typeMonths("14");
        fireEvent.change(screen.getByTestId("wizard-start-date"), { target: { value: "2027-01-01" } });
        expect(value("wizard-end-date")).toBe("2028-02-29");
        expect(value("wizard-term-months")).toBe("14");
    });

    it("a hand-typed 45-day end leaves the months blank, shows 45 days, and stays put on a start change", async () => {
        await toTermsStep();
        fireEvent.change(screen.getByTestId("wizard-end-date"), { target: { value: "2026-11-14" } });
        expect(value("wizard-term-months")).toBe("");
        expect(value("wizard-term-total-days")).toBe("45");
        fireEvent.change(screen.getByTestId("wizard-start-date"), { target: { value: "2026-10-02" } });
        expect(value("wizard-end-date")).toBe("2026-11-14");
    });

    it("an empty or zero count does not move the end date and the box shows the months again", async () => {
        await toTermsStep();
        typeMonths("");
        expect(value("wizard-end-date")).toBe("2027-09-30");
        expect(value("wizard-term-months")).toBe("12");
        typeMonths("0");
        expect(value("wizard-end-date")).toBe("2027-09-30");
        expect(value("wizard-term-months")).toBe("12");
    });

    it("typing the current months over a hand-typed end keeps it the user's own", async () => {
        await toTermsStep();
        fireEvent.change(screen.getByTestId("wizard-end-date"), { target: { value: "2027-03-31" } });
        expect(value("wizard-term-months")).toBe("6");
        typeMonths("06"); // the same 6 months, typed again
        fireEvent.change(screen.getByTestId("wizard-start-date"), { target: { value: "2026-11-01" } });
        expect(value("wizard-end-date")).toBe("2027-03-31");
    });

    it("a draft goes stale when the end date is typed by hand before the box is left", async () => {
        await toTermsStep();
        fireEvent.change(months(), { target: { value: "14" } });
        fireEvent.change(screen.getByTestId("wizard-end-date"), { target: { value: "2026-11-14" } });
        expect(value("wizard-term-months")).toBe("");
        fireEvent.blur(months());
        expect(value("wizard-end-date")).toBe("2026-11-14");
    });

    it("is disabled until there is a start date", async () => {
        await toTermsStep();
        fireEvent.change(screen.getByTestId("wizard-start-date"), { target: { value: "" } });
        expect(months()).toBeDisabled();
    });

    it("sends the end date the months produced", async () => {
        await toTermsStep();
        typeMonths("13");
        const body = await saveCharges();
        expect(body.endDate).toBe("2027-10-31");
    });
});

describe("lease wizard: the contract's grace period", () => {
    it("is sent with its addendum clause when both dates lie inside the term", async () => {
        await toTermsStep();
        const clause = screen.getByTestId("wizard-grace-clause") as HTMLInputElement;
        expect(clause).toBeDisabled();
        fireEvent.change(screen.getByTestId("wizard-grace-start"), { target: { value: "2027-09-01" } });
        expect(clause).toBeDisabled();
        fireEvent.change(screen.getByTestId("wizard-grace-end"), { target: { value: "2027-09-30" } });
        expect(clause).not.toBeDisabled();
        fireEvent.click(clause);
        expect(screen.queryByTestId("wizard-grace-error")).toBeNull();

        const body = await saveCharges();
        expect(body.graceStartDate).toBe("2027-09-01");
        expect(body.graceEndDate).toBe("2027-09-30");
        expect(body.graceClauseInAddendum).toBe(true);
        expect(body.endDate).toBe("2027-09-30");
    });

    it("one date alone, the wrong order or a date outside the term blocks the step", async () => {
        await toTermsStep();
        fireEvent.change(screen.getByTestId("wizard-grace-start"), { target: { value: "2027-09-01" } });
        expect(screen.getByTestId("wizard-grace-error")).toHaveTextContent("Give both grace period dates");

        fireEvent.change(screen.getByTestId("wizard-grace-end"), { target: { value: "2027-08-01" } });
        expect(screen.getByTestId("wizard-grace-error")).toHaveTextContent("ends before it starts");

        fireEvent.change(screen.getByTestId("wizard-grace-end"), { target: { value: "2027-10-31" } });
        expect(screen.getByTestId("wizard-grace-error")).toHaveTextContent("inside the contract's start and end dates");

        fireEvent.click(screen.getByTestId("wizard-next"));
        expect(screen.queryByText("fill-rent")).toBeNull();
        expect(createDraft).not.toHaveBeenCalled();
    });

    it("'Remove grace period' clears both dates and the clause", async () => {
        await toTermsStep();
        fireEvent.change(screen.getByTestId("wizard-grace-start"), { target: { value: "2027-09-01" } });
        fireEvent.change(screen.getByTestId("wizard-grace-end"), { target: { value: "2027-09-30" } });
        fireEvent.click(screen.getByTestId("wizard-grace-clause"));
        fireEvent.click(screen.getByTestId("wizard-grace-clear"));
        expect(value("wizard-grace-start")).toBe("");
        expect(value("wizard-grace-end")).toBe("");

        const body = await saveCharges();
        expect(body.graceStartDate).toBeNull();
        expect(body.graceClauseInAddendum).toBe(false);
    });
});
