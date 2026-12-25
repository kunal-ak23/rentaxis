import { cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";
import { NextIntlClientProvider } from "next-intl";
import en from "../../../../messages/en.json";
import ReceivedBackDate from "../ReceivedBackDate";

afterEach(cleanup);

const renderDate = (value: string | null = "2026-12-10") => render(
    <NextIntlClientProvider locale="en" messages={en}>
        <ReceivedBackDate chequeId="c1" value={value} bouncedOn="2026-12-01" at="2026-12-10T08:00:00Z" byName="Test Manager" />
    </NextIntlClientProvider>,
);

const ok = (body: unknown) => ({ ok: true, status: 200, json: async () => body, text: async () => JSON.stringify(body) }) as Response;

describe("ReceivedBackDate (changeset 235)", () => {
    it("saves the day the cheque came back at once and shows who set it", async () => {
        const fetchMock = vi.fn(async () => ok({ chequeId: "c1", receivedBackOn: "2026-12-12", setAt: "2026-12-20T09:00:00Z", setByName: "Test Accountant" }));
        global.fetch = fetchMock as unknown as typeof fetch;
        renderDate();
        expect(screen.getByTestId("cheque-received-back-by-c1")).toHaveTextContent("Set by Test Manager on 10/12/2026");
        expect(screen.getByTestId("cheque-received-back-c1")).toHaveAttribute("min", "2026-12-01");
        fireEvent.change(screen.getByTestId("cheque-received-back-c1"), { target: { value: "2026-12-12" } });
        await waitFor(() => expect(screen.getByTestId("cheque-received-back-by-c1")).toHaveTextContent("Test Accountant"));
        expect(fetchMock).toHaveBeenCalledWith("/api/proxy/v1/cheques/c1/received-back", expect.objectContaining({ method: "PUT" }));
        const body = JSON.parse((fetchMock.mock.calls[0] as unknown as [string, RequestInit])[1].body as string);
        expect(body).toEqual({ date: "2026-12-12" });
        expect(screen.getByTestId("cheque-received-back-c1")).toHaveValue("2026-12-12");
    });

    it("clears the date with a null", async () => {
        const fetchMock = vi.fn(async () => ok({ chequeId: "c1", receivedBackOn: null, setAt: "2026-12-20T09:00:00Z", setByName: "Test Accountant" }));
        global.fetch = fetchMock as unknown as typeof fetch;
        renderDate();
        fireEvent.change(screen.getByTestId("cheque-received-back-c1"), { target: { value: "" } });
        await waitFor(() => expect(fetchMock).toHaveBeenCalled());
        const body = JSON.parse((fetchMock.mock.calls[0] as unknown as [string, RequestInit])[1].body as string);
        expect(body).toEqual({ date: null });
        await waitFor(() => expect(screen.queryByTestId("cheque-received-back-by-c1")).not.toBeInTheDocument());
    });

    it("says why the server refused and puts the old day back", async () => {
        const refusal = { error: true, status: 400, message: "The cheque bounced on 2026-12-01; ...",
            code: "cheque.receivedBackBeforeBounce", args: { date: "2026-11-30", bounced: "2026-12-01" } };
        global.fetch = vi.fn(async () => ({ ok: false, status: 400, json: async () => refusal, text: async () => JSON.stringify(refusal) }) as Response) as unknown as typeof fetch;
        renderDate();
        fireEvent.change(screen.getByTestId("cheque-received-back-c1"), { target: { value: "2026-11-30" } });
        expect(await screen.findByRole("alert")).toHaveTextContent(
            "The cheque bounced on 2026-12-01; it cannot have come back from the bank on 2026-11-30, before that.");
        expect(screen.getByTestId("cheque-received-back-c1")).toHaveValue("2026-12-10");
    });
});
