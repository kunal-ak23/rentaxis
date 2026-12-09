import { Suspense } from "react";
import { act, cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { NextIntlClientProvider } from "next-intl";
import en from "../../../../../../../../messages/en.json";
import ar from "../../../../../../../../messages/ar.json";

vi.mock("@/i18n/routing", () => ({
    Link: ({ href, children, ...rest }: { href: string; children: React.ReactNode }) => (
        <a href={href} {...rest}>{children}</a>
    ),
}));
vi.mock("next-auth/react", () => ({ useSession: () => ({ data: { user: { role: "TENANT_ADMIN", name: "U", tenantId: "t1" } } }) }));
vi.mock("@/hooks/useTenantFeatures", () => ({ useTenantFeatures: () => ({ isEnabled: () => false }) }));

import UnitsPage from "../page";

const unit = (id: string, sizeSqft: number, areaUnit?: string) => ({
    id, unitNumber: id === "u1" ? "101" : "102", type: "BHK1", sizeSqft, areaUnit, status: "VACANT", occupancy: "VACANT",
    nextLeaseStart: null, nextTenantName: null, expectedRent: 50000, actualRent: 0, currentTenantName: null,
    dewaPremiseNumber: null,
});
const json = (body: unknown, ok = true, status = 200) => ({ ok, status, json: async () => body, text: async () => JSON.stringify(body) }) as unknown as Response;

let posts: { url: string; body: string }[] = [];

beforeEach(() => {
    posts = [];
    global.fetch = vi.fn(async (url: unknown, init?: RequestInit) => {
        const u = String(url);
        if (init?.method === "POST") { posts.push({ url: u, body: String(init.body) }); return json(unit("u9", 1)); }
        if (u.includes("/units/paged")) {
            return json({ content: [unit("u1", 1076.39, "SQM"), unit("u2", 850, "SQFT")], totalElements: 2, totalPages: 1, number: 0, size: 200 });
        }
        return json([]);
    }) as unknown as typeof fetch;
});
afterEach(() => { cleanup(); vi.restoreAllMocks(); });

async function renderPage(locale: "en" | "ar" = "en") {
    await act(async () => {
        render(
            <NextIntlClientProvider locale={locale} messages={locale === "en" ? en : ar}>
                <Suspense fallback={null}><UnitsPage params={Promise.resolve({ id: "prop-1" })} /></Suspense>
            </NextIntlClientProvider>,
        );
    });
}

describe("Units — size in sq ft or sq m (changeset 209)", () => {
    it("shows each unit's size in the unit it was entered in", async () => {
        await renderPage();
        expect(await screen.findByText("100 sq m")).toBeTruthy();
        expect(screen.getByText("850 sq ft")).toBeTruthy();
    });

    it("shows the units in Arabic too", async () => {
        await renderPage("ar");
        expect(await screen.findByText(`100 ${ar.MasterData.areaUnitSQM}`)).toBeTruthy();
    });

    it("sends a size typed in square metres as square feet, with the unit", async () => {
        await renderPage();
        fireEvent.click((await screen.findAllByText(en.MasterData.addProperty))[0]);
        fireEvent.change(screen.getByPlaceholderText("e.g. 101"), { target: { value: "103" } });
        const area = screen.getByTestId("unit-area-unit") as HTMLSelectElement;
        expect(Array.from(area.options).map(o => o.textContent)).toEqual(["sq ft", "sq m"]);
        fireEvent.change(area, { target: { value: "SQM" } });
        const size = area.parentElement!.querySelector("input")!;
        fireEvent.change(size, { target: { value: "100" } });
        fireEvent.submit(area.closest("form")!);
        await waitFor(() => expect(posts).toHaveLength(1));
        const body = JSON.parse(posts[0].body);
        expect(body.sizeSqft).toBe(1076.39);
        expect(body.areaUnit).toBe("SQM");
    });
});
