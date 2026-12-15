import { cleanup, render, screen, fireEvent, waitFor } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";

const push = vi.fn();

vi.mock("@/i18n/routing", () => ({
    Link: ({ href, children, ...rest }: { href: string; children: React.ReactNode }) => (
        <a href={href} {...rest}>{children}</a>
    ),
    useRouter: () => ({ push }),
}));
vi.mock("next-intl", () => ({
    useTranslations: () => (key: string) => key,
    useLocale: () => "en",
}));
vi.mock("next-auth/react", () => ({
    useSession: () => ({ data: { user: { role: "TENANT_ADMIN" } } }),
}));
// Heavy children irrelevant to click behavior.
vi.mock("../LeaseWizard", () => ({ default: () => null }));
vi.mock("@/components/ui/Pagination", () => ({ Pagination: () => null }));
vi.mock("@/components/ui/confirm-dialog", () => ({ ConfirmDialog: () => null }));

import LeasesPage from "../page";

const LEASE = {
    id: "lease-123",
    unitIdentifier: "A-101",
    renterName: "Jane Tenant",
    propertyName: "Sample Oasis",
    startDate: "2026-01-01",
    endDate: "2026-12-31",
    rentAmount: 60000,
    monthlyRent: 5000,
    paymentTerms: 12,
    status: "DRAFT",
    hasContract: false,
};
const DETAIL_PATH = "/dashboard/leases/lease-123";

beforeEach(() => {
    // The list keeps its filters in the URL, and jsdom keeps the URL between tests.
    window.history.replaceState(null, "", "/");
    push.mockClear();
    global.fetch = vi.fn(async (url: unknown) => {
        const u = String(url);
        if (u.includes("/leases/paged")) {
            return { ok: true, json: async () => ({ content: [LEASE], totalElements: 1, totalPages: 1, number: 0 }) } as Response;
        }
        return { ok: true, json: async () => [] } as Response;
    }) as unknown as typeof fetch;
});

afterEach(() => {
    cleanup();
    vi.restoreAllMocks();
});

describe("Leases list click-through", () => {
    it("navigates to the lease detail when a TABLE row is clicked", async () => {
        render(<LeasesPage />);
        // default view is table; wait for the row to render
        const cell = await screen.findByText("Jane Tenant");
        fireEvent.click(cell);
        expect(push).toHaveBeenCalledWith(DETAIL_PATH);
    });

    it("navigates to the lease detail when a CARD is clicked", async () => {
        render(<LeasesPage />);
        await screen.findByText("Jane Tenant");

        fireEvent.click(screen.getByRole("button", { name: /cards/i }));

        // card heading is `${t("unit")} A-101` -> "unit A-101" with passthrough t
        const cardHeading = await screen.findByText(/A-101/);
        push.mockClear();
        fireEvent.click(cardHeading);
        expect(push).toHaveBeenCalledWith(DETAIL_PATH);
    });

    it("does NOT navigate when an action button inside a card is clicked", async () => {
        render(<LeasesPage />);
        await screen.findByText("Jane Tenant");
        fireEvent.click(screen.getByRole("button", { name: /cards/i }));
        await screen.findByText(/A-101/);

        push.mockClear();
        // Opening the card's ⋯ menu and choosing "Docs" (a modal) never navigates —
        // stopPropagation must keep the card from firing on either click.
        fireEvent.click(screen.getByTestId("lease-card-menu-lease-123"));
        expect(push).not.toHaveBeenCalled();
        fireEvent.click(screen.getByRole("menuitem", { name: /docs/i }));
        expect(push).not.toHaveBeenCalled();
    });

    /** Client ask 14 Dec 2026: Ctrl/Cmd-click and middle-click open a new tab, as on a link. */
    it("opens the contract in a new browser tab on Ctrl-click or middle-click of a TABLE row", async () => {
        const windowOpen = vi.fn();
        vi.stubGlobal("open", windowOpen);
        try {
            render(<LeasesPage />);
            const cell = await screen.findByText("Jane Tenant");
            fireEvent.click(cell, { ctrlKey: true });
            fireEvent(cell, new MouseEvent("auxclick", { bubbles: true, cancelable: true, button: 1 }));
            expect(windowOpen).toHaveBeenCalledTimes(2);
            expect(windowOpen).toHaveBeenCalledWith("/en" + DETAIL_PATH, "_blank", "noopener");
            expect(push).not.toHaveBeenCalled();
        } finally {
            vi.unstubAllGlobals();
        }
    });

    it("gives each TABLE row a real link, so the browser can open it in a new tab itself", async () => {
        render(<LeasesPage />);
        await screen.findByText("Jane Tenant");
        const link = screen.getByTestId("lease-row-link-lease-123");
        expect(link.tagName).toBe("A");
        expect(link).toHaveAttribute("href", DETAIL_PATH);
        // A plain click on it still opens in place, once.
        fireEvent.click(link);
        expect(push).toHaveBeenCalledTimes(1);
        expect(push).toHaveBeenCalledWith(DETAIL_PATH);
    });

    /** Client ask 14 Dec 2026: a terminated contract shows its termination date in the list. */
    it("shows a terminated contract's termination date beside its status", async () => {
        global.fetch = vi.fn(async (url: unknown) => {
            const u = String(url);
            if (u.includes("/leases/paged")) {
                return { ok: true, json: async () => ({
                    content: [{ ...LEASE, status: "TERMINATED", terminatedOn: "2026-06-30" }], totalElements: 1, totalPages: 1, number: 0,
                }) } as Response;
            }
            return { ok: true, json: async () => [] } as Response;
        }) as unknown as typeof fetch;
        render(<LeasesPage />);
        await screen.findByText("Jane Tenant");
        // Passthrough t: the key, with the date beside the status.
        expect(screen.getByTestId("lease-terminated-on-lease-123")).toHaveTextContent("terminatedOnChip");
    });
});
