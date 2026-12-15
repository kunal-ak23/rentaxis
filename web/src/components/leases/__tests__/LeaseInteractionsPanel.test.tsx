import { cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { describe, expect, it, vi, beforeEach, afterEach } from "vitest";
import LeaseInteractionsPanel from "../LeaseInteractionsPanel";

// Mock next-intl's useTranslations to return the key directly.
vi.mock("next-intl", () => ({
  useLocale: () => "en",
  useTranslations: () => (key: string, vars?: Record<string, unknown>) => {
    if (vars) return `${key}:${JSON.stringify(vars)}`;
    return key;
  },
}));

const interactions = [
  {
    id: "i1",
    leaseId: "L1",
    opportunityId: null,
    type: "SYSTEM_INTENT",
    direction: "INBOUND",
    occurredAt: "2026-05-01T10:00:00Z",
    summary: "Renter accepted the lease offer",
    outcome: "POSITIVE",
    followUpDate: null,
    createdBy: "system",
    createdByName: "System",
    createdAt: "2026-05-01T10:00:00Z",
  },
  {
    id: "i2",
    leaseId: "L1",
    opportunityId: null,
    type: "CALL",
    direction: "OUTBOUND",
    occurredAt: "2026-05-02T11:00:00Z",
    summary: "Called renter to discuss renewal terms",
    outcome: "NEUTRAL",
    followUpDate: "2026-05-10",
    createdBy: "u1",
    createdByName: "Jane Manager",
    createdAt: "2026-05-02T11:00:00Z",
  },
];

beforeEach(() => {
  global.fetch = vi.fn().mockResolvedValue({
    ok: true,
    json: async () => ({ content: interactions }),
  });
});

afterEach(() => {
  cleanup();
  vi.restoreAllMocks();
});

describe("LeaseInteractionsPanel", () => {
  it("renders both interactions after fetch resolves", async () => {
    render(<LeaseInteractionsPanel leaseId="L1" />);

    await waitFor(() => screen.getByText("Renter accepted the lease offer"));

    expect(screen.getByText("Called renter to discuss renewal terms")).toBeTruthy();
  });

  it("SYSTEM_INTENT item has border-blue-400 and opacity-80 classes", async () => {
    render(<LeaseInteractionsPanel leaseId="L1" />);

    await waitFor(() => screen.getByText("Renter accepted the lease offer"));

    const systemItem = screen.getByText("Renter accepted the lease offer").closest("li");
    expect(systemItem?.className).toContain("border-blue-400");
    expect(systemItem?.className).toContain("opacity-80");
  });

  it("CALL item has border-primary class", async () => {
    render(<LeaseInteractionsPanel leaseId="L1" />);

    await waitFor(() => screen.getByText("Called renter to discuss renewal terms"));

    const callItem = screen.getByText("Called renter to discuss renewal terms").closest("li");
    expect(callItem?.className).toContain("border-primary");
    expect(callItem?.className).not.toContain("border-blue-400");
  });

  it("Log interaction button is visible", async () => {
    render(<LeaseInteractionsPanel leaseId="L1" />);

    await waitFor(() => screen.getByText("Renter accepted the lease offer"));

    expect(screen.getByRole("button", { name: /logInteraction/ })).toBeTruthy();
  });

  it("shows an error state (not the empty state) on a non-ok response", async () => {
    global.fetch = vi.fn().mockResolvedValue({
      ok: false,
      status: 403,
      json: async () => ({ error: "Forbidden" }),
    });

    render(<LeaseInteractionsPanel leaseId="L1" />);

    await waitFor(() => screen.getByRole("alert"));

    expect(screen.getByText("errors.loadFailed")).toBeTruthy();
    expect(screen.queryByText("noInteractions")).toBeNull();
    expect(screen.getByRole("button", { name: /retry/ })).toBeTruthy();
  });

  it("shows an error state on network failure and recovers via retry", async () => {
    const fetchMock = vi
      .fn()
      .mockRejectedValueOnce(new Error("network down"))
      .mockResolvedValueOnce({
        ok: true,
        json: async () => ({ content: interactions }),
      });
    global.fetch = fetchMock;

    render(<LeaseInteractionsPanel leaseId="L1" />);

    await waitFor(() => screen.getByRole("alert"));
    expect(screen.getByText("errors.loadFailed")).toBeTruthy();

    fireEvent.click(screen.getByRole("button", { name: /retry/ }));

    await waitFor(() => screen.getByText("Renter accepted the lease offer"));
    expect(screen.queryByRole("alert")).toBeNull();
    expect(fetchMock).toHaveBeenCalledTimes(2);
  });

  const note = {
    ...interactions[1],
    id: "n1",
    type: "NOTE",
    direction: "INTERNAL",
    summary: "Security deposit assumed received in cash at import — confirm",
    outcome: null,
    followUpDate: null,
  };

  it("a note (the import's flags) has a Clear button for an admin that deletes it; other entries do not", async () => {
    const fetchMock = vi.fn().mockImplementation((url: string, init?: RequestInit) => {
      if (init?.method === "DELETE") return Promise.resolve({ ok: true });
      return Promise.resolve({ ok: true, json: async () => ({ content: [...interactions, note] }) });
    });
    global.fetch = fetchMock;
    vi.spyOn(window, "confirm").mockReturnValue(true);

    render(<LeaseInteractionsPanel leaseId="L1" canClearNotes />);

    await waitFor(() => screen.getByText(note.summary));
    const buttons = screen.getAllByRole("button", { name: "clearNote" });
    expect(buttons).toHaveLength(1);
    expect(buttons[0].closest("li")?.textContent).toContain(note.summary);

    fireEvent.click(buttons[0]);

    await waitFor(() =>
      expect(fetchMock).toHaveBeenCalledWith("/api/proxy/v1/leases/L1/interactions/n1", { method: "DELETE" }));
    expect(screen.queryByText("errors.clearFailed")).toBeNull();
  });

  it("offers no Clear to a role the DELETE refuses", async () => {
    global.fetch = vi.fn().mockResolvedValue({ ok: true, json: async () => ({ content: [...interactions, note] }) });

    render(<LeaseInteractionsPanel leaseId="L1" />);

    await waitFor(() => screen.getByText(note.summary));
    expect(screen.queryByRole("button", { name: "clearNote" })).toBeNull();
  });

  it("says so when the DELETE fails", async () => {
    global.fetch = vi.fn().mockImplementation((url: string, init?: RequestInit) => {
      if (init?.method === "DELETE") return Promise.resolve({ ok: false, status: 403 });
      return Promise.resolve({ ok: true, json: async () => ({ content: [...interactions, note] }) });
    });
    vi.spyOn(window, "confirm").mockReturnValue(true);

    render(<LeaseInteractionsPanel leaseId="L1" canClearNotes />);

    await waitFor(() => screen.getByText(note.summary));
    fireEvent.click(screen.getByRole("button", { name: "clearNote" }));

    await waitFor(() => screen.getByText("errors.clearFailed"));
    expect(screen.getByText(note.summary)).toBeTruthy();
  });
});
