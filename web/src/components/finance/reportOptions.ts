import type { NameOption } from "./useNameLookup";

/**
 * The property options a report or ledger filter offers: archived properties too
 * (changeset 227), flagged. A lookup without `reportOptions` (an older caller or a
 * test double) falls back to the live-only `options`.
 */
export function reportOptionsOf(lookup: { options: NameOption[]; reportOptions?: NameOption[] }): NameOption[] {
    return lookup.reportOptions ?? lookup.options;
}

/** An option's text for a native `<option>`, which can hold no badge: the name, then "(Archived)". */
export function optionText(o: NameOption, archivedWord: string): string {
    return o.archived ? `${o.label} (${archivedWord})` : o.label;
}
