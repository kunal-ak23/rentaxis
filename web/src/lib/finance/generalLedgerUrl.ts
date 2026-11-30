import { idParam } from "@/lib/urlIds";

/** Where the General Ledger remembers hidden columns in this browser. */
export const GL_COLUMNS_KEY = "generalLedger.hiddenColumns";

/**
 * The properties a URL names: `propertyIds` (comma-separated, the multi-select)
 * and the older one-property `propertyId` (bookmarks, P&L drill-downs, the unit
 * page's link), merged; anything not UUID-shaped is no filter.
 */
export function propertiesFromUrl(params: URLSearchParams): string[] {
    const ids = [params.get("propertyId") ?? "", ...(params.get("propertyIds") ?? "").split(",")].map(idParam).filter(Boolean);
    return [...new Set(ids)];
}
