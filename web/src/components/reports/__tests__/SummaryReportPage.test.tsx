import { cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";
vi.mock("next-intl", async () => (await import("@/test/intlMock")).englishIntl());
vi.mock("next/navigation", () => ({ useSearchParams: () => new URLSearchParams(""), useRouter: () => ({ replace: vi.fn() }), usePathname: () => "/" }));
vi.mock("next-auth/react", () => ({ useSession: () => ({ data: { user: { role: role.current } } }) }));
vi.mock("@/components/finance/useNameLookup", () => ({
    useNameLookup: () => ({ options: [{ id: "p1", label: "Sample Tower" }], name: () => null }),
}));
vi.mock("@/i18n/routing", () => ({
    Link: ({ href, children, ...rest }: { href: string; children: React.ReactNode }) => <a href={href} {...rest}>{children}</a>,
}));
import SummaryReportPage, { readSummaryQuery, SUMMARY_REPORTS } from "../SummaryReportPage";
import { grid } from "./grid.fixture";

const role = vi.hoisted(() => ({ current: "ACCOUNTANT" }));
const realFetch = global.fetch;
afterEach(() => { cleanup(); global.fetch = realFetch; role.current = "ACCOUNTANT"; localStorage.clear(); });
import { summaryReportsApi } from "@/lib/api/reports";
import { REPORT_CATALOG } from "@/lib/reports/catalog";

describe("summary reports", () => {
    it("defaults a balance report to today and a period report to this month", () => {
        expect(readSummaryQuery(new URLSearchParams(""), { dates: "asOf" }, "2026-12-06")).toEqual({ asOf: "2026-12-06" });
        expect(readSummaryQuery(new URLSearchParams(""), { dates: "period" }, "2026-12-06"))
            .toEqual({ from: "2026-12-01", to: "2026-12-06" });
        expect(readSummaryQuery(new URLSearchParams("asOf=2026-10-31&propertyId=p1&onlyWithBalance=true"), { dates: "asOf" }, "2026-12-06"))
            .toEqual({ asOf: "2026-10-31", propertyId: "p1", onlyWithBalance: true });
    });

    it("asks the backend for the report, its filter and the hidden columns", () => {
        expect(summaryReportsApi.fileUrl("tenant-outstanding", "xlsx", { asOf: "2026-12-06", onlyWithBalance: true }, "ar", ["units"]))
            .toBe("/api/proxy/v1/finance/reports/tenant-outstanding.xlsx?asOf=2026-12-06&onlyWithBalance=true&hide=units&lang=ar");
        expect(summaryReportsApi.fileUrl("cheque-bounces", "csv", { from: "2026-12-01", to: "2026-12-06", propertyId: "" }, "en"))
            .toBe("/api/proxy/v1/finance/reports/cheque-bounces.csv?from=2026-12-01&to=2026-12-06&lang=en");
    });

    it("has a catalog entry, under a menu heading, for every summary report", () => {
        const backendKey: Record<string, string> = {
            "tenant-outstanding": "tenant-outstanding", "ar-ageing": "ar-ageing", "unit-receivables": "unit-receivables",
            "cheque-bounces": "cheque-bounces", "advances-paid": "advances-paid", "revenue-recognition": "revenue-recognition",
            "lease-dump": "lease-dump", "supplier-ledger": "supplier-ledger", "rent-roll": "rent-roll",
            "non-renewal": "non-renewal",
        };
        for (const key of Object.keys(SUMMARY_REPORTS)) {
            const entry = REPORT_CATALOG.find(r => r.key === backendKey[key]);
            expect(entry?.nav, key).toBeTruthy();
            expect(entry!.permission, key).toBe(SUMMARY_REPORTS[key as keyof typeof SUMMARY_REPORTS].permission);
        }
    });

    it("loads today's report at once, and Apply asks again with the bar's filter", async () => {
        const calls: string[] = [];
        global.fetch = vi.fn(async (url: RequestInfo | URL) => {
            calls.push(String(url));
            return new Response(JSON.stringify(grid), { status: 200, headers: { "Content-Type": "application/json" } });
        }) as typeof fetch;
        render(<SummaryReportPage report="tenant-outstanding" />);
        await waitFor(() => expect(screen.getAllByTestId("grid-row").length).toBeGreaterThan(0));
        expect(calls[0]).toMatch(/^\/api\/proxy\/v1\/finance\/reports\/tenant-outstanding\?asOf=\d{4}-\d{2}-\d{2}&page=0&lang=en$/);

        fireEvent.change(screen.getByLabelText("Property"), { target: { value: "p1" } });
        fireEvent.click(screen.getByRole("checkbox"));
        fireEvent.click(screen.getByTestId("summary-apply"));
        await waitFor(() => expect(calls).toHaveLength(2));
        expect(calls[1]).toContain("propertyId=p1");
        expect(calls[1]).toContain("onlyWithBalance=true");
    });

    it("reads the AR Ageing's basis, buckets and rows from the URL, ignoring anything else", () => {
        const cfg = SUMMARY_REPORTS["ar-ageing"];
        expect(readSummaryQuery(new URLSearchParams("basis=DUE&buckets=STANDARD&view=CONTRACT"), cfg, "2027-12-31"))
            .toEqual({ asOf: "2027-12-31", basis: "DUE", buckets: "STANDARD", view: "CONTRACT" });
        expect(readSummaryQuery(new URLSearchParams("basis=weekly&view=x"), cfg, "2027-12-31")).toEqual({ asOf: "2027-12-31" });
        // The client's 0-30 / 31-60 / 61-90 / 90+ set (14 Dec 2026).
        expect(readSummaryQuery(new URLSearchParams("buckets=NINETY"), cfg, "2027-12-31"))
            .toEqual({ asOf: "2027-12-31", buckets: "NINETY" });
        // Another report never picks them up.
        expect(readSummaryQuery(new URLSearchParams("basis=DUE"), SUMMARY_REPORTS["tenant-outstanding"], "2027-12-31"))
            .toEqual({ asOf: "2027-12-31" });
        expect(summaryReportsApi.fileUrl("ar-ageing", "pdf", { asOf: "2027-12-31", basis: "DUE", buckets: "STANDARD", view: "CONTRACT" }, "ar"))
            .toBe("/api/proxy/v1/finance/reports/ar-ageing.pdf?asOf=2027-12-31&basis=DUE&buckets=STANDARD&view=CONTRACT&lang=ar");
    });

    it("opens the AR Ageing by invoice date in 30-day buckets per tenant, and Apply sends the pickers", async () => {
        const calls: string[] = [];
        global.fetch = vi.fn(async (url: RequestInfo | URL) => {
            calls.push(String(url));
            return new Response(JSON.stringify(grid), { status: 200, headers: { "Content-Type": "application/json" } });
        }) as typeof fetch;
        render(<SummaryReportPage report="ar-ageing" />);
        await waitFor(() => expect(calls).toHaveLength(1));
        // The first call leaves the pickers to the backend's defaults, which the bar shows.
        expect(calls[0]).not.toMatch(/basis=|buckets=|view=/);
        expect((screen.getByTestId("ageing-basis") as HTMLSelectElement).value).toBe("INVOICE");
        expect((screen.getByTestId("ageing-buckets") as HTMLSelectElement).value).toBe("MONTHLY");
        expect((screen.getByTestId("ageing-view") as HTMLSelectElement).value).toBe("TENANT");
        expect(screen.getByLabelText("Ageing by")).toBeTruthy();

        fireEvent.change(screen.getByTestId("ageing-basis"), { target: { value: "DUE" } });
        fireEvent.change(screen.getByTestId("ageing-buckets"), { target: { value: "STANDARD" } });
        fireEvent.change(screen.getByTestId("ageing-view"), { target: { value: "CONTRACT" } });
        fireEvent.click(screen.getByTestId("summary-apply"));
        await waitFor(() => expect(calls).toHaveLength(2));
        expect(calls[1]).toContain("basis=DUE&buckets=STANDARD&view=CONTRACT");
    });

    it("sends no hidden Unit with the AR Ageing by tenant, which has no Unit column; by contract it does", async () => {
        localStorage.setItem("summaryReport.ar-ageing.hiddenColumns", JSON.stringify(["unit", "pastDue"]));
        const calls: string[] = [];
        global.fetch = vi.fn(async (url: RequestInfo | URL) => {
            calls.push(String(url));
            return new Response(JSON.stringify(grid), { status: 200, headers: { "Content-Type": "application/json" } });
        }) as typeof fetch;
        const exportCsv = async () => {
            const before = calls.length;
            fireEvent.click(screen.getByTestId("report-export"));
            fireEvent.click(screen.getByRole("menuitem", { name: "CSV" }));
            await waitFor(() => expect(calls.length).toBe(before + 1));
            const hide = new URL(calls[before], "http://x").searchParams.getAll("hide");
            return hide.flatMap(h => h.split(",")).sort();
        };
        render(<SummaryReportPage report="ar-ageing" />);
        await waitFor(() => expect(screen.getAllByTestId("grid-row").length).toBeGreaterThan(0));
        expect(await exportCsv()).toEqual(["pastDue"]);

        fireEvent.change(screen.getByTestId("ageing-view"), { target: { value: "CONTRACT" } });
        fireEvent.click(screen.getByTestId("summary-apply"));
        await waitFor(() => expect(calls.some(u => u.includes("view=CONTRACT") && !u.includes(".csv"))).toBe(true));
        expect(await exportCsv()).toEqual(["pastDue", "unit"]);
    });

    it("shows no ageing pickers on the other summary reports", async () => {
        global.fetch = vi.fn(async () => new Response(JSON.stringify(grid), { status: 200,
            headers: { "Content-Type": "application/json" } })) as typeof fetch;
        render(<SummaryReportPage report="tenant-outstanding" />);
        await waitFor(() => expect(screen.getAllByTestId("grid-row").length).toBeGreaterThan(0));
        expect(screen.queryByTestId("ageing-basis")).toBeNull();
    });

    it("refuses a role without the report's permission, and asks the server nothing", () => {
        role.current = "PROPERTY_MANAGER";
        global.fetch = vi.fn() as typeof fetch;
        render(<SummaryReportPage report="advances-paid" />);
        expect(global.fetch).not.toHaveBeenCalled();
    });

    describe("Lease Dump", () => {
        const respond = (calls: string[]) => {
            global.fetch = vi.fn(async (url: RequestInfo | URL) => {
                calls.push(String(url));
                return new Response(JSON.stringify(grid), { status: 200, headers: { "Content-Type": "application/json" } });
            }) as typeof fetch;
        };

        it("takes no date unless one is given and reads the status from the address", () => {
            expect(readSummaryQuery(new URLSearchParams(""), SUMMARY_REPORTS["lease-dump"], "2026-12-10")).toEqual({});
            expect(readSummaryQuery(new URLSearchParams("asOf=2027-11-01&state=RENEWED"), SUMMARY_REPORTS["lease-dump"], "2026-12-10"))
                .toEqual({ asOf: "2027-11-01", state: "RENEWED" });
            // A state the backend does not know is dropped, not sent.
            expect(readSummaryQuery(new URLSearchParams("state=CLOSED"), SUMMARY_REPORTS["lease-dump"], "2026-12-10")).toEqual({});
            expect(readSummaryQuery(new URLSearchParams("status=TERMINATED&propertyId=p1"), SUMMARY_REPORTS["lease-dump"], "2026-12-10"))
                .toEqual({ propertyId: "p1", status: "TERMINATED" });
            // A status the backend does not know is dropped, not sent.
            expect(readSummaryQuery(new URLSearchParams("status=NOPE"), SUMMARY_REPORTS["lease-dump"], "2026-12-10")).toEqual({});
        });

        it("asks for the whole report as Excel or CSV with the filter and the hidden columns", () => {
            expect(summaryReportsApi.fileUrl("lease-dump", "xlsx", { propertyId: "p1", status: "ACTIVE" }, "ar", ["ejari"]))
                .toBe("/api/proxy/v1/finance/reports/lease-dump.xlsx?propertyId=p1&status=ACTIVE&hide=ejari&lang=ar");
            expect(summaryReportsApi.fileUrl("lease-dump", "csv", {}, "en"))
                .toBe("/api/proxy/v1/finance/reports/lease-dump.csv?lang=en");
            expect(summaryReportsApi.fileUrl("lease-dump", "xlsx", { asOf: "2027-11-01", state: "ACTIVE" }, "en"))
                .toBe("/api/proxy/v1/finance/reports/lease-dump.xlsx?asOf=2027-11-01&state=ACTIVE&lang=en");
        });

        it("is open to the lease readers, a property manager included, and to nobody else", () => {
            const entry = REPORT_CATALOG.find(r => r.key === "lease-dump")!;
            expect(entry.permission).toBe("canViewLeases");
            expect(entry.pmScoped).toBe(true);
            expect(entry.formats).toEqual(["xlsx", "csv"]);
        });

        it("loads every contract at once, narrows by building and status, and exports Excel and CSV only", async () => {
            role.current = "PROPERTY_MANAGER";
            const calls: string[] = [];
            respond(calls);
            render(<SummaryReportPage report="lease-dump" />);
            await waitFor(() => expect(screen.getAllByTestId("grid-row").length).toBeGreaterThan(0));
            expect(calls[0]).toBe("/api/proxy/v1/finance/reports/lease-dump?page=0&lang=en");
            // The day is optional and blank: the report runs from the beginning.
            expect((screen.getByLabelText("As of") as HTMLInputElement).value).toBe("");

            fireEvent.change(screen.getByLabelText("Property"), { target: { value: "p1" } });
            fireEvent.change(screen.getByLabelText("Contract status"), { target: { value: "TERMINATED" } });
            fireEvent.click(screen.getByTestId("summary-apply"));
            await waitFor(() => expect(calls).toHaveLength(2));
            expect(calls[1]).toContain("propertyId=p1");
            expect(calls[1]).toContain("status=TERMINATED");
            expect(calls[1]).not.toContain("asOf=");

            // Till a day, and only the contracts renewed by then.
            fireEvent.change(screen.getByLabelText("As of"), { target: { value: "2027-11-01" } });
            fireEvent.change(screen.getByLabelText("Status on the day"), { target: { value: "RENEWED" } });
            fireEvent.click(screen.getByTestId("summary-apply"));
            await waitFor(() => expect(calls).toHaveLength(3));
            expect(calls[2]).toContain("asOf=2027-11-01");
            expect(calls[2]).toContain("state=RENEWED");

            fireEvent.click(screen.getByRole("button", { name: /Export/ }));
            expect(screen.getByText("Excel (PACT layout)")).toBeInTheDocument();
            expect(screen.getByText("CSV")).toBeInTheDocument();
            expect(screen.queryByText(/PDF/)).toBeNull();
        });

        it("refuses a role that cannot read contracts, and asks the server nothing", () => {
            role.current = "TENANT_USER";
            global.fetch = vi.fn() as typeof fetch;
            render(<SummaryReportPage report="lease-dump" />);
            expect(global.fetch).not.toHaveBeenCalled();
        });
    });

    describe("Rent Roll", () => {
        const towers = [{ id: "t2", nameEn: "Tower B", nameAr: null }, { id: "t1", nameEn: "Tower A", nameAr: "البرج أ" },
            { id: "t0", nameEn: "Tower C", nameAr: null, archivedAt: "2026-12-01T00:00:00Z" }];
        const respond = (calls: string[]) => {
            global.fetch = vi.fn(async (url: RequestInfo | URL) => {
                calls.push(String(url));
                const body = String(url).includes("/v1/buildings/property/") ? towers : grid;
                return new Response(JSON.stringify(body), { status: 200, headers: { "Content-Type": "application/json" } });
            }) as typeof fetch;
        };

        it("is open to the lease readers, a property manager included, in every format", () => {
            const entry = REPORT_CATALOG.find(r => r.key === "rent-roll")!;
            expect(entry.permission).toBe("canViewLeases");
            expect(entry.pmScoped).toBe(true);
            expect(entry.formats).toEqual(["xlsx", "pdf", "csv"]);
            expect(entry.href).toBe("/dashboard/finance/reports/rent-roll");
        });

        it("runs on today by default and reads the tower and the vacant switch from the address", () => {
            const cfg = SUMMARY_REPORTS["rent-roll"];
            expect(readSummaryQuery(new URLSearchParams(""), cfg, "2026-12-15")).toEqual({ asOf: "2026-12-15" });
            expect(readSummaryQuery(new URLSearchParams("asOf=2026-11-30&propertyId=p1&buildingId=t1&includeVacant=true"), cfg, "2026-12-15"))
                .toEqual({ asOf: "2026-11-30", propertyId: "p1", buildingId: "t1", includeVacant: true });
            expect(summaryReportsApi.fileUrl("rent-roll", "pdf", { asOf: "2026-11-30", propertyId: "p1", buildingId: "t1", includeVacant: true }, "ar", ["tenantSince"]))
                .toBe("/api/proxy/v1/finance/reports/rent-roll.pdf?asOf=2026-11-30&propertyId=p1&buildingId=t1&includeVacant=true&hide=tenantSince&lang=ar");
        });

        it("loads at once, picks a tower of the chosen building, lists vacant units on request and exports every format", async () => {
            role.current = "PROPERTY_MANAGER";
            const calls: string[] = [];
            respond(calls);
            render(<SummaryReportPage report="rent-roll" />);
            await waitFor(() => expect(screen.getAllByTestId("grid-row").length).toBeGreaterThan(0));
            expect(calls[0]).toMatch(/^\/api\/proxy\/v1\/finance\/reports\/rent-roll\?asOf=\d{4}-\d{2}-\d{2}&page=0&lang=en$/);
            // No building yet: no tower to pick.
            expect((screen.getByTestId("summary-tower") as HTMLSelectElement).disabled).toBe(true);

            fireEvent.change(screen.getByLabelText("Property"), { target: { value: "p1" } });
            await waitFor(() => expect(screen.getByRole("option", { name: "Tower A" })).toBeInTheDocument());
            // Changeset 227: a report offers archived towers too, last and marked.
            expect(calls).toContain("/api/proxy/v1/buildings/property/p1?includeArchived=true");
            expect(Array.from((screen.getByTestId("summary-tower") as HTMLSelectElement).options).map(o => o.textContent))
                .toEqual(["All towers", "Tower A", "Tower B", "Tower C (Archived)"]);
            fireEvent.change(screen.getByTestId("summary-tower"), { target: { value: "t1" } });
            fireEvent.click(screen.getByTestId("summary-include-vacant"));
            fireEvent.click(screen.getByTestId("summary-apply"));
            await waitFor(() => expect(calls.filter(c => c.includes("/finance/reports/rent-roll"))).toHaveLength(2));
            const applied = calls.filter(c => c.includes("/finance/reports/rent-roll"))[1];
            expect(applied).toContain("propertyId=p1&buildingId=t1&includeVacant=true");

            // A new building drops the tower picked under the last.
            fireEvent.change(screen.getByLabelText("Property"), { target: { value: "" } });
            expect((screen.getByTestId("summary-tower") as HTMLSelectElement).value).toBe("");

            fireEvent.click(screen.getByRole("button", { name: /Export/ }));
            expect(screen.getByText("Excel (PACT layout)")).toBeInTheDocument();
            expect(screen.getAllByText(/PDF/).length).toBe(2);
            expect(screen.getByText("CSV")).toBeInTheDocument();
        });

        it("refuses a role that cannot read contracts, and asks the server nothing", () => {
            role.current = "TENANT_USER";
            global.fetch = vi.fn() as typeof fetch;
            render(<SummaryReportPage report="rent-roll" />);
            expect(global.fetch).not.toHaveBeenCalled();
        });
    });

    describe("Non-renewal", () => {
        it("is open to the lease readers, a property manager included, in every format", () => {
            const entry = REPORT_CATALOG.find(r => r.key === "non-renewal")!;
            expect(entry.permission).toBe("canViewLeases");
            expect(entry.pmScoped).toBe(true);
            expect(entry.formats).toEqual(["xlsx", "pdf", "csv"]);
            expect(entry.href).toBe("/dashboard/finance/reports/non-renewal");
        });

        it("runs this month and the five after it by default, and reads months, building and tower from the address", () => {
            const cfg = SUMMARY_REPORTS["non-renewal"];
            expect(readSummaryQuery(new URLSearchParams(""), cfg, "2026-12-15")).toEqual({ from: "2026-12", to: "2027-05" });
            expect(readSummaryQuery(new URLSearchParams("from=2027-02&propertyId=p1&buildingId=t1"), cfg, "2026-12-15"))
                .toEqual({ from: "2027-02", to: "2027-07", propertyId: "p1", buildingId: "t1" });
            expect(readSummaryQuery(new URLSearchParams("from=junk&to=2027-03"), cfg, "2026-12-15"))
                .toEqual({ from: "2026-12", to: "2027-03" });
            expect(summaryReportsApi.fileUrl("non-renewal", "xlsx", { from: "2027-02", to: "2027-03", propertyId: "p1" }, "ar", ["reason"]))
                .toBe("/api/proxy/v1/finance/reports/non-renewal.xlsx?from=2027-02&to=2027-03&propertyId=p1&hide=reason&lang=ar");
        });

        it("loads at once on the default months and asks again with the months picked", async () => {
            const calls: string[] = [];
            global.fetch = vi.fn(async (url: RequestInfo | URL) => {
                calls.push(String(url));
                const body = String(url).includes("/v1/buildings/property/") ? [] : grid;
                return new Response(JSON.stringify(body), { status: 200, headers: { "Content-Type": "application/json" } });
            }) as typeof fetch;
            render(<SummaryReportPage report="non-renewal" />);
            await waitFor(() => expect(screen.getAllByTestId("grid-row").length).toBeGreaterThan(0));
            expect(calls[0]).toMatch(/^\/api\/proxy\/v1\/finance\/reports\/non-renewal\?from=\d{4}-\d{2}&to=\d{4}-\d{2}&page=0&lang=en$/);
            fireEvent.change(screen.getByTestId("summary-from-month"), { target: { value: "2027-02" } });
            fireEvent.change(screen.getByTestId("summary-to-month"), { target: { value: "2027-04" } });
            fireEvent.click(screen.getByTestId("summary-apply"));
            await waitFor(() => expect(calls.filter(c => c.includes("/finance/reports/non-renewal"))).toHaveLength(2));
            expect(calls.filter(c => c.includes("/finance/reports/non-renewal"))[1]).toContain("from=2027-02&to=2027-04");
        });

        it("refuses a role that cannot read contracts, and asks the server nothing", () => {
            role.current = "TENANT_USER";
            global.fetch = vi.fn() as typeof fetch;
            render(<SummaryReportPage report="non-renewal" />);
            expect(global.fetch).not.toHaveBeenCalled();
        });
    });

    describe("Supplier Ledger", () => {
        const vendors = [{ id: "v2", nameEn: "Zenith Cleaning", nameAr: null }, { id: "v1", nameEn: "Coastline Maintenance LLC", nameAr: "الساحل للصيانة" }];
        const respond = (calls: string[]) => {
            global.fetch = vi.fn(async (url: RequestInfo | URL) => {
                calls.push(String(url));
                const body = String(url).endsWith("/v1/vendors") ? vendors : grid;
                return new Response(JSON.stringify(body), { status: 200, headers: { "Content-Type": "application/json" } });
            }) as typeof fetch;
        };

        it("sits under Accounts Payable with the payables gate and all three formats", () => {
            const entry = REPORT_CATALOG.find(r => r.key === "supplier-ledger")!;
            expect(entry.nav).toEqual({ group: "payable", testId: "sidebar-supplier-ledger" });
            expect(entry.href).toBe("/dashboard/finance/payables/supplier-ledger");
            expect(entry.permission).toBe("canManagePayables");
            expect(entry.formats).toEqual(["xlsx", "pdf", "csv"]);
        });

        it("reads the supplier and the period from the address, and sends the supplier with the files", () => {
            expect(readSummaryQuery(new URLSearchParams("vendorId=v1&from=2026-08-01&to=2026-08-31"),
                SUMMARY_REPORTS["supplier-ledger"], "2026-12-10"))
                .toEqual({ vendorId: "v1", from: "2026-08-01", to: "2026-08-31" });
            expect(summaryReportsApi.fileUrl("supplier-ledger", "pdf", { vendorId: "v1", from: "2026-08-01", to: "2026-08-31" }, "ar"))
                .toBe("/api/proxy/v1/finance/reports/supplier-ledger.pdf?from=2026-08-01&to=2026-08-31&vendorId=v1&lang=ar");
        });

        it("asks for nothing until a supplier is picked, then loads that supplier's ledger", async () => {
            const calls: string[] = [];
            respond(calls);
            render(<SummaryReportPage report="supplier-ledger" />);
            expect(await screen.findByTestId("report-idle")).toHaveTextContent("Pick a supplier");
            await waitFor(() => expect(screen.getAllByRole("option", { name: /Coastline|Zenith/ })).toHaveLength(2));
            expect(calls.some(u => u.includes("/finance/reports/"))).toBe(false);
            expect(screen.getByTestId("report-export")).toBeDisabled();

            fireEvent.change(screen.getByTestId("summary-supplier"), { target: { value: "v1" } });
            fireEvent.click(screen.getByTestId("summary-apply"));
            await waitFor(() => expect(screen.getAllByTestId("grid-row").length).toBeGreaterThan(0));
            expect(calls.find(u => u.includes("/finance/reports/supplier-ledger?"))).toContain("vendorId=v1");
            expect(screen.getByTestId("report-export")).not.toBeDisabled();
        });

        it("refuses a property manager, and asks the server nothing", () => {
            role.current = "PROPERTY_MANAGER";
            global.fetch = vi.fn() as typeof fetch;
            render(<SummaryReportPage report="supplier-ledger" />);
            expect(global.fetch).not.toHaveBeenCalled();
        });
    });
});
