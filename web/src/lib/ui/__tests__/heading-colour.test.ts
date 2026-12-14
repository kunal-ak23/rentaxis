import { describe, expect, it } from "vitest";
import fs from "node:fs";
import path from "node:path";

/**
 * globals.css styles h1–h3 inside `@layer base` (see globals-base-layer.test.ts), so a
 * heading's own Tailwind utility (`text-white`, `text-[28px]`, `font-normal`) beats the
 * base colour, size and weight. While those rules were unlayered, a white heading on a
 * dark band drew navy on navy unless it said `text-white!`. That workaround is no longer
 * needed: a heading never forces a typography or colour utility with `!`.
 */
const SRC = path.resolve(__dirname, "../../..");

function tsxFiles(dir: string): string[] {
    return (fs.readdirSync(dir, { recursive: true }) as string[])
        .filter(f => f.endsWith(".tsx") && !f.split(path.sep).includes("__tests__"))
        .map(f => path.join(dir, f));
}

/** The opening tag starting at `from` (`<h2 ...>`), braces and strings skipped, so `a > b` inside `{}` does not end it. */
function openingTag(text: string, from: number): string {
    let depth = 0;
    let quote: string | null = null;
    for (let i = from + 1; i < text.length; i++) {
        const c = text[i];
        if (quote) {
            if (c === "\\") i++;
            else if (c === quote) quote = null;
        } else if (c === '"' || c === "'" || c === "`") quote = c;
        else if (c === "{") depth++;
        else if (c === "}") depth--;
        else if (c === ">" && depth === 0) return text.slice(from, i + 1);
    }
    return text.slice(from);
}

/** The className value of a tag: a plain string, or every string literal inside `className={...}` (cn, clsx, templates). */
function classStrings(tag: string): string[] {
    const plain = tag.match(/\bclassName="([^"]*)"/);
    if (plain) return [plain[1]];
    const start = tag.search(/\bclassName=\{/);
    if (start < 0) return [];
    let depth = 0;
    let end = tag.length;
    for (let i = tag.indexOf("{", start); i < tag.length; i++) {
        if (tag[i] === "{") depth++;
        else if (tag[i] === "}" && --depth === 0) { end = i; break; }
    }
    const expr = tag.slice(start, end);
    return [...expr.matchAll(/"([^"]*)"|'([^']*)'|`([^`]*)`/g)].map(m => m[1] ?? m[2] ?? m[3] ?? "");
}

/** A typography or colour utility forced with `!` (Tailwind 4 `text-white!`, or the older `!text-white`). */
const FORCED = /^(!(text|font|leading|tracking)-\S+|(text|font|leading|tracking)-\S+!)$/;

/** Line numbers of h1–h3 headings whose classes force a typography or colour utility with `!`. */
function forcedHeadingLines(text: string): number[] {
    const lines: number[] = [];
    for (const m of text.matchAll(/<h[1-3]\b/g)) {
        const tag = openingTag(text, m.index!);
        if (classStrings(tag).some(s => s.split(/\s+/).some(c => FORCED.test(c.replace(/^([a-z0-9-]+:)+/, ""))))) {
            lines.push(text.slice(0, m.index).split("\n").length);
        }
    }
    return lines;
}

describe("headings on dark surfaces", () => {
    it("the guard sees a forced utility in a plain className, a template, cn(...) and clsx(...)", () => {
        expect(forcedHeadingLines(`<h2 className="font-serif text-white!">x</h2>`)).toEqual([1]);
        expect(forcedHeadingLines(`<h3 className={\`a !text-white \${b}\`}>x</h3>`)).toEqual([1]);
        expect(forcedHeadingLines(`<h1\n  className={cn("text-[18px]!", on ? "text-white" : "text-foreground")}>x</h1>`)).toEqual([1]);
        expect(forcedHeadingLines(`<h2 id="t" data-x={a > b} className={clsx('m-0', { 'md:font-normal!': dark })}>x</h2>`)).toEqual([1]);
        expect(forcedHeadingLines(`<h2 className="text-white">x</h2><h4 className="text-white!">y</h4>`)).toEqual([]);
        expect(forcedHeadingLines(`<h2 className={cn("text-white/70", "font-semibold", "mt-0!")}>x</h2>`)).toEqual([]);
        expect(forcedHeadingLines(`<header className="text-white!"><h2>x</h2></header>`)).toEqual([]);
    });

    it("no h1-h3 forces its colour or type with !: the plain utility already wins over @layer base", () => {
        const offenders: string[] = [];
        for (const file of tsxFiles(SRC)) {
            for (const line of forcedHeadingLines(fs.readFileSync(file, "utf8"))) {
                offenders.push(`${path.relative(SRC, file)}:${line}`);
            }
        }
        expect(offenders).toEqual([]);
    });

    it("the building band's title is plain text-white", () => {
        const file = path.join(SRC, "components", "dashboard", "portfolio", "BuildingDetails.tsx");
        expect(fs.readFileSync(file, "utf8")).toMatch(/<h2 id="portfolio-details-title" className="[^"]*\btext-white(?=[\s"])/);
    });
});
