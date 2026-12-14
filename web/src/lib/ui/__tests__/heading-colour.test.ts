import { describe, expect, it } from "vitest";
import fs from "node:fs";
import path from "node:path";

/**
 * globals.css styles h1–h3 outside any cascade layer (colour, size, weight), and
 * unlayered CSS beats every Tailwind 4 utility, whatever its specificity. A heading
 * on a dark surface that says `text-white` is therefore drawn in the foreground ink:
 * invisible on a navy band (seen on the portfolio dashboard's building band). While
 * those rules stay unlayered, a white heading has to say so with `text-white!`.
 */
const SRC = path.resolve(__dirname, "../../..");
const GLOBALS = path.join(SRC, "app", "globals.css");

function unlayeredHeadingColour(css: string): boolean {
    // A heading rule starting at the first column is outside any @layer block.
    return /^h[1-3]\s*\{[^}]*\bcolor\s*:/m.test(css);
}

function tsxFiles(dir: string): string[] {
    return (fs.readdirSync(dir, { recursive: true }) as string[])
        .filter(f => f.endsWith(".tsx") && !f.split(path.sep).includes("__tests__"))
        .map(f => path.join(dir, f));
}

describe("headings on dark surfaces", () => {
    it("say text-white! while globals.css colours h1-h3 outside a layer", () => {
        if (!unlayeredHeadingColour(fs.readFileSync(GLOBALS, "utf8"))) return;
        const offenders: string[] = [];
        for (const file of tsxFiles(SRC)) {
            const text = fs.readFileSync(file, "utf8");
            for (const m of text.matchAll(/<h[1-3]\b[^>]*className=(?:"([^"]*)"|\{`([^`]*)`\})/g)) {
                const classes = (m[1] ?? m[2] ?? "").split(/\s+/);
                if (classes.includes("text-white")) {
                    const line = text.slice(0, m.index).split("\n").length;
                    offenders.push(`${path.relative(SRC, file)}:${line}`);
                }
            }
        }
        expect(offenders).toEqual([]);
    });

    it("the building band's title is one of them", () => {
        const file = path.join(SRC, "components", "dashboard", "portfolio", "BuildingDetails.tsx");
        expect(fs.readFileSync(file, "utf8")).toMatch(/<h2 id="portfolio-details-title" className="[^"]*\btext-white!/);
    });
});
