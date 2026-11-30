import { cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { NextIntlClientProvider } from "next-intl";
import en from "../../../../messages/en.json";
import ar from "../../../../messages/ar.json";
import ContractReceiptButton from "../ContractReceiptButton";
import { saveResponse } from "@/lib/download";

vi.mock("@/lib/download", () => ({ saveResponse: vi.fn() }));

const fetchMock = vi.fn();

function renderButton(messages: typeof en = en, locale = "en") {
    return render(
        <NextIntlClientProvider locale={locale} messages={messages}>
            <ContractReceiptButton leaseId="lease-1" />
        </NextIntlClientProvider>,
    );
}

beforeEach(() => {
    fetchMock.mockReset();
    vi.mocked(saveResponse).mockReset();
    vi.stubGlobal("fetch", fetchMock);
});

afterEach(() => {
    cleanup();
    vi.unstubAllGlobals();
});

describe("ContractReceiptButton", () => {
    it("downloads the contract's receipt from the contract-receipt endpoint", async () => {
        const res = new Response("%PDF", { status: 200, headers: { "Content-Type": "application/pdf" } });
        fetchMock.mockResolvedValue(res);
        renderButton();

        const button = screen.getByTestId("contract-receipt-download");
        expect(button).toHaveTextContent("Contract receipt");
        fireEvent.click(button);

        await waitFor(() => expect(saveResponse).toHaveBeenCalledWith(res, "contract-receipt.pdf"));
        expect(fetchMock).toHaveBeenCalledWith("/api/proxy/v1/cheques/lease/lease-1/contract-receipt");
        expect(screen.queryByTestId("contract-receipt-error")).not.toBeInTheDocument();
    });

    it("shows the server's refusal and saves nothing", async () => {
        fetchMock.mockResolvedValue(new Response(JSON.stringify({ message: "The contract is not on the books yet" }),
            { status: 400, headers: { "Content-Type": "application/json" } }));
        renderButton();

        fireEvent.click(screen.getByTestId("contract-receipt-download"));

        expect(await screen.findByTestId("contract-receipt-error")).toHaveTextContent("The contract is not on the books yet");
        expect(saveResponse).not.toHaveBeenCalled();
    });

    it("falls back to its own message when the request fails outright", async () => {
        fetchMock.mockRejectedValue(new Error("offline"));
        renderButton();

        fireEvent.click(screen.getByTestId("contract-receipt-download"));

        expect(await screen.findByTestId("contract-receipt-error")).toHaveTextContent("Could not build the contract receipt.");
    });

    it("has its Arabic label", () => {
        renderButton(ar as unknown as typeof en, "ar");
        expect(screen.getByTestId("contract-receipt-download")).toHaveTextContent("إيصال العقد");
    });
});
