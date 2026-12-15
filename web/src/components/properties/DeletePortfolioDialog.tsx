"use client";

import { useEffect, useState } from "react";
import { useLocale, useTranslations } from "next-intl";
import { Loader2 } from "lucide-react";

import { ConfirmDialog } from "@/components/ui/confirm-dialog";
import {
    nameMatches,
    portfolioDeleteApi,
    PortfolioActionError,
    type PortfolioBlocker,
    type PortfolioCount,
    type PortfolioDeleteCheck,
    type PortfolioDeleteResult,
    type PortfolioKind,
} from "@/lib/api/portfolioDelete";

const REMOVE_KEYS = new Set(["buildings", "units", "parkingBays", "amenities", "listings", "draftContracts",
    "draftCheques", "documents", "contacts", "accounts", "assignments", "settings",
    "amenitiesDeactivated", "parkingBaysDeactivated"]);
const ARCHIVE_BLOCKER_KEYS = new Set(["liveContracts", "draftContracts"]);
const BLOCKER_KEYS = new Set(["contracts", "journalEntries", "journalLines", "postedAccounts", "accountsInUse",
    "cheques", "invoices", "vatTaxPoints", "vouchers", "settlements", "nocRequests", "contractHistory", "penalties",
    "badDebts", "apOpeningItems", "maintenanceTickets", "meetings", "bookings", "gatePasses", "gateVisitors"]);

export interface DeletePortfolioDialogProps {
    kind: PortfolioKind;
    id: string;
    /** The name shown in the title and toasts (the locale's name). */
    displayName: string;
    open: boolean;
    onClose: () => void;
    /** After a hard delete. */
    onDeleted: (result: PortfolioDeleteResult) => void;
    /** After an archive or an unarchive: the new archivedAt (null when unarchived). */
    onArchivedChange?: (archivedAt: string | null) => void;
    onToast: (message: string, tone: "success" | "error") => void;
}

type Busy = "delete" | "archive" | "unarchive" | null;

/**
 * Safe delete of a property or a building. On open it asks the server what a delete
 * would remove and what blocks it. With nothing blocking, the user types the name to
 * enable "Delete permanently", and Archive is offered beside it. With blockers, it
 * lists them and offers Archive (a simple confirm: this dialog is the confirmation).
 * Archive is refused while live or draft contracts use the row, and the dialog says
 * which. An archived row offers Unarchive. In Arabic the name to type is the Arabic
 * name when the row has one.
 */
export function DeletePortfolioDialog({
    kind, id, displayName, open, onClose, onDeleted, onArchivedChange, onToast,
}: DeletePortfolioDialogProps) {
    const t = useTranslations("SafeDelete");
    const locale = useLocale();
    const [check, setCheck] = useState<PortfolioDeleteCheck | null>(null);
    const [loadFailed, setLoadFailed] = useState(false);
    const [typed, setTyped] = useState("");
    const [busy, setBusy] = useState<Busy>(null);
    const [inlineError, setInlineError] = useState<string | null>(null);
    const [raced, setRaced] = useState(false);

    useEffect(() => {
        if (!open) return;
        let alive = true;
        setCheck(null);
        setLoadFailed(false);
        setTyped("");
        setInlineError(null);
        setRaced(false);
        portfolioDeleteApi.check(kind, id)
            .then(c => { if (alive) setCheck(c); })
            .catch(() => { if (alive) setLoadFailed(true); });
        return () => { alive = false; };
    }, [open, kind, id]);

    const removeLabel = (c: PortfolioCount) =>
        REMOVE_KEYS.has(c.key) ? t(`removes.${c.key}` as never, { count: c.count } as never) : `${c.count} ${c.key}`;
    const blockerLabel = (b: PortfolioBlocker) =>
        BLOCKER_KEYS.has(b.key) ? t(`blockers.${b.key}` as never, { count: b.count } as never)
            : t("blockers.other", { count: b.count });

    const name = displayName || check?.nameEn || "";
    const archived = !!check?.archivedAt;
    const canDelete = !!check?.canDelete;
    // The name the user types: the one they read in their locale.
    const confirmName = check ? (locale === "ar" && check.nameAr?.trim() ? check.nameAr : check.nameEn) : "";
    const archiveBlockers = check?.archiveBlockers ?? [];
    const archiveBlocked = archiveBlockers.length > 0;
    const archiveBlockerLabel = (c: PortfolioCount) =>
        ARCHIVE_BLOCKER_KEYS.has(c.key) ? t(`archiveBlockers.${c.key}` as never, { count: c.count } as never)
            : `${c.count} ${c.key}`;
    const archiveBlockedNote = archiveBlocked && !archived && (
        <div data-testid="portfolio-archive-blocked" className="text-xs text-muted space-y-1">
            <p>{t("archiveNeedsNoContracts")}</p>
            <ul className="list-disc ps-5 space-y-0.5">
                {archiveBlockers.map(c => <li key={c.key}>{archiveBlockerLabel(c)}</li>)}
            </ul>
        </div>
    );

    const doDelete = async () => {
        if (!check) return;
        setBusy("delete");
        setInlineError(null);
        try {
            const result = await portfolioDeleteApi.remove(kind, id);
            onToast(t("deleted", { name }), "success");
            onDeleted(result);
        } catch (err) {
            if (err instanceof PortfolioActionError && err.status === 409) {
                // Something gained history since the check: show the blockers and offer Archive.
                setRaced(true);
                setCheck({ ...check, canDelete: false, blockers: err.blockers ?? [] });
                setTyped("");
            } else {
                setInlineError(t("deleteFailed", { name }));
                onToast(t("deleteFailed", { name }), "error");
            }
        } finally {
            setBusy(null);
        }
    };

    const doArchive = async (unarchive: boolean) => {
        setBusy(unarchive ? "unarchive" : "archive");
        setInlineError(null);
        try {
            const next = unarchive ? await portfolioDeleteApi.unarchive(kind, id) : await portfolioDeleteApi.archive(kind, id);
            setCheck(next);
            onToast(t(unarchive ? "unarchivedToast" : "archivedToast", { name }), "success");
            onArchivedChange?.(next.archivedAt ?? null);
            onClose();
        } catch (err) {
            const message = err instanceof PortfolioActionError && /\.archiveBlocked$/.test(err.code ?? "")
                ? t("archiveBlocked", { count: typeof err.args.count === "number" ? err.args.count : 1 })
                : t(unarchive ? "unarchiveFailed" : "archiveFailed", { name });
            setInlineError(message);
            onToast(message, "error");
        } finally {
            setBusy(null);
        }
    };

    const title = kind === "property" ? t("titleProperty", { name }) : t("titleBuilding", { name });

    let confirmText = t("deletePermanently");
    let destructive = true;
    let confirmDisabled = true;
    let onConfirm: () => void = () => {};
    if (check) {
        if (canDelete) {
            confirmDisabled = !nameMatches(typed, confirmName);
            onConfirm = doDelete;
        } else {
            confirmText = archived ? t("unarchive") : t("archive");
            destructive = false;
            confirmDisabled = !archived && archiveBlocked;
            onConfirm = () => doArchive(archived);
        }
    }

    return (
        <ConfirmDialog
            isOpen={open}
            onClose={() => { if (!busy) onClose(); }}
            onConfirm={onConfirm}
            title={title}
            confirmText={confirmText}
            cancelText={t("cancel")}
            isDestructive={destructive}
            isLoading={busy !== null}
            confirmDisabled={confirmDisabled}
            confirmTestId="portfolio-delete-confirm"
        >
            <div data-testid="portfolio-delete-dialog" className="space-y-3 text-sm">
                {!check && !loadFailed && (
                    <p className="flex items-center gap-2 text-muted" data-testid="portfolio-delete-checking">
                        <Loader2 size={14} className="animate-spin" /> {t("checking")}
                    </p>
                )}
                {loadFailed && <p role="alert" className="text-error">{t("checkFailed")}</p>}

                {check && canDelete && (
                    <div data-testid="portfolio-delete-removes" className="space-y-3">
                        <p className="text-foreground">{t("willRemove", { name })}</p>
                        {check.removes.length > 0 ? (
                            <ul className="list-disc ps-5 text-muted space-y-0.5">
                                {check.removes.map(c => <li key={c.key}>{removeLabel(c)}</li>)}
                            </ul>
                        ) : (
                            <p className="text-muted">{t("nothingElse")}</p>
                        )}
                        <label className="block text-xs font-semibold text-muted">
                            {t("typeToConfirm", { name: confirmName })}
                            <input
                                data-testid="portfolio-delete-name"
                                aria-label={t("typeLabel")}
                                value={typed}
                                onChange={ev => setTyped(ev.target.value)}
                                autoComplete="off"
                                dir="auto"
                                className="mt-1.5 w-full bg-input border border-border rounded-lg p-2 text-xs text-foreground focus:ring-2 focus:ring-error/30 focus:outline-none"
                            />
                        </label>
                        {archived ? (
                            <button type="button" data-testid="portfolio-unarchive-instead" disabled={busy !== null}
                                onClick={() => doArchive(true)}
                                className="text-xs font-semibold text-primary hover:underline cursor-pointer disabled:opacity-50">
                                {t("orUnarchive")}
                            </button>
                        ) : (
                            <div className="border-t border-border pt-3 space-y-1.5">
                                <p className="text-xs text-muted">{t("orArchive")}</p>
                                {archiveBlocked ? archiveBlockedNote : (
                                    <button type="button" data-testid="portfolio-archive-instead" disabled={busy !== null}
                                        onClick={() => doArchive(false)}
                                        className="text-xs font-semibold text-primary hover:underline cursor-pointer disabled:opacity-50">
                                        {t("archiveInstead")}
                                    </button>
                                )}
                            </div>
                        )}
                    </div>
                )}

                {check && !canDelete && (
                    <div data-testid="portfolio-delete-blocked" className="space-y-3">
                        {raced && <p role="alert" className="text-error text-xs">{t("raced")}</p>}
                        <p className="text-foreground font-medium">{t("cantDelete", { name })}</p>
                        <ul className="list-disc ps-5 text-muted space-y-0.5">
                            {check.blockers.map(b => <li key={b.key} title={b.reason}>{blockerLabel(b)}</li>)}
                        </ul>
                        <p className="text-muted text-xs">
                            {archived ? t("alreadyArchived")
                                : kind === "property" ? t("archiveInsteadProperty") : t("archiveInsteadBuilding")}
                        </p>
                        {archiveBlockedNote}
                    </div>
                )}

                {inlineError && <p role="alert" className="text-error text-xs" data-testid="portfolio-delete-error">{inlineError}</p>}
            </div>
        </ConfirmDialog>
    );
}
