/**
 * The arithmetic the PACT lease screens share, kept in one file so the lines
 * grid, the cheque grid and the review step cannot disagree about a figure the
 * accountant is reading off three panels at once.
 *
 * Every rule here mirrors the backend's `LeaseVat` exactly (spec §6.2):
 * 5% on the line's NET, rounded to the fils PER LINE and then summed — never
 * rounded on the sum — and never on a DEPOSIT-behaviour line, whatever that
 * line's own `vatApplicable` flag says. A deposit is refundable money held
 * against the tenancy, not consideration for a supply.
 */

import type { ChargeBehaviour, ChargeRecognition, ChargeType, LeaseLine, LeaseLineInput, PostedRecognition } from "@/lib/api/leasing";
import { businessTodayIso } from "@/lib/businessDate";

/** UAE standard rate. Not configurable: a change is a tax event, not a setting. */
export const VAT_RATE = 0.05;

/** Half-up to the fils. `+ Number.EPSILON` keeps 1.005 from falling to 1.00. */
export function round2(n: number): number {
    if (!Number.isFinite(n)) return 0;
    return Math.round((n + Number.EPSILON) * 100) / 100;
}

/**
 * One row of either grid mode. A draft row carries only what the caller can
 * edit; a row read back from the server also carries the account's code and
 * name, which is all the read-only view needs (it never resolves the picker).
 */
export type LineRow = {
    /** Stable across inserts and removals so React does not re-key the grid. */
    key: number;
    id?: string | null;
    chargeTypeId: string | null;
    grossAmount: number;
    discountAmount: number;
    narration: string;
    vatApplicable: boolean;
    creditAccountId: string | null;
    creditAccountCode?: string | null;
    creditAccountName?: string | null;
    /** The persisted line's own charge/account names (server-resolved at save time), for the read-only view. Arabic names fall back to the English one when the catalogue has none. */
    chargeTypeName?: string;
    chargeTypeNameAr?: string | null;
    creditAccountNameAr?: string | null;
    /**
     * The window a persisted line covers — an addendum's or an extension's rent
     * runs over its own dates, not the lease's. Not editable in the grid; carried
     * so an amend re-sends it (review I-2), because the server defaults a RENT line
     * with no period to the whole term. A new blank line has none.
     */
    periodStart?: string | null;
    periodEnd?: string | null;
    /**
     * The addendum that charged a persisted line. Carried, like the period, so an
     * amend re-sends it: without it the re-inserted line loses its tie and a later
     * renewal copies the addendum's part-term charge onto a new year.
     */
    addendumId?: string | null;
    /**
     * Spec §4b: the rent-free concession the server put on the contract's RENT line.
     * Read-only and never sent — the server re-derives it from the lease's periods.
     */
    rentFreeAmount?: number;
    /** The charge type's recognition for a persisted line. Read-only. */
    recognition?: ChargeRecognition | null;
    /** #99 / F15-06: what posting did with a persisted line; null on a draft. Read-only. */
    postedRecognition?: PostedRecognition | null;
    /**
     * The operator ticked or unticked this row's VAT box by hand (#54 review
     * M-3). A touched RENT row keeps its choice when the header's "Rent carries
     * VAT" flag changes; an untouched one follows the header. Picking a new
     * charge type clears it. Client-only: never sent, never read back.
     */
    vatTouched?: boolean;
    /**
     * The operator picked this row's Ledger by hand. An untouched row's account
     * follows its charge type (the server's choice for the property); a touched one
     * keeps the pick when the charge type changes. Client-only: never sent.
     */
    accountTouched?: boolean;
    /**
     * A persisted line's charge type and account as saved (review of #452, I3). When an
     * edit brings the row back to that charge type, its own account comes back with it
     * — an amendment must not move a posted line off an account the user never touched.
     * Client-only: never sent.
     */
    saved?: Pick<LineRow, "chargeTypeId" | "creditAccountId" | "creditAccountCode" | "creditAccountName" | "creditAccountNameAr">;
};

export function blankLine(key: number): LineRow {
    return {
        key,
        chargeTypeId: null,
        grossAmount: 0,
        discountAmount: 0,
        narration: "",
        vatApplicable: false,
        creditAccountId: null,
    };
}

/** A persisted line, as the grid wants it. */
export function toRow(line: LeaseLine, key: number): LineRow {
    return {
        key,
        id: line.id,
        chargeTypeId: line.chargeTypeId,
        grossAmount: line.grossAmount ?? 0,
        discountAmount: line.discountAmount ?? 0,
        narration: line.narration ?? "",
        vatApplicable: !!line.vatApplicable,
        creditAccountId: line.creditAccountId,
        creditAccountCode: line.creditAccountCode,
        creditAccountName: line.creditAccountName,
        chargeTypeName: line.chargeTypeName,
        chargeTypeNameAr: line.chargeTypeNameAr ?? null,
        creditAccountNameAr: line.creditAccountNameAr ?? null,
        periodStart: line.periodStart ?? null,
        periodEnd: line.periodEnd ?? null,
        addendumId: line.addendumId ?? null,
        rentFreeAmount: line.rentFreeAmount ?? 0,
        recognition: line.recognition ?? null,
        postedRecognition: line.postedRecognition ?? null,
        saved: {
            chargeTypeId: line.chargeTypeId,
            creditAccountId: line.creditAccountId,
            creditAccountCode: line.creditAccountCode,
            creditAccountName: line.creditAccountName,
            creditAccountNameAr: line.creditAccountNameAr ?? null,
        },
    };
}

export function toRows(lines: LeaseLine[]): LineRow[] {
    return lines.map((l, i) => toRow(l, i));
}

/**
 * Last year's lines as a renewal's editable starting point — the same copy
 * rules the server applies when the renewal sends no lines
 * (`LeaseRenewalService.copiedLines`): an addendum's charge and an
 * extension's rent belonged to the old term only and are left out, a RENT
 * line's narration is cleared because it names the old term's dates (#49),
 * and — when the deposit is carried forward — last year's DEPOSIT line is
 * left out, because sending it too would charge the renter a second deposit
 * while the JV moves the first one across (I2).
 */
export function renewalRows(
    lines: LeaseLine[],
    termStart: string,
    opts: { carryDepositForward?: boolean } = {},
): LineRow[] {
    return lines
        .filter((l) => !l.addendumId
            // An extension's rent — and (F14-18) an extension's periodic fee — covered its window only.
            && !((l.behaviour === "RENT" || (l.behaviour === "FEE" && (l.recognition ?? "RENT_LIKE") !== "ONE_OFF"))
                && l.periodStart != null && l.periodStart > termStart)
            // Spec §4c: a one-off fee is not renewed.
            && !isOneOff(l)
            && !(opts.carryDepositForward && l.behaviour === "DEPOSIT")
            // PR #359 R1: a charge a credit addendum removed does not renew.
            && !(l.currentAmount != null && l.currentAmount === 0))
        .map((l, i) => {
            // …and a reduced one renews at what the renter pays now.
            const row = l.currentAmount != null
                ? { ...toRow(l, i), grossAmount: l.currentAmount, discountAmount: 0 }
                : toRow(l, i);
            // Concessions do not renew (spec §4a): discount and rent-free reset.
            return l.behaviour === "RENT" ? { ...row, narration: "", discountAmount: 0, rentFreeAmount: 0 } : row;
        });
}

/** Spec §4c: a FEE line whose charge type is one-off (e.g. an admin fee) — a renewal does not copy it. */
export function isOneOff(l: LeaseLine): boolean {
    return l.behaviour === "FEE" && l.recognition === "ONE_OFF";
}

/**
 * The renewal grid after "carry deposit forward" is toggled, without losing
 * the operator's edits. Ticked: last year's copied DEPOSIT row goes. Unticked:
 * it comes back (a fresh deposit is charged on the new contract). A DEPOSIT
 * line the operator added by hand — a top-up charged on top of the carried
 * deposit, which the server supports — is not last year's line and is left
 * alone either way.
 */
export function withCarriedDeposit(
    rows: LineRow[],
    lines: LeaseLine[],
    termStart: string,
    carryDepositForward: boolean,
): LineRow[] {
    const copiedDeposits = renewalRows(lines, termStart)
        .filter((r) => lines.find((l) => l.id === r.id)?.behaviour === "DEPOSIT");
    const depositIds = new Set(copiedDeposits.map((r) => r.id));
    if (carryDepositForward) {
        return rows.filter((r) => !(r.id && depositIds.has(r.id)));
    }
    const present = new Set(rows.map((r) => r.id).filter(Boolean));
    let nextKey = rows.reduce((m, r) => Math.max(m, r.key), -1) + 1;
    const restored = copiedDeposits
        .filter((r) => !present.has(r.id))
        .map((r) => ({ ...r, key: nextKey++ }));
    return [...rows, ...restored];
}

/**
 * #54: the lease header's "Rent carries VAT" flag is what a RENT line's VAT box
 * starts from — the catalogue default describes the charge type, not this
 * contract. `withRentVat` re-applies the flag to every RENT row (the header
 * flag changed) except one whose VAT box the operator set by hand
 * (`vatTouched`); deposits never carry VAT whatever their flag says, so only
 * RENT rows are affected.
 */
export function withRentVat(rows: LineRow[], chargeTypes: ChargeType[], rentVat: boolean): LineRow[] {
    const isRent = (id: string | null) => !!id && chargeTypes.find(c => c.id === id)?.behaviour === "RENT";
    return rows.map(r =>
        isRent(r.chargeTypeId) && !r.vatTouched && r.vatApplicable !== rentVat ? { ...r, vatApplicable: rentVat } : r,
    );
}

/**
 * A grid edit, with #54 applied: a row whose charge type has just been set to a
 * RENT-behaviour type takes the header's rent-VAT flag. Any other edit —
 * including the operator ticking or unticking a RENT line's own VAT box — is
 * left exactly as the grid made it, so an explicit per-line choice wins.
 */
export function followRentVat(
    prev: LineRow[],
    next: LineRow[],
    chargeTypes: ChargeType[],
    rentVat: boolean,
): LineRow[] {
    const before = new Map(prev.map(r => [r.key, r]));
    return next.map(r => {
        const was = before.get(r.key);
        const typeChanged = !was || was.chargeTypeId !== r.chargeTypeId;
        if (!typeChanged || !r.chargeTypeId) return r;
        const type = chargeTypes.find(c => c.id === r.chargeTypeId);
        return type?.behaviour === "RENT" ? { ...r, vatApplicable: rentVat, vatTouched: false } : r;
    });
}

/**
 * The wire shape. Blank narrations go over as null, not "". A line's period goes
 * with it, so an amend does not stretch an addendum's rent back to the lease start.
 */
export function toInput(row: LineRow): LeaseLineInput {
    return {
        chargeTypeId: row.chargeTypeId,
        grossAmount: row.grossAmount || 0,
        discountAmount: row.discountAmount || 0,
        narration: row.narration.trim() || null,
        vatApplicable: row.vatApplicable,
        creditAccountId: row.creditAccountId,
        periodStart: row.periodStart ?? null,
        periodEnd: row.periodEnd ?? null,
        addendumId: row.addendumId ?? null,
    };
}

/**
 * `keepPeriods: false` is for a caller that is (re)setting the term the lines
 * belong to — a draft whose dates can be edited alongside its lines, or a
 * renewal's new lease. A period read from the old term would pin the rent to
 * dates that no longer apply; sent without one, the server re-defaults it to
 * the term being saved, which is what those screens always relied on. The
 * addendum tie goes with the periods: only an amend may send one (the server
 * refuses it anywhere else), and a renewal or draft must not carry it over.
 */
export function toInputs(rows: LineRow[], opts: { keepPeriods?: boolean } = {}): LeaseLineInput[] {
    const keepPeriods = opts.keepPeriods ?? true;
    return rows.map(r => {
        const input = toInput(r);
        return keepPeriods ? input : { ...input, periodStart: null, periodEnd: null, addendumId: null };
    });
}

export function behaviourOf(row: LineRow, chargeTypes: ChargeType[]): ChargeBehaviour | null {
    return chargeTypes.find(c => c.id === row.chargeTypeId)?.behaviour ?? null;
}

/** What the line actually charges, before tax. */
export function netOf(row: LineRow): number {
    return round2((row.grossAmount || 0) - (row.discountAmount || 0) - (row.rentFreeAmount || 0));
}

/** VAT on the line — zero when not applicable, and always zero on a deposit. */
export function vatOf(row: LineRow, chargeTypes: ChargeType[]): number {
    if (!row.vatApplicable) return 0;
    if (behaviourOf(row, chargeTypes) === "DEPOSIT") return 0;
    const net = netOf(row);
    return net > 0 ? round2(net * VAT_RATE) : 0;
}

export type LineTotals = {
    gross: number;
    discount: number;
    net: number;
    vat: number;
    /** Everything the lines charge, including VAT and deposits — what the cheque grid must add up to. */
    inclVat: number;
    /** QA-16: the refundable deposits among the lines: held, never income. */
    deposit: number;
    /** QA-16: the contract value including VAT, without the deposits. */
    contractInclVat: number;
};

export function totalsOf(rows: LineRow[], chargeTypes: ChargeType[]): LineTotals {
    let gross = 0, discount = 0, net = 0, vat = 0, deposit = 0;
    for (const r of rows) {
        gross = round2(gross + (r.grossAmount || 0));
        discount = round2(discount + (r.discountAmount || 0));
        net = round2(net + netOf(r));
        vat = round2(vat + vatOf(r, chargeTypes));
        if (behaviourOf(r, chargeTypes) === "DEPOSIT") deposit = round2(deposit + netOf(r));
    }
    const inclVat = round2(net + vat);
    return { gross, discount, net, vat, inclVat, deposit, contractInclVat: round2(inclVat - deposit) };
}

/**
 * Whether a set of lines may be submitted at all.
 *
 * One definition, used by the wizard and by all three dialogs that send lines
 * (amend, renew with its own lines, extend). They had drifted: the wizard
 * refused to advance past a line with no charge type or a discount over its
 * amount, while the dialogs happily posted the same rows and collected the
 * server's 400 — after the accountant had typed the whole grid.
 *
 * Non-positive amounts are refused here too. A zero line raises no posting
 * pair at all (`LeasePostingService#planLines` only pairs `lineNet > 0`), so
 * it reaches the ledger as nothing while still occupying a row on the printed
 * contract; a negative one is a refund, which is a credit note, not a lease
 * line.
 */
export function linesAreValid(rows: LineRow[]): boolean {
    if (rows.length === 0) return false;
    return rows.every(
        r =>
            !!r.chargeTypeId &&
            (r.grossAmount || 0) > 0 &&
            (r.discountAmount || 0) >= 0 &&
            (r.discountAmount || 0) <= (r.grossAmount || 0),
    );
}

/**
 * The credit account a charge type wants. Deposits and advance rent are money
 * the landlord owes back or has not yet earned, so they sit on the liability
 * side; a fee is earned on signature and is income. Used only to narrow the
 * picker — the server re-checks on post and its 400 is what actually decides.
 */
export function accountTypeFor(behaviour: ChargeBehaviour | null): string | undefined {
    if (behaviour === "DEPOSIT" || behaviour === "RENT") return "LIABILITY";
    if (behaviour === "FEE") return "INCOME";
    return undefined;
}

/**
 * The backend addresses a line's validation failure by its 1-based seqNo:
 * `Line 2 (ADMIN_FEE): credit account 200100 is inactive.` Pulling the number
 * out puts the complaint next to the row it is about; anything that does not
 * parse stays whole in the banner rather than being dropped.
 */
export function splitLineErrors(errors: string[]): { bySeq: Map<number, string[]>; rest: string[] } {
    const bySeq = new Map<number, string[]>();
    const rest: string[] = [];
    for (const raw of errors) {
        const m = /^Line\s+(\d+)\s*\(([^)]*)\)\s*:?\s*(.*)$/.exec(raw);
        if (!m) {
            rest.push(raw);
            continue;
        }
        const seq = Number(m[1]);
        const text = (m[3] || raw).trim();
        const list = bySeq.get(seq) ?? [];
        list.push(text);
        bySeq.set(seq, list);
    }
    return { bySeq, rest };
}

/**
 * Renders either a bare `yyyy-MM-dd` date or a full ISO timestamp as a date.
 *
 * <p>The two need opposite handling, and conflating them was the "same instant,
 * two dates" bug: a lease's `postedAt` (an {@code Instant}) showed 22/09 on the
 * header while the ticket history showed 23/09 for the same action, because this
 * used to slice the first ten characters — the *UTC* calendar date — off every
 * value. West of the date line that disagrees with any screen rendering the same
 * instant in local time.</p>
 *
 * <ul>
 *   <li>A full timestamp (has a {@code T}) is an instant with a real time zone:
 *       convert it to the viewer's local date, so it agrees everywhere.</li>
 *   <li>A bare {@code yyyy-MM-dd} has no time zone. {@code new Date("2026-09-11")}
 *       parses as UTC midnight, so east or west of Greenwich {@code toLocale…}
 *       could render the neighbouring day — a cheque grid that shifts every date
 *       is worse than no dates. Built from the parts, the Date lands on local
 *       midnight and the day is preserved.</li>
 * </ul>
 */
export function fmtIsoDate(iso: string | null | undefined, locale: string): string {
    if (!iso) return "—";
    const target = locale === "ar" ? "ar-AE" : "en-GB";
    if (iso.includes("T")) {
        const instant = new Date(iso);
        if (Number.isNaN(instant.getTime())) return iso;
        return instant.toLocaleDateString(target);
    }
    const [y, m, d] = iso.slice(0, 10).split("-").map(Number);
    if (!y || !m || !d) return iso;
    return new Date(y, m - 1, d).toLocaleDateString(target);
}

/**
 * Today in the `yyyy-MM-dd` shape every date input and date field expects — the
 * business (Asia/Dubai) date the server validates against, not the browser's
 * (break-it R3 money3 N4: a browser in Honolulu pre-filled yesterday).
 */
export function todayIso(): string {
    return businessTodayIso();
}

/**
 * The day after an ISO date, as an ISO date.
 *
 * `books_locked_through` is inclusive on the server — both
 * `LeaseTerminationService.validate` (:355-363) and
 * `SettlementService.requireUsableDate` (:669-679) refuse a date that is *not
 * after* it — so the earliest date a picker may offer is the day after, not the
 * lock itself. Built in UTC because a `yyyy-MM-dd` has no time zone and adding
 * a day through local midnight would land on the same date across a DST
 * boundary.
 */
export function isoDayAfter(iso: string | null | undefined): string | null {
    if (!iso) return null;
    const d = new Date(`${iso.slice(0, 10)}T00:00:00Z`);
    if (Number.isNaN(d.getTime())) return null;
    d.setUTCDate(d.getUTCDate() + 1);
    return d.toISOString().slice(0, 10);
}

/** The later of two ISO dates; either may be absent. `yyyy-MM-dd` sorts lexically. */
export function maxIso(a: string | null | undefined, b: string | null | undefined): string | undefined {
    if (!a) return b ?? undefined;
    if (!b) return a;
    return a > b ? a : b;
}

/** `iso`, pulled inside `[min, max]`. Either bound may be absent. */
export function clampIso(iso: string, min?: string | null, max?: string | null): string {
    if (min && iso < min) return min;
    if (max && iso > max) return max;
    return iso;
}

// ---- F15-04: instalments on a term with rent-free windows ----

type Ymd = { y: number; m: number; d: number };
const ymd = (iso: string): Ymd => {
    const [y, m, d] = iso.slice(0, 10).split("-").map(Number);
    return { y, m, d };
};
const iso = ({ y, m, d }: Ymd) => `${String(y).padStart(4, "0")}-${String(m).padStart(2, "0")}-${String(d).padStart(2, "0")}`;
const daysIn = (y: number, m: number) => new Date(Date.UTC(y, m, 0)).getUTCDate();
function plusMonths(date: string, k: number): string {
    const { y, m, d } = ymd(date);
    const total = y * 12 + (m - 1) + k;
    const ny = Math.floor(total / 12);
    const nm = (total % 12) + 1;
    return iso({ y: ny, m: nm, d: Math.min(d, daysIn(ny, nm)) });
}
function plusDays(date: string, k: number): string {
    const { y, m, d } = ymd(date);
    const t = new Date(Date.UTC(y, m - 1, d + k));
    return iso({ y: t.getUTCFullYear(), m: t.getUTCMonth() + 1, d: t.getUTCDate() });
}
/** java.time's MONTHS.between: whole months from a to b. */
function monthsBetween(a: string, b: string): number {
    const x = ymd(a);
    const z = ymd(b);
    let months = (z.y * 12 + z.m) - (x.y * 12 + x.m);
    const days = z.d - x.d;
    if (months > 0 && days < 0) months--;
    else if (months < 0 && days > 0) months++;
    return months;
}
function outOfFree(day: string, free: { fromDate: string; toDate: string }[]): string {
    let d = day;
    for (const p of free) if (d >= p.fromDate && d <= p.toDate) d = plusDays(p.toDate, 1);
    return d;
}

/**
 * How many instalments a term with rent-free windows can take — one per charged
 * month, the server's `ChequeGenerationService.chargedAnchors`: each month's due
 * date from the first, moved out of any free window, distinct and within the term.
 */
export function chargedMonths(firstDue: string, end: string, free: { fromDate: string; toDate: string }[]): number {
    const windows = [...free].sort((a, b) => a.fromDate.localeCompare(b.fromDate));
    const months = Math.max(monthsBetween(firstDue, plusDays(end, 1)), 1);
    const anchors: string[] = [];
    for (let k = 0; k < months; k++) {
        const a = outOfFree(plusMonths(firstDue, k), windows);
        if (a > end) continue;
        if (anchors.length && a <= anchors[anchors.length - 1]) continue;
        anchors.push(a);
    }
    return Math.max(anchors.length, 1);
}

/** F15-04: the Generate form's instalment count — the lease's terms, capped at the charged months. */
export function defaultInstallmentsFor(
    paymentTerms: number | null | undefined,
    firstDue: string | null | undefined,
    end: string | null | undefined,
    free: { fromDate: string; toDate: string }[] | null | undefined,
): number {
    const n = paymentTerms ?? 4;
    if (!free?.length || !firstDue || !end) return n;
    return Math.min(n, chargedMonths(firstDue, end, free));
}

/**
 * The end of a term of {@code months} whole months from {@code start}: the day before
 * the anniversary. The anniversary of a day the target month lacks (29 February,
 * 31 January + 1 month) is the day after the month's last day, so the term ends ON
 * that last day: 29/02/2028 + 12 months ends 28/02/2029 (365 days), not 27/02 (review
 * of R4-B M5). The server's `LeaseRenewalService.termEnd`.
 */
export function termEnd(start: string, months: number): string {
    const anniversary = plusMonths(start, months);
    return ymd(anniversary).d < ymd(start).d ? anniversary : plusDays(anniversary, -1);
}

/** The whole months a term runs by {@link termEnd}'s convention, or null when it is not a whole-month term. */
function wholeMonthTerm(start: string, end: string): number | null {
    const m = monthsBetween(start, plusDays(end, 1));
    for (const c of [m, m + 1]) if (c > 0 && termEnd(start, c) === end) return c;
    return null;
}

/**
 * F15-05: the end of a term as long as the current one, starting on {@code newStart} —
 * the server's `LeaseRenewalService.sameTermLength`: a whole-month term (by
 * {@link termEnd}) renews as the same number of months; any other as java.time's
 * Period (whole months, then days), so a renewal by percent is accepted as proposed.
 */
export function sameTermEnd(oldStart: string, oldEnd: string, newStart: string): string {
    const whole = wholeMonthTerm(oldStart, oldEnd);
    if (whole != null) return termEnd(newStart, whole);
    const afterOld = plusDays(oldEnd, 1);
    const months = monthsBetween(oldStart, afterOld);
    const anchor = plusMonths(oldStart, months);
    const days = Math.round((Date.parse(afterOld) - Date.parse(anchor)) / 86_400_000);
    return plusDays(plusDays(plusMonths(newStart, months), days), -1);
}

/**
 * Owner request (2026-09-29): a new contract's default term — 12 months, the UAE
 * tenancy convention (09/09/2026 → 08/09/2027; 31/01/2027 → 30/01/2028;
 * 29/02/2028 → 28/02/2029, see {@link termEnd}).
 */
export function defaultTermEnd(start: string): string {
    if (!/^\d{4}-\d{2}-\d{2}/.test(start)) return "";
    return termEnd(start, 12);
}

/**
 * The most cheques a term takes, and the wizard's default count: one a month, over
 * the whole months (rounded down) from {@code from} — the first due date, or the
 * start when there is none — to the end, at least 1. This is the generator's own
 * count (`DateMath.monthsInclusive` in `ChequeGenerationService`), which spaces
 * cheque i at from + floor(i × months ÷ n) months: one cheque more than this puts
 * two on the same date (review of R4-B I1). 09/09/2026 → 08/09/2027 is 12;
 * → 20/03/2027 is 6 (6 months and 12 days); from 15/09/2026 → 08/09/2027 is 11.
 */
export function chequeMonths(from: string, end: string): number {
    if (!/^\d{4}-\d{2}-\d{2}/.test(from) || !/^\d{4}-\d{2}-\d{2}/.test(end) || end < from) return 1;
    return Math.max(monthsBetween(from, plusDays(end, 1)), 1);
}

/** The charge type a wizard's rent is charged as: the RENT code, else the first RENT-behaviour type. */
export function rentChargeType(chargeTypes: ChargeType[]): ChargeType | undefined {
    const rent = chargeTypes.filter(c => c.behaviour === "RENT" && c.active !== false);
    return rent.find(c => c.code === "RENT") ?? rent[0];
}

/** The first RENT line's gross — the Terms step's "rent for the full term". 0 when there is none. */
export function rentAmountOf(rows: LineRow[], chargeTypes: ChargeType[]): number {
    const isRent = (id: string | null) => !!id && chargeTypes.find(c => c.id === id)?.behaviour === "RENT";
    return rows.find(r => isRent(r.chargeTypeId))?.grossAmount ?? 0;
}

/**
 * The rows with the rent for the full term set to {@code amount} — the one place
 * the Terms step writes it, so the Charges step shows the same line. The first
 * RENT line takes it; with none, the untouched blank starting line becomes the
 * RENT line; otherwise a RENT line is put first. Never a second RENT line.
 */
export function withRentAmount(rows: LineRow[], chargeTypes: ChargeType[], amount: number, rentVat: boolean): LineRow[] {
    const isRent = (id: string | null) => !!id && chargeTypes.find(c => c.id === id)?.behaviour === "RENT";
    const at = rows.findIndex(r => isRent(r.chargeTypeId));
    if (at >= 0) return rows.map((r, i) => (i === at ? { ...r, grossAmount: amount } : r));
    const type = rentChargeType(chargeTypes);
    if (!type) return rows;
    const key = rows.reduce((k, r) => Math.max(k, r.key), -1) + 1;
    const line: LineRow = { ...blankLine(key), chargeTypeId: type.id, grossAmount: amount, vatApplicable: rentVat };
    const blank = rows.findIndex(r => !r.chargeTypeId && !r.grossAmount && !r.discountAmount && !r.narration && !r.id);
    if (blank >= 0) return rows.map((r, i) => (i === blank ? { ...line, key: r.key } : r));
    return [line, ...rows];
}

// ---- Client meeting 1 Dec 2026 + Anil, 5 Dec 2026: the term in months, and the contract grace period ----

/** The longest term the Months box takes (10 years). */
export const MAX_TERM_MONTHS = 120;

/**
 * Anil, 5 Dec 2026 (replaces the 45 days / 3 / 6 / 12 month buttons): the end of a
 * term of {@code months} whole months from {@code start} — the day before the
 * anniversary, as the 12-month default does ({@link termEnd}: 01/01/2027 + 14 →
 * 29/02/2028; 31/01/2027 + 3 → 30/04/2027). "" when the start is not a date or
 * the count is not a whole number from 1 to {@link MAX_TERM_MONTHS}.
 */
export function monthsTermEnd(start: string, months: number): string {
    if (!/^\d{4}-\d{2}-\d{2}/.test(start)) return "";
    if (!Number.isInteger(months) || months < 1 || months > MAX_TERM_MONTHS) return "";
    return termEnd(start.slice(0, 10), months);
}

/**
 * The whole months a term runs ({@link monthsTermEnd}'s convention), or null when
 * it is not a whole-month term (e.g. 45 days) or either date is missing.
 */
export function termMonths(start: string, end: string): number | null {
    if (!/^\d{4}-\d{2}-\d{2}/.test(start) || !/^\d{4}-\d{2}-\d{2}/.test(end)) return null;
    const s = start.slice(0, 10);
    const e = end.slice(0, 10);
    return e < s ? null : wholeMonthTerm(s, e);
}

/** The days a term runs, both ends included (01/01/2027 → 31/12/2027 is 365), or null when it has no valid dates. */
export function termTotalDays(start: string, end: string): number | null {
    if (!/^\d{4}-\d{2}-\d{2}/.test(start) || !/^\d{4}-\d{2}-\d{2}/.test(end)) return null;
    const days = Math.round((Date.parse(end.slice(0, 10)) - Date.parse(start.slice(0, 10))) / 86_400_000) + 1;
    return days >= 1 ? days : null;
}

/**
 * Why a contract's grace period cannot be saved, as a `Leasing` message key, or
 * null when it can — the same three rules as the server's
 * `LeaseService.requireValidContractGrace`: both dates or neither, start not after
 * end, both inside the term.
 */
export function contractGraceError(
    termStart: string, termEnd: string, graceStart: string, graceEnd: string,
): "graceBothDates" | "graceOrder" | "graceOutsideTerm" | null {
    if (!graceStart && !graceEnd) return null;
    if (!graceStart || !graceEnd) return "graceBothDates";
    if (graceEnd < graceStart) return "graceOrder";
    if (!termStart || !termEnd || graceStart < termStart || graceEnd > termEnd) return "graceOutsideTerm";
    return null;
}

// ---- Client, 11 Dec 2026 (#3.1): a new contract's default deposit and admin fee ----

/**
 * The year's rent the contract's rent stands for, which the default deposit is a
 * percentage of. A 12-month term's rent is its annual rent; another whole-month term
 * scales by 12 ÷ months (6 months at 50,000 is 100,000 a year), and an odd-length
 * term by 365 ÷ days. A free grace period that runs to the end of the term is not
 * paid for, so it is left out: 13 months with the last month free is a 12-month rent.
 * 0 when the rent or the dates are missing.
 */
export function annualRentOf(rent: number, start: string, end: string, graceStart = "", graceEnd = ""): number {
    if (!(rent > 0) || !start || !end || end < start) return 0;
    const graceToEnd = !!graceStart && graceEnd === end && graceStart > start;
    const paidEnd = graceToEnd ? plusDays(graceStart, -1) : end;
    const months = termMonths(start, paidEnd);
    if (months) return months === 12 ? rent : round2((rent * 12) / months);
    const days = termTotalDays(start, paidEnd);
    return days ? round2((rent * 365) / days) : 0;
}

/** The default deposit: {@code percent}% of the annual rent, to the fils. 0 when either is 0. */
export function defaultDepositOf(annualRent: number, percent: number): number {
    if (!(annualRent > 0) || !(percent > 0)) return 0;
    return round2((annualRent * percent) / 100);
}

/**
 * What the new-contract form remembers about the lines it added itself: the deposit
 * row (by key) and the amount it last wrote there, whether the user has since made
 * the deposit their own, and whether the admin fee row has been added once.
 */
export type ContractDefaultsTrack = {
    depositKey: number | null;
    depositAmount: number | null;
    depositManual: boolean;
    feeAdded: boolean;
};

export const NO_DEFAULTS_TRACK: ContractDefaultsTrack = { depositKey: null, depositAmount: null, depositManual: false, feeAdded: false };

/**
 * The rows with the organisation's defaults applied (client, 11 Dec 2026, #3.1):
 *
 * <ul>
 * <li>a Security Deposit line at {@code deposit}, VAT off (a deposit never carries
 * VAT), re-priced every time this runs — when the rent or the term changes — until
 * the user changes its amount, its charge type or removes it. From then on it is
 * theirs and is left alone. A deposit line the user added before the rent was
 * entered is theirs from the start.</li>
 * <li>an Admin Fee line at {@code adminFee}, its VAT as the charge type's default,
 * added once. Removed or edited, it stays as the user left it.</li>
 * </ul>
 *
 * Returns the same array when nothing changes, so a caller's effect does not loop.
 */
export function withContractDefaults(
    rows: LineRow[],
    chargeTypes: ChargeType[],
    deposit: number,
    adminFee: number,
    track: ContractDefaultsTrack,
): { rows: LineRow[]; track: ContractDefaultsTrack } {
    const active = (code: string) => chargeTypes.find(c => c.code === code && c.active !== false);
    const depositType = active("SECURITY_DEPOSIT");
    const feeType = active("ADMIN_FEE");
    let next = rows;
    let t = track;
    let key = rows.reduce((k, r) => Math.max(k, r.key), -1) + 1;

    if (!t.depositManual && depositType && deposit > 0) {
        if (t.depositKey != null) {
            const row = next.find(r => r.key === t.depositKey);
            if (!row || row.chargeTypeId !== depositType.id || row.grossAmount !== t.depositAmount) {
                t = { ...t, depositManual: true };
            } else if (row.grossAmount !== deposit) {
                next = next.map(r => (r.key === t.depositKey ? { ...r, grossAmount: deposit } : r));
                t = { ...t, depositAmount: deposit };
            }
        } else if (next.some(r => r.chargeTypeId === depositType.id)) {
            t = { ...t, depositManual: true };
        } else {
            const line: LineRow = { ...blankLine(key++), chargeTypeId: depositType.id, grossAmount: deposit, vatApplicable: false };
            next = [...next, line];
            t = { ...t, depositKey: line.key, depositAmount: deposit };
        }
    }

    if (!t.feeAdded && feeType && adminFee > 0) {
        if (!next.some(r => r.chargeTypeId === feeType.id)) {
            next = [...next, { ...blankLine(key++), chargeTypeId: feeType.id, grossAmount: adminFee, vatApplicable: !!feeType.vatApplicableDefault }];
        }
        t = { ...t, feeAdded: true };
    }
    return { rows: next, track: t };
}
