import { cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
vi.mock("next-intl", async () => (await import("@/test/intlMock")).englishIntl());
vi.mock("@/lib/api/handover", async () => {
    const actual = await vi.importActual<typeof import("@/lib/api/handover")>("@/lib/api/handover");
    return { ...actual, handoverApi: { get: vi.fn(), list: vi.fn(), advance: vi.fn(), returnFile: vi.fn() } };
});
import { handoverApi, type ContractHandover } from "@/lib/api/handover";
import { ApiError } from "@/lib/api/facilities";
import ContractHandoverPanel from "../ContractHandoverPanel";

const get = handoverApi.get as unknown as ReturnType<typeof vi.fn>;
const advance = handoverApi.advance as unknown as ReturnType<typeof vi.fn>;
const returnFile = handoverApi.returnFile as unknown as ReturnType<typeof vi.fn>;

const withLeasing: ContractHandover = {
    leaseId: "l1", stage: "WITH_LEASING", team: "LEASING", nextStage: "SUBMITTED_TO_ACCOUNTS",
    checklist: ["SIGNED_CONTRACT", "CHEQUES_COLLECTED", "TENANT_DOCUMENTS"], previousStage: null,
    expectedChequeCount: 4, otherInstalmentCount: 0, stageSince: null, history: [],
};
const submitted: ContractHandover = {
    leaseId: "l1", stage: "SUBMITTED_TO_ACCOUNTS", team: "ACCOUNTS", nextStage: "VERIFIED_BY_ACCOUNTS",
    checklist: ["LEDGER_CHECKED", "DOCUMENTS_COMPLETE", "CHEQUE_COUNT_MATCHES"], previousStage: "WITH_LEASING",
    expectedChequeCount: 4, otherInstalmentCount: 1, stageSince: "2026-12-01T08:00:00Z",
    history: [{
        id: "e1", fromStage: "WITH_LEASING", toStage: "SUBMITTED_TO_ACCOUNTS", action: "ADVANCE", note: "Blue folder",
        checkedItems: ["SIGNED_CONTRACT", "CHEQUES_COLLECTED", "TENANT_DOCUMENTS"], movedBy: "u1", movedByName: "Leasing Lead",
        movedAt: "2026-12-01T08:00:00Z",
    }],
};

beforeEach(() => {
    get.mockReset(); advance.mockReset(); returnFile.mockReset();
});
afterEach(cleanup);

describe("ContractHandoverPanel", () => {
    it("lets leasing submit only once every checklist item is ticked", async () => {
        get.mockResolvedValue(withLeasing);
        advance.mockResolvedValue(submitted);
        render(<ContractHandoverPanel leaseId="l1" role="PROPERTY_MANAGER" />);

        const button = await screen.findByTestId("handover-advance");
        expect(button).toHaveTextContent("Submit to accounts");
        expect(button).toBeDisabled();
        expect(screen.getByTestId("handover-step-WITH_LEASING")).toHaveAttribute("aria-current", "step");
        expect(screen.getByTestId("handover-no-history")).toBeInTheDocument();

        fireEvent.click(screen.getByTestId("handover-check-SIGNED_CONTRACT"));
        fireEvent.click(screen.getByTestId("handover-check-CHEQUES_COLLECTED"));
        expect(button).toBeDisabled();
        fireEvent.click(screen.getByTestId("handover-check-TENANT_DOCUMENTS"));
        expect(button).toBeEnabled();
        fireEvent.change(screen.getByTestId("handover-note"), { target: { value: " Blue folder " } });
        fireEvent.click(button);

        await waitFor(() => expect(advance).toHaveBeenCalledWith("l1", "SUBMITTED_TO_ACCOUNTS", {
            fromStage: "WITH_LEASING",
            checkedItems: ["SIGNED_CONTRACT", "CHEQUES_COLLECTED", "TENANT_DOCUMENTS"],
            note: "Blue folder",
        }));
        expect(await screen.findByText("Moved to Submitted to accounts")).toBeInTheDocument();
        expect(screen.getByText(/Leasing Lead/)).toBeInTheDocument();
        // A property manager waits for accounts now: no button, no return.
        expect(screen.queryByTestId("handover-advance")).toBeNull();
        expect(screen.queryByTestId("handover-return")).toBeNull();
        expect(screen.getByTestId("handover-next")).toHaveTextContent("waiting for Accounts");
    });

    it("shows the accountant the file waiting with leasing, read-only", async () => {
        get.mockResolvedValue(withLeasing);
        render(<ContractHandoverPanel leaseId="l1" role="ACCOUNTANT" />);
        await screen.findByTestId("handover-next");
        expect(screen.getByTestId("handover-next")).toHaveTextContent("waiting for Leasing");
        expect(screen.getByTestId("handover-check-SIGNED_CONTRACT")).toBeDisabled();
        expect(screen.queryByTestId("handover-advance")).toBeNull();
        expect(screen.queryByTestId("handover-return")).toBeNull();
    });

    it("shows accounts the expected cheque count and returns the file only with a note", async () => {
        get.mockResolvedValue(submitted);
        returnFile.mockResolvedValue({ ...withLeasing, history: submitted.history });
        render(<ContractHandoverPanel leaseId="l1" role="ACCOUNTANT" />);

        expect(await screen.findByTestId("handover-expected-cheques")).toHaveTextContent("Cheques on the contract's schedule: 4");
        expect(screen.getByTestId("handover-expected-cheques")).toHaveTextContent("paid other than by cheque: 1");
        expect(screen.getByText("(expected: 4)")).toBeInTheDocument();
        expect(screen.getByTestId("handover-advance")).toHaveTextContent("Mark verified");

        fireEvent.click(screen.getByTestId("handover-return"));
        const confirm = screen.getByTestId("handover-return-confirm");
        expect(confirm).toBeDisabled();
        fireEvent.change(screen.getByTestId("handover-return-note"), { target: { value: "Emirates ID copy missing" } });
        fireEvent.click(confirm);
        await waitFor(() => expect(returnFile).toHaveBeenCalledWith("l1", { fromStage: "SUBMITTED_TO_ACCOUNTS", note: "Emirates ID copy missing" }));
        await waitFor(() => expect(screen.getByTestId("handover-step-WITH_LEASING")).toHaveAttribute("aria-current", "step"));
    });

    it("reloads and says so when someone else moved the file meanwhile", async () => {
        get.mockResolvedValueOnce(withLeasing).mockResolvedValueOnce(submitted);
        advance.mockRejectedValue(new ApiError(409, "moved", JSON.stringify({ status: 409, code: "handover.moved" })));
        render(<ContractHandoverPanel leaseId="l1" role="TENANT_ADMIN" />);
        await screen.findByTestId("handover-advance");
        for (const item of withLeasing.checklist) fireEvent.click(screen.getByTestId(`handover-check-${item}`));
        fireEvent.click(screen.getByTestId("handover-advance"));
        expect(await screen.findByTestId("handover-error")).toHaveTextContent("Someone else moved this file meanwhile");
        await waitFor(() => expect(screen.getByTestId("handover-step-SUBMITTED_TO_ACCOUNTS")).toHaveAttribute("aria-current", "step"));
        expect(get).toHaveBeenCalledTimes(2);
    });

    it.each([
        ["HANDOVER_CHECKLIST_INCOMPLETE", "Tick every checklist item first."],
        ["HANDOVER_CHECKLIST_UNKNOWN_ITEM", "That checklist item is not on this step."],
    ])("names the server's refusal %s", async (code, text) => {
        get.mockResolvedValue(withLeasing);
        advance.mockRejectedValue(new ApiError(400, "x", JSON.stringify({ code })));
        render(<ContractHandoverPanel leaseId="l1" role="TENANT_ADMIN" />);
        await screen.findByTestId("handover-advance");
        for (const item of withLeasing.checklist) fireEvent.click(screen.getByTestId(`handover-check-${item}`));
        fireEvent.click(screen.getByTestId("handover-advance"));
        expect(await screen.findByTestId("handover-error")).toHaveTextContent(text);
    });

    it("shows a file filed before tracking with the system line and no person", async () => {
        get.mockResolvedValue({
            ...withLeasing, stage: "FILED", team: "ACCOUNTS", nextStage: null, checklist: [], previousStage: "CHEQUES_SENT_TO_BANK",
            history: [{
                id: "e0", fromStage: "WITH_LEASING", toStage: "FILED", action: "ADVANCE", note: null, checkedItems: [],
                movedBy: null, movedByName: null, movedAt: "2026-12-07T06:00:00Z", systemNote: "FILED_BEFORE_TRACKING",
            }],
        });
        render(<ContractHandoverPanel leaseId="l1" role="ACCOUNTANT" />);
        expect(await screen.findByTestId("handover-system-note")).toHaveTextContent("Filed before handover tracking");
        expect(screen.getByTestId("handover-history")).not.toHaveTextContent("A former user");
    });

    it("does not fail silently when the status cannot load", async () => {
        get.mockRejectedValueOnce(new Error("down")).mockResolvedValueOnce(withLeasing);
        render(<ContractHandoverPanel leaseId="l1" role="TENANT_ADMIN" />);
        expect(await screen.findByRole("alert")).toHaveTextContent("Couldn't load the contract file's status.");
        fireEvent.click(screen.getByRole("button", { name: "Retry" }));
        expect(await screen.findByTestId("handover-panel")).toBeInTheDocument();
    });

    it("has nothing left to do once filed", async () => {
        get.mockResolvedValue({ ...submitted, stage: "FILED", nextStage: null, checklist: [], previousStage: "CHEQUES_SENT_TO_BANK" });
        render(<ContractHandoverPanel leaseId="l1" role="ACCOUNTANT" />);
        expect(await screen.findByTestId("handover-done")).toHaveTextContent("The file is filed.");
        expect(screen.getByTestId("handover-return")).toHaveTextContent("Return to Cheques sent to bank");
    });
});

describe("ContractHandoverPanel third-party declaration (client meeting 7 Dec 2026)", () => {
    const withDeclaration: ContractHandover = {
        ...withLeasing,
        checklist: ["SIGNED_CONTRACT", "CHEQUES_COLLECTED", "TENANT_DOCUMENTS", "THIRD_PARTY_DECLARATION"],
        optionalItems: ["THIRD_PARTY_DECLARATION"],
    };

    it("lets leasing mark the declaration not applicable, and sends it apart from the ticks", async () => {
        get.mockResolvedValue(withDeclaration);
        advance.mockResolvedValue({ ...submitted, history: [{ ...submitted.history[0],
            notApplicableItems: ["THIRD_PARTY_DECLARATION"] }] });
        render(<ContractHandoverPanel leaseId="l1" role="PROPERTY_MANAGER" />);

        const button = await screen.findByTestId("handover-advance");
        for (const item of ["SIGNED_CONTRACT", "CHEQUES_COLLECTED", "TENANT_DOCUMENTS"]) {
            fireEvent.click(screen.getByTestId(`handover-check-${item}`));
        }
        expect(button).toBeDisabled();
        // Only the optional item has a "Not applicable" choice.
        expect(screen.queryByTestId("handover-na-SIGNED_CONTRACT")).toBeNull();
        fireEvent.click(screen.getByTestId("handover-check-THIRD_PARTY_DECLARATION"));
        fireEvent.click(screen.getByTestId("handover-na-THIRD_PARTY_DECLARATION"));
        // Not applicable clears the tick: never both.
        expect(screen.getByTestId("handover-check-THIRD_PARTY_DECLARATION")).not.toBeChecked();
        expect(button).toBeEnabled();
        fireEvent.click(button);

        await waitFor(() => expect(advance).toHaveBeenCalledWith("l1", "SUBMITTED_TO_ACCOUNTS", {
            fromStage: "WITH_LEASING",
            checkedItems: ["SIGNED_CONTRACT", "CHEQUES_COLLECTED", "TENANT_DOCUMENTS"],
            note: null,
            notApplicableItems: ["THIRD_PARTY_DECLARATION"],
        }));
        expect(await screen.findByTestId("handover-history-na")).toHaveTextContent(/Not applicable: Third-party payment declaration/);
    });
});
