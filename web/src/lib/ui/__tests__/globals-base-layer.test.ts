import { readFileSync } from "node:fs";
import { join } from "node:path";
import { describe, expect, it } from "vitest";

/**
 * Tailwind 4 puts its utilities in `@layer utilities`, and unlayered CSS beats
 * every layered rule whatever its specificity. globals.css used to style h1–h3
 * and body outside any layer, so a heading's own `text-white`, `text-[28px]` or
 * `font-normal` never applied (a white band title drew navy on navy) and a
 * layout's `bg-*` on body was ignored. Element rules belong in `@layer base`,
 * where a utility can override them.
 */

const css = readFileSync(join(__dirname, "..", "..", "..", "app", "globals.css"), "utf8");

/** Every rule's selector with the at-rules it sits in, e.g. `h1` in `@layer base`. */
function rules(source: string): { selector: string; within: string[] }[] {
    const text = source.replace(/\/\*[\s\S]*?\*\//g, "");
    const out: { selector: string; within: string[] }[] = [];
    const stack: string[] = [];
    let start = 0;
    for (let i = 0; i < text.length; i++) {
        const c = text[i];
        if (c === ";") start = i + 1;
        else if (c === "{") {
            const head = text.slice(start, i).trim();
            if (head.startsWith("@")) stack.push(head);
            else {
                out.push({ selector: head, within: [...stack] });
                stack.push(head);
            }
            start = i + 1;
        } else if (c === "}") {
            stack.pop();
            start = i + 1;
        }
    }
    return out;
}

/** A selector that targets an element by tag (or :root/*), not by class. */
const ELEMENT = /(^|[\s,>+~(])(html|body|h[1-6]|p|a|button|input|select|textarea|label|table|th|td|tr|ul|ol|li|img|svg|hr|code|pre|small|strong)(?=$|[\s,>+~:.[)])/;

describe("globals.css element rules", () => {
    const all = rules(css);
    const inBase = (within: string[]) => within.some(w => /^@layer\s+base\b/.test(w));

    it("parses the h1-h3 and body rules", () => {
        for (const s of ["h1", "h2", "h3", "body"]) expect(all.map(r => r.selector)).toContain(s);
    });

    it("sit inside @layer base, so a heading's or body's utilities win", () => {
        const unlayered = all
            .filter(r => !r.within.some(w => w.startsWith("@theme")))
            .filter(r => ELEMENT.test(r.selector) && !inBase(r.within))
            .map(r => r.selector);
        expect(unlayered).toEqual([]);
    });

    it("come after the tailwindcss import, so they beat preflight inside the base layer", () => {
        expect(css.indexOf('@import "tailwindcss"')).toBeGreaterThanOrEqual(0);
        expect(css.indexOf("@layer base")).toBeGreaterThan(css.indexOf('@import "tailwindcss"'));
    });
});
