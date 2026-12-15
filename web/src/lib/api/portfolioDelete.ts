/**
 * Safe delete / archive of a property or a building (changeset 227).
 *
 * GET  /v1/{properties|buildings}/{id}/delete-check  what a delete removes and what blocks it
 * DELETE /v1/{properties|buildings}/{id}             200 with what was removed; 409 *.deleteBlocked
 * POST /v1/{properties|buildings}/{id}/archive|unarchive
 *
 * All through the Next.js proxy; admins only (SUPER_ADMIN, TENANT_ADMIN).
 */

export type PortfolioKind = "property" | "building";

export interface PortfolioCount { key: string; count: number }
export interface PortfolioBlocker { key: string; count: number; reason: string }

export interface PortfolioDeleteCheck {
    entityType: "PROPERTY" | "BUILDING";
    id: string;
    nameEn: string;
    nameAr: string | null;
    archivedAt: string | null;
    canDelete: boolean;
    removes: PortfolioCount[];
    blockers: PortfolioBlocker[];
    /** What stops an archive: `liveContracts`, `draftContracts`. Empty: archive is allowed. */
    archiveBlockers?: PortfolioCount[];
}

export interface PortfolioDeleteResult {
    entityType: "PROPERTY" | "BUILDING";
    id: string;
    nameEn: string;
    removed: PortfolioCount[];
}

/** A refusal from the API, with its code and (for a 409) the blockers. */
export class PortfolioActionError extends Error {
    constructor(
        message: string,
        readonly status: number,
        readonly code: string | null,
        readonly blockers: PortfolioBlocker[] | null,
        /** The refusal's values, e.g. {@code count} of an archive refused for live contracts. */
        readonly args: Record<string, unknown> = {},
    ) {
        super(message);
    }
}

const base = (kind: PortfolioKind, id: string) =>
    `/api/proxy/v1/${kind === "property" ? "properties" : "buildings"}/${encodeURIComponent(id)}`;

async function send<T>(url: string, method: string): Promise<T> {
    const res = await fetch(url, { method });
    if (res.ok) return (await res.json()) as T;
    let body: { message?: string; code?: string; blockers?: PortfolioBlocker[]; args?: Record<string, unknown> } = {};
    try {
        body = await res.json();
    } catch {
        // no JSON body
    }
    throw new PortfolioActionError(body.message ?? `HTTP ${res.status}`, res.status, body.code ?? null,
        Array.isArray(body.blockers) ? body.blockers : null, body.args ?? {});
}

export const portfolioDeleteApi = {
    check: (kind: PortfolioKind, id: string) => send<PortfolioDeleteCheck>(`${base(kind, id)}/delete-check`, "GET"),
    remove: (kind: PortfolioKind, id: string) => send<PortfolioDeleteResult>(base(kind, id), "DELETE"),
    archive: (kind: PortfolioKind, id: string) => send<PortfolioDeleteCheck>(`${base(kind, id)}/archive`, "POST"),
    unarchive: (kind: PortfolioKind, id: string) => send<PortfolioDeleteCheck>(`${base(kind, id)}/unarchive`, "POST"),
};

/** The typed confirmation: both sides trimmed, otherwise exact (as the organisation delete does). */
export function nameMatches(typed: string, actual: string): boolean {
    return typed.trim() !== "" && typed.trim() === actual.trim();
}
