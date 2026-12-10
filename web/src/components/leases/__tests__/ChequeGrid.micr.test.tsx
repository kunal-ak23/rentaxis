import { cleanup, fireEvent, render, screen } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";
import { NextIntlClientProvider } from "next-intl";
import en from "../../../../messages/en.json";
import ar from "../../../../messages/ar.json";
import ChequeGrid, { draftRowsAreValid, toChequeRows } from "../ChequeGrid";
import type { Cheque } from "@/lib/api/leasing";

vi.mock("@/components/finance/AccountPicker", () => ({
    default: () => <div data-testid="account-picker" />,
}));

/** Changeset 210: the MICR line's routing and account numbers on the contract cheque grid. */
function cheque(over: Partial<Cheque> & { id: string; seqNo: number }): Cheque {
    return {
        leaseId: "l1", propertyId: "p1", unitId: "u1", renterId: "r1",
        propertyName: "Sample Heights", unitIdentifier: "A-101", renterName: "Sample Renter One",
        postingDate: "2026-01-01", chequeNumber: `00010${over.seqNo}`, chequeDate: "2026-01-01",
        payeeBank: "ENBD", payerName: null, debitAccountId: "acc-1", debitAccountName: "PDC Receivable",
        amount: 15000, narration: "Rent", mode: "PDC", status: "DRAFT",
        failureReason: null, replacesId: null, replacedById: null, imageUrl: null,
        depositedAt: null, clearedAt: null, bouncedAt: null, returnedAt: null,
        pdrJournalId: null, crtJournalId: null, cbrJournalId: null, penaltyAssessmentId: null,
        due: false, overdue: false, daysOverdue: 0, ledgerSettled: false,
        routingNumber: null, draweeAccountNo: null,
        ...over,
    };
}

function renderGrid(cheques: Cheque[], onChange = vi.fn(), messages: typeof en = en, locale = "en") {
    render(
        <NextIntlClientProvider locale={locale} messages={messages}>
            <ChequeGrid cheques={cheques} editable onChange={onChange} contractValueInclVat={30000} />
        </NextIntlClientProvider>,
    );
    return onChange;
}

afterEach(cleanup);

describe("ChequeGrid — MICR routing and account numbers", () => {
    it("has the two columns, monospace and left-to-right, and sends both on save", () => {
        const rows = [cheque({ id: "c1", seqNo: 1, routingNumber: "033020010", draweeAccountNo: "0190000000001" })];
        renderGrid(rows);
        expect(screen.getByText("Routing no.")).toBeInTheDocument();
        expect(screen.getByText("Account no.")).toBeInTheDocument();
        const routing = screen.getByTestId("cheque-routing-0") as HTMLInputElement;
        expect(routing.value).toBe("033020010");
        expect(routing).toHaveAttribute("dir", "ltr");
        expect(routing.className).toContain("font-mono");
        expect(toChequeRows(rows)[0]).toMatchObject({ routingNumber: "033020010", draweeAccountNo: "0190000000001" });
    });

    it("refuses a malformed number inline and blocks the save, as the server would", () => {
        const bad = [cheque({ id: "c1", seqNo: 1, routingNumber: "03302001", draweeAccountNo: "12AB" })];
        renderGrid(bad);
        const errors = screen.getByTestId("cheque-grid-row-errors");
        expect(errors).toHaveTextContent("Row 1: the routing number must be exactly 9 digits");
        expect(errors).toHaveTextContent("Row 1: the account number must be 6 to 23 digits");
        expect(draftRowsAreValid(bad)).toBe(false);
        expect(draftRowsAreValid([cheque({ id: "c1", seqNo: 1, routingNumber: "033 020 010", draweeAccountNo: "0190-000000001" })]))
            .toBe(true);
    });

    it("saves a row without them but says the post needs them", () => {
        const rows = [
            cheque({ id: "c1", seqNo: 1, routingNumber: "033020010", draweeAccountNo: "0190000000001" }),
            cheque({ id: "c2", seqNo: 2 }),
            cheque({ id: "c3", seqNo: 3, mode: "CASH", chequeNumber: null }),
        ];
        renderGrid(rows);
        expect(draftRowsAreValid(rows)).toBe(true);
        // The cash row has no MICR line and is not named.
        expect(screen.getByTestId("cheque-grid-micr-pending")).toHaveTextContent("Rows 2:");
        expect(screen.queryByTestId("cheque-routing-2")).toBeNull();
    });

    it("copies the pair from the row above in one click", () => {
        const rows = [
            cheque({ id: "c1", seqNo: 1, routingNumber: "033020010", draweeAccountNo: "0190000000001" }),
            cheque({ id: "c2", seqNo: 2 }),
        ];
        const onChange = renderGrid(rows);
        expect(screen.queryByTestId("cheque-micr-copy-0")).toBeNull();
        fireEvent.click(screen.getByTestId("cheque-micr-copy-1"));
        const next = onChange.mock.calls[0][0] as Cheque[];
        expect(next[1]).toMatchObject({ routingNumber: "033020010", draweeAccountNo: "0190000000001" });
        expect(next[0]).toBe(rows[0]);
    });

    it("reads in Arabic with no raw keys", () => {
        renderGrid([cheque({ id: "c1", seqNo: 1 })], vi.fn(), ar as typeof en, "ar");
        expect(screen.getByText("رقم التوجيه")).toBeInTheDocument();
        expect(screen.getByTestId("cheque-grid-micr-pending").textContent).not.toMatch(/micrPending|Leasing\./);
        expect(screen.getByTestId("cheque-routing-0")).toHaveAttribute("dir", "ltr");
    });
});
