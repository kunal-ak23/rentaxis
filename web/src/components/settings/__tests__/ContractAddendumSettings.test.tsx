import { cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { NextIntlClientProvider } from "next-intl";
import en from "../../../../messages/en.json";
import ar from "../../../../messages/ar.json";
import ContractAddendumSettings, { addendumProblem } from "../ContractAddendumSettings";

/** Settings › Contract addendum: edit, add, remove, reorder, save, reset; client-side checks. */

const DEFAULT_EN = "The grace period from {start} to {end} applies to this contract only.";
const DEFAULT_AR = "تسري فترة السماح من {start} إلى {end}.";
const BUILT_IN = {
    clauses: [{ en: "First", ar: "الأول" }, { en: "Second", ar: "الثاني" }],
    graceClauseEn: DEFAULT_EN, graceClauseAr: DEFAULT_AR,
    clausesCustomized: false, graceClauseCustomized: false,
};

let calls: { method: string; body: unknown }[];
let putResponse: () => Response;

beforeEach(() => {
    calls = [];
    putResponse = () => ({ ok: true, status: 200, json: async () => ({ ...BUILT_IN, clausesCustomized: true }) }) as Response;
    global.fetch = vi.fn(async (_url: unknown, init?: RequestInit) => {
        const method = init?.method ?? "GET";
        calls.push({ method, body: init?.body ? JSON.parse(String(init.body)) : undefined });
        if (method === "PUT") return putResponse();
        return { ok: true, status: 200, json: async () => BUILT_IN } as Response;
    }) as unknown as typeof fetch;
});

afterEach(() => {
    cleanup();
    vi.restoreAllMocks();
});

function renderIt(locale: "en" | "ar" = "en") {
    render(
        <NextIntlClientProvider locale={locale} messages={locale === "en" ? en : ar}>
            <ContractAddendumSettings />
        </NextIntlClientProvider>,
    );
}

const text = (id: string) => (screen.getByTestId(id) as HTMLTextAreaElement).value;

describe("ContractAddendumSettings", () => {
    it("loads the clauses and the grace clause, built-in", async () => {
        renderIt();
        await waitFor(() => expect(text("addendum-en-1")).toBe("First"));
        expect(text("addendum-ar-2")).toBe("الثاني");
        expect(text("addendum-grace-en")).toBe(DEFAULT_EN);
        expect(screen.getByTestId("addendum-state")).toHaveTextContent("Built-in text");
        expect(screen.getByTestId("addendum-ar-1")).toHaveAttribute("dir", "rtl");
    });

    it("edits, adds, reorders and removes, then saves the list in order", async () => {
        renderIt();
        await waitFor(() => expect(text("addendum-en-1")).toBe("First"));
        fireEvent.change(screen.getByTestId("addendum-en-1"), { target: { value: "First, edited" } });
        fireEvent.click(screen.getByTestId("addendum-add"));
        fireEvent.change(screen.getByTestId("addendum-en-3"), { target: { value: "Third" } });
        fireEvent.change(screen.getByTestId("addendum-ar-3"), { target: { value: "الثالث" } });
        fireEvent.click(screen.getByTestId("addendum-up-3"));
        fireEvent.click(screen.getByTestId("addendum-remove-1"));
        fireEvent.click(screen.getByTestId("addendum-save"));

        await waitFor(() => expect(calls.some(c => c.method === "PUT")).toBe(true));
        const put = calls.find(c => c.method === "PUT")!;
        expect(put.body).toEqual({
            clauses: [{ en: "Third", ar: "الثالث" }, { en: "Second", ar: "الثاني" }],
            graceClauseEn: DEFAULT_EN, graceClauseAr: DEFAULT_AR,
        });
        expect(await screen.findByRole("status")).toHaveTextContent("Saved");
    });

    it("does not save a clause without its Arabic, or a grace clause without its dates", async () => {
        renderIt();
        await waitFor(() => expect(text("addendum-en-1")).toBe("First"));
        fireEvent.click(screen.getByTestId("addendum-add"));
        fireEvent.change(screen.getByTestId("addendum-en-3"), { target: { value: "Third" } });
        fireEvent.click(screen.getByTestId("addendum-save"));
        expect(screen.getByTestId("addendum-error")).toHaveTextContent("Clause 3 needs both its English and Arabic text.");

        fireEvent.click(screen.getByTestId("addendum-remove-3"));
        fireEvent.change(screen.getByTestId("addendum-grace-en"), { target: { value: "No dates" } });
        fireEvent.click(screen.getByTestId("addendum-save"));
        expect(screen.getByTestId("addendum-error")).toHaveTextContent("must contain {start} and {end}");
        expect(calls.some(c => c.method === "PUT")).toBe(false);
    });

    it("shows the server's refusal", async () => {
        putResponse = () => ({ ok: false, status: 400, json: async () => ({ message: "Clause 1 is longer than 4000 characters." }) }) as Response;
        renderIt();
        await waitFor(() => expect(text("addendum-en-1")).toBe("First"));
        fireEvent.click(screen.getByTestId("addendum-save"));
        expect(await screen.findByTestId("addendum-error")).toHaveTextContent("longer than 4000");
    });

    it("reset asks first, then deletes and shows the built-in text", async () => {
        const confirm = vi.spyOn(window, "confirm").mockReturnValueOnce(false).mockReturnValueOnce(true);
        renderIt();
        await waitFor(() => expect(text("addendum-en-1")).toBe("First"));
        fireEvent.change(screen.getByTestId("addendum-en-1"), { target: { value: "Changed" } });
        fireEvent.click(screen.getByTestId("addendum-reset"));
        expect(calls.some(c => c.method === "DELETE")).toBe(false);
        fireEvent.click(screen.getByTestId("addendum-reset"));
        await waitFor(() => expect(calls.some(c => c.method === "DELETE")).toBe(true));
        await waitFor(() => expect(text("addendum-en-1")).toBe("First"));
        expect(confirm).toHaveBeenCalledTimes(2);
    });

    it("renders in Arabic", async () => {
        renderIt("ar");
        await waitFor(() => expect(text("addendum-en-1")).toBe("First"));
        expect(screen.getByText("ملحق العقد")).toBeInTheDocument();
        expect(screen.getByTestId("addendum-reset")).toHaveTextContent("استعادة النص الافتراضي");
    });
});

describe("addendumProblem", () => {
    it("mirrors the server's rules", () => {
        expect(addendumProblem([], "{start}{end}", "{start}{end}")).toEqual({ key: "addendumInvalidEmpty" });
        expect(addendumProblem([{ en: "a", ar: "b" }], "{start}{end}", "{start}{end}")).toBeNull();
        expect(addendumProblem([{ en: "a".repeat(4001), ar: "b" }], "{start}{end}", "{start}{end}"))
            .toEqual({ key: "addendumInvalidTooLong", n: 1, max: 4000 });
        expect(addendumProblem([{ en: "a", ar: "b" }], "{start}", "{start}{end}")).toEqual({ key: "addendumInvalidPlaceholders" });
    });
});
