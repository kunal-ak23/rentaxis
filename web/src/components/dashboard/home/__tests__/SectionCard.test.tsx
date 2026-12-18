import { cleanup, render, screen } from "@testing-library/react";
import { afterEach, describe, expect, it } from "vitest";
import { Building2 } from "lucide-react";
import SectionCard from "../SectionCard";

/**
 * The card's title sits on the dark bar. The base layer's `h2 { color: var(--foreground) }` beats the white the
 * heading would inherit from the bar, so the heading must carry its own colour class: without it every Home card
 * title was drawn navy on navy (prod, 18 Dec 2026).
 */
describe("SectionCard", () => {
    afterEach(cleanup);

    it("colours its own title white, not by inheritance from the bar", () => {
        render(<SectionCard testId="card" icon={Building2} title="1. Buildings & unit status">body</SectionCard>);
        const heading = screen.getByRole("heading", { name: "1. Buildings & unit status" });
        expect(heading.tagName).toBe("H2");
        expect(heading.className.split(/\s+/)).toContain("text-white");
    });
});
