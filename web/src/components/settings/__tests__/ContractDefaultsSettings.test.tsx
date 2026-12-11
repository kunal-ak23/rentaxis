import { cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { fetchRouter } from "@/test/fetchRouter";

vi.mock("next-intl", () => ({ useTranslations: () => (k: string) => k }));

import ContractDefaultsSettings from "../ContractDefaultsSettings";

let api: ReturnType<typeof fetchRouter>;
beforeEach(() => {
    api = fetchRouter();
    api.on("GET", "/settings/org/contract-defaults", { body: { depositPercent: 5, adminFee: 1500 } });
    api.on("PUT", "/settings/org/contract-defaults", c => ({ body: c.body }));
});
afterEach(() => { cleanup(); vi.restoreAllMocks(); });

describe("Contract defaults setting (#3.1)", () => {
    it("shows the organisation's defaults and saves new ones", async () => {
        render(<ContractDefaultsSettings />);
        const pct = await screen.findByLabelText("contractDefaultsDepositPercent") as HTMLInputElement;
        await waitFor(() => expect(pct.value).toBe("5"));
        expect((screen.getByLabelText("contractDefaultsAdminFee") as HTMLInputElement).value).toBe("1500");
        fireEvent.change(pct, { target: { value: "7.5" } });
        fireEvent.click(screen.getByTestId("contract-defaults-save"));
        await waitFor(() => expect(api.callsTo("PUT", "/contract-defaults")).toHaveLength(1));
        expect(api.callsTo("PUT", "/contract-defaults")[0].body).toEqual({ depositPercent: 7.5, adminFee: 1500 });
        expect(await screen.findByText("contractDefaultsSaved")).toBeTruthy();
    });

    it("refuses a percentage over 100 or a negative fee without calling the server", async () => {
        render(<ContractDefaultsSettings />);
        const pct = await screen.findByLabelText("contractDefaultsDepositPercent") as HTMLInputElement;
        await waitFor(() => expect(pct.value).toBe("5"));
        fireEvent.change(pct, { target: { value: "101" } });
        fireEvent.click(screen.getByTestId("contract-defaults-save"));
        expect(await screen.findByText("contractDefaultsInvalid")).toBeTruthy();
        fireEvent.change(pct, { target: { value: "5" } });
        fireEvent.change(screen.getByLabelText("contractDefaultsAdminFee"), { target: { value: "-1" } });
        fireEvent.click(screen.getByTestId("contract-defaults-save"));
        expect(await screen.findByText("contractDefaultsInvalid")).toBeTruthy();
        expect(api.callsTo("PUT", "/contract-defaults")).toHaveLength(0);
    });
});
