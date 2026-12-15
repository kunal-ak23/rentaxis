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
    pdcsReturned: 45000, pdcsReturnedCount: 3, collected: 19500, stillHeld: 0, otherCharges: 4500,
};

function renderCard(locale: "en" | "ar" = "en", receivableBalance = -9904.11, depositsHeld = 3000) {
    return render(
        <NextIntlClientProvider locale={locale} messages={locale === "en" ? en : ar}>
            <TerminationFiguresCard figures={FIGURES} receivableBalance={receivableBalance} depositsHeld={depositsHeld} />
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
        expect(screen.getByTestId("tf-other-charges")).toHaveTextContent("4,500.00");
        expect(screen.getByTestId("tf-collected")).toHaveTextContent("19,500.00");
        expect(screen.queryByTestId("tf-still-held")).toBeNull();
        expect(screen.getByTestId("tf-tenant-account")).toHaveTextContent("9,904.11");
        expect(screen.getByTestId("tf-tenant-account").parentElement!).toHaveTextContent(en.Settlement.figuresRefundable);
        expect(screen.getByTestId("tf-deposit")).toHaveTextContent("3,000.00");
        expect(screen.getByTestId("tf-net")).toHaveTextContent("12,904.11");
        expect(screen.getByTestId("tf-net").parentElement!).toHaveTextContent(en.Settlement.figuresNetRefundable);
    });

    it("says due, not refundable, when the tenant owes more than the deposit", () => {
        renderCard("en", 5000, 3000);
        expect(screen.getByTestId("tf-tenant-account").parentElement!).toHaveTextContent(en.Settlement.figuresDue);
        expect(screen.getByTestId("tf-net")).toHaveTextContent("2,000.00");
        expect(screen.getByTestId("tf-net").parentElement!).toHaveTextContent(en.Settlement.figuresNetDue);
    });

    it("has Arabic labels and keeps the amounts left-to-right", () => {
        renderCard("ar");
        expect(screen.getByTestId("settlement-termination-figures")).toHaveTextContent(ar.Settlement.figuresTitle);
        expect(ar.Settlement.figuresTitle).not.toEqual(en.Settlement.figuresTitle);
        expect(screen.getByTestId("tf-net")).toHaveAttribute("dir", "ltr");
    });
});
