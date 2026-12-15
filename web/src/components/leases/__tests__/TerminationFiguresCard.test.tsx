import { cleanup, render, screen } from "@testing-library/react";
import { afterEach, describe, expect, it } from "vitest";
import { NextIntlClientProvider } from "next-intl";
import en from "../../../../messages/en.json";
import ar from "../../../../messages/ar.json";
import TerminationFiguresCard from "../TerminationFiguresCard";
import type { TerminationFigures } from "@/lib/api/leasing";

/**
 * Client feedback, 14 Dec 2026: the client's own test — 60,000 a year from 1 Dec 2026,
 * terminated on 31 Dec after 31 days; 3,000 deposit and 1,500 admin fee; the first
 * 15,000 cheque, the deposit and the fee cleared; three cheques handed back
 * (`TerminationSettlementFiguresIT` pins the same numbers on the server).
 */
const FIGURES: TerminationFigures = {
    terminationDate: "2026-12-31", termDays: 365, daysOccupied: 31,
    contractRent: 60000, earnedToTermination: 5095.89, advanceReversed: 54904.11,
    feesReversed: 0, vatCharged: 0, vatReversed: 0,
    pdcsReturned: 45000, pdcsReturnedCount: 3, charges: 4500, collected: 19500, stillHeld: 0,
    adjustments: 0, tenantAccount: -9904.11, depositHeld: 3000,
};

function renderCard(figures: TerminationFigures = FIGURES, locale: "en" | "ar" = "en") {
    return render(
        <NextIntlClientProvider locale={locale} messages={locale === "en" ? en : ar}>
            <TerminationFiguresCard figures={figures} />
        </NextIntlClientProvider>,
    );
}

afterEach(cleanup);

describe("TerminationFiguresCard", () => {
    it("labels each figure the way the client adds them up", () => {
        renderCard();
        expect(screen.getByTestId("tf-contract-rent")).toHaveTextContent("60,000.00");
        expect(screen.getByTestId("tf-earned")).toHaveTextContent("5,095.89");
        expect(screen.getByTestId("tf-earned").parentElement!).toHaveTextContent("31 of 365 days");
        expect(screen.getByTestId("tf-advance-reversed")).toHaveTextContent("54,904.11");
        expect(screen.getByTestId("tf-pdcs-returned")).toHaveTextContent("45,000.00");
        expect(screen.getByTestId("tf-pdcs-returned").parentElement!).toHaveTextContent("(3)");
        expect(screen.getByTestId("tf-charges")).toHaveTextContent("+ 4,500.00");
        expect(screen.getByTestId("tf-collected")).toHaveTextContent("− 19,500.00");
        expect(screen.queryByTestId("tf-still-held")).toBeNull();
        expect(screen.queryByTestId("tf-adjustments")).toBeNull();
        expect(screen.queryByTestId("tf-vat-charged")).toBeNull();
        expect(screen.getByTestId("tf-tenant-account")).toHaveTextContent("9,904.11");
        expect(screen.getByTestId("tf-tenant-account").parentElement!).toHaveTextContent(en.Settlement.figuresRefundable);
        expect(screen.getByTestId("tf-deposit")).toHaveTextContent("3,000.00");
        expect(screen.getByTestId("tf-net")).toHaveTextContent("12,904.11");
        expect(screen.getByTestId("tf-net").parentElement!).toHaveTextContent(en.Settlement.figuresNetRefundable);
    });

    it("says due, not refundable, when the tenant owes more than the deposit", () => {
        renderCard({ ...FIGURES, tenantAccount: 5000, depositHeld: 3000 });
        expect(screen.getByTestId("tf-tenant-account").parentElement!).toHaveTextContent(en.Settlement.figuresDue);
        expect(screen.getByTestId("tf-net")).toHaveTextContent("2,000.00");
        expect(screen.getByTestId("tf-net").parentElement!).toHaveTextContent(en.Settlement.figuresNetDue);
    });

    it("shows a credit note as a minus adjustment, never '+ -'", () => {
        renderCard({ ...FIGURES, adjustments: -500, tenantAccount: -10404.11 });
        const adj = screen.getByTestId("tf-adjustments");
        expect(adj).toHaveTextContent("− 500.00");
        expect(adj.textContent).not.toContain("+");
        expect(adj.textContent).not.toContain("-500");
        expect(adj.parentElement!).toHaveTextContent(en.Settlement.figuresAdjustments);
    });

    it("on a VAT lease shows the VAT charged and handed back as lines of their own", () => {
        renderCard({ ...FIGURES, vatCharged: 3000, vatReversed: 2745.21, tenantAccount: -10399.32 });
        expect(screen.getByTestId("tf-vat-charged")).toHaveTextContent("+ 3,000.00");
        expect(screen.getByTestId("tf-vat-reversed")).toHaveTextContent("− 2,745.21");
        expect(screen.getByTestId("tf-advance-reversed")).toHaveTextContent("54,904.11");
        expect(screen.getByTestId("tf-advance-reversed").parentElement!).toHaveTextContent(/net of VAT/);
    });

    it("has Arabic labels and keeps each amount and its sign one left-to-right run", () => {
        renderCard({ ...FIGURES, adjustments: -500 }, "ar");
        expect(screen.getByTestId("settlement-termination-figures")).toHaveTextContent(ar.Settlement.figuresTitle);
        expect(ar.Settlement.figuresTitle).not.toEqual(en.Settlement.figuresTitle);
        for (const id of ["tf-net", "tf-collected", "tf-adjustments"]) {
            const bdi = screen.getByTestId(id).querySelector("bdi");
            expect(bdi).not.toBeNull();
            expect(bdi).toHaveAttribute("dir", "ltr");
        }
        expect(screen.getByTestId("tf-adjustments").querySelector("bdi")!.textContent).toBe("− 500.00");
        expect(screen.getByTestId("tf-collected").querySelector("bdi")!.textContent).toBe("− 19,500.00");
    });
});
