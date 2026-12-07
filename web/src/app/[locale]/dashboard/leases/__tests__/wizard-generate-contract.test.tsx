import { cleanup, render, screen, fireEvent, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";
import { NextIntlClientProvider } from "next-intl";
import en from "../../../../../../messages/en.json";
import type { LeaseDetail } from "@/lib/api/leasing";

const push = vi.hoisted(() => vi.fn());
vi.mock("@/i18n/routing", () => ({
    useRouter: () => ({ push }),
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
vi.mock("@/components/leases/LeaseLinesGrid", () => ({ default: () => <div data-testid="rows" /> }));
vi.mock("@/components/leases/ChequeGrid", async orig => {
    const m = await orig<typeof import("@/components/leases/ChequeGrid")>();
    return { ...m, default: () => <div data-testid="cheque-grid" /> };
});

const api = vi.hoisted(() => ({
    createDraft: vi.fn(), updateDraft: vi.fn(), cheques: vi.fn(), generateCheques: vi.fn(),
    dryRunPost: vi.fn(), previewCheques: vi.fn(), rentSchedulePreview: vi.fn(), post: vi.fn(), incomeFrom: vi.fn(),
    generateContract: vi.fn(),
}));
vi.mock("@/lib/api/leasing", async orig => {
    const m = await orig<typeof import("@/lib/api/leasing")>();
    return {
        ...m,
        chargeTypeApi: { ...m.chargeTypeApi, list: async () => [
            { id: "ct-rent", code: "RENT", behaviour: "RENT", vatApplicableDefault: false, active: true },
        ] },
        leaseApi: { ...m.leaseApi, ...api },
    };
});

import LeaseWizard from "../LeaseWizard";

const UNITS = [
    { id: "u1", unitNumber: "A-101", propertyId: "p1", propertyName: "Tower", propertyType: "RESIDENTIAL", buildingId: null, buildingName: null, status: "VACANT" },
];
const RENTER = { id: "r1", nameEn: "Omar Tenant", nameAr: "عمر", phone: null, email: null };

const LEASE = {
    id: "L1", version: 1, unitId: "u1", renterId: "r1", unitIdentifier: "A-101", renterName: "Omar Tenant",
    propertyId: "p1", propertyName: "Tower", status: "DRAFT", displayContractNumber: null,
    startDate: "2026-09-09", endDate: "2027-09-08", contractDate: "2026-11-26", paymentTerms: 12,
    lines: [{ id: "ln1", seqNo: 1, chargeTypeId: "ct-rent", behaviour: "RENT", grossAmount: 60000, discountAmount: 0,
        netAmount: 60000, vatApplicable: false, narration: null }],
} as unknown as LeaseDetail;
// What the server's dry run answers for a hand-drafted DRAFT whose checks pass: not ok, no
// errors, contractRequired — the post refuses it until the contract is generated.
const DRY = { ok: false, errors: [], contractValue: 60000, contractValueInclVat: 60000, chequeTotal: 60000,
    depositCarriedForward: 0, journals: { tco: 1, tcoLines: 2, pdr: 1 }, notices: [], contractRequired: true };
const GRID = [{ id: "c1", seqNo: 1, postingDate: "2026-11-26", chequeDate: "2026-09-09", chequeNumber: "100001",
    payeeBank: "Sample Bank", amount: 60000, narration: "Rent", mode: "PDC", status: "DRAFT", rowKind: "RENT", vatAmount: 0 }];

async function toReviewStep(onCreated = vi.fn(), onClose = vi.fn(), grid: unknown[] = GRID) {
    api.createDraft.mockResolvedValue(LEASE);
    api.cheques.mockResolvedValue(grid);
    api.dryRunPost.mockResolvedValue(DRY);
    api.rentSchedulePreview.mockResolvedValue([]);
    api.previewCheques.mockResolvedValue([]);
    render(
        <NextIntlClientProvider locale="en" messages={en}>
            <LeaseWizard open onClose={onClose} onCreated={onCreated} />
        </NextIntlClientProvider>,
    );
    fireEvent.change(screen.getByLabelText(en.Leasing.unit), { target: { value: "u1" } });
    fireEvent.change(screen.getByLabelText(en.Leasing.renter), { target: { value: "r1" } });
    fireEvent.click(screen.getByTestId("wizard-next"));
    await waitFor(() => expect(screen.getByTestId("wizard-start-date")).toBeInTheDocument());
    fireEvent.change(screen.getByTestId("wizard-start-date"), { target: { value: "2026-09-09" } });
    fireEvent.change(screen.getByTestId("wizard-rent"), { target: { value: "60000" } });
    fireEvent.click(screen.getByTestId("wizard-next"));
    await waitFor(() => expect(screen.getByTestId("rows")).toBeInTheDocument());
    fireEvent.click(screen.getByTestId("wizard-next"));
    await waitFor(() => expect(screen.getByTestId("cheque-grid")).toBeInTheDocument());
    fireEvent.click(screen.getByTestId("wizard-next"));
    await waitFor(() => expect(screen.getByTestId("wizard-review")).toBeInTheDocument());
    await waitFor(() => expect(api.dryRunPost).toHaveBeenCalled());
    return { onCreated, onClose };
}

afterEach(() => {
    cleanup();
    vi.clearAllMocks();
});

/**
 * Owner, 7 Dec 2026: Draft → Generate contract → Pending Signature → Post → Active. The
 * wizard used to end with Post Contract on the DRAFT, so a contract never showed Pending
 * Signature. It now ends with Generate contract and lands on the contract, which is posted
 * from there once it is Pending Signature.
 */
describe("the wizard ends with Generate contract, not Post", () => {
    it("generates the contract and lands on it; nothing is posted", async () => {
        const { onCreated, onClose } = await toReviewStep();
        expect(screen.queryByTestId("wizard-post")).toBeNull();
        expect(await screen.findByTestId("wizard-dry-run-ok")).toHaveTextContent(en.Leasing.readyToGenerateContract);
        expect(screen.queryByTestId("wizard-dry-run-errors")).toBeNull();
        const generate = screen.getByTestId("wizard-generate-contract");
        await waitFor(() => expect(generate).not.toBeDisabled());
        expect(generate).toHaveTextContent(en.Leasing.generateContract);

        api.generateContract.mockResolvedValue({ id: "doc-1" });
        fireEvent.click(generate);
        await waitFor(() => expect(api.generateContract).toHaveBeenCalledWith("L1"));
        await waitFor(() => expect(push).toHaveBeenCalledWith("/dashboard/leases/L1?generated=1"));
        expect(api.post).not.toHaveBeenCalled();
        expect(onCreated).toHaveBeenCalled();
        expect(onClose).toHaveBeenCalled();
    });

    it("keeps Generate contract disabled while there is no cheque grid", async () => {
        await toReviewStep(vi.fn(), vi.fn(), []);
        await waitFor(() => expect(screen.getByTestId("wizard-generate-contract")).toBeDisabled());
        expect(screen.queryByTestId("wizard-dry-run-ok")).toBeNull();
    });

    it("says why when the server refuses, and stays on the review", async () => {
        await toReviewStep();
        const { ApiError } = await import("@/lib/api/facilities");
        api.generateContract.mockRejectedValue(new ApiError(400, "Generate the cheque grid first",
            JSON.stringify({ code: "lease.contractNeedsGrid", message: "Generate the cheque grid first" })));
        await waitFor(() => expect(screen.getByTestId("wizard-generate-contract")).not.toBeDisabled());
        fireEvent.click(screen.getByTestId("wizard-generate-contract"));
        expect(await screen.findByTestId("wizard-error")).toHaveTextContent(en.Common.errors.lease.contractNeedsGrid);
        expect(push).not.toHaveBeenCalled();
        expect(screen.getByTestId("wizard-review")).toBeInTheDocument();
    });
});
