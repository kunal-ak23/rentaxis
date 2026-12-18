import { cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";
import { NextIntlClientProvider } from "next-intl";
import en from "../../../../messages/en.json";
import FollowUpSelect from "../FollowUpSelect";

afterEach(cleanup);

const renderSelect = () => render(
    <NextIntlClientProvider locale="en" messages={en}>
        <FollowUpSelect chequeId="c1" status="PROMISE_TO_PAY" at="2026-12-10T08:00:00Z" byName="Test Manager" />
    </NextIntlClientProvider>,
);

describe("FollowUpSelect (changeset 231)", () => {
    it("saves the new status at once and shows who set it", async () => {
        const fetchMock = vi.fn(async () => ({ ok: true, status: 200, json: async () => ({
            id: "f2", chequeId: "c1", status: "LEGAL_NOTICE", note: null, setBy: "u2", setByName: "Test Poster", setAt: "2026-12-17T09:00:00Z",
        }) }) as Response);
        global.fetch = fetchMock as unknown as typeof fetch;
        renderSelect();
        expect(screen.getByTestId("cheque-follow-up-by-c1")).toHaveTextContent("Test Manager");
        fireEvent.change(screen.getByTestId("cheque-follow-up-c1"), { target: { value: "LEGAL_NOTICE" } });
        await waitFor(() => expect(screen.getByTestId("cheque-follow-up-by-c1")).toHaveTextContent("Test Poster"));
        expect(fetchMock).toHaveBeenCalledWith("/api/proxy/v1/cheques/c1/follow-up", expect.objectContaining({ method: "PUT" }));
        const body = JSON.parse((fetchMock.mock.calls[0] as unknown as [string, RequestInit])[1].body as string);
        expect(body).toEqual({ status: "LEGAL_NOTICE", note: null });
    });

    it("puts the old status back and says so when the save fails", async () => {
        global.fetch = vi.fn(async () => ({ ok: false, status: 500, json: async () => ({}) }) as Response) as unknown as typeof fetch;
        renderSelect();
        fireEvent.change(screen.getByTestId("cheque-follow-up-c1"), { target: { value: "RESOLVED" } });
        expect(await screen.findByRole("alert")).toHaveTextContent(en.HomeTabs.followUpSaveFailed);
        expect(screen.getByTestId("cheque-follow-up-c1")).toHaveValue("PROMISE_TO_PAY");
    });
});
