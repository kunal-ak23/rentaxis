"use client";

import { useEffect, useState } from "react";
import { useSession } from "next-auth/react";
import { useLocale, useTranslations } from "next-intl";
import { Link } from "@/i18n/routing";
import { formatCurrencyCompact } from "@/lib/format";
import { activityText, isolate, type ActivityItem } from "@/components/dashboard/activityText";
import { collectionTile, type CollectionSummary } from "@/components/dashboard/collectionTile";
import { cn } from "@/lib/utils";
import { Activity, Calendar, LifeBuoy, Plus, TrendingDown, TrendingUp } from "lucide-react";
import { hasPermission, type UserRole } from "@/lib/rbac";
import { leaseApi } from "@/lib/api/leasing";
import { isAbortError } from "@/lib/api/abort";
import { useLatestRequest } from "@/hooks/useLatestRequest";
import { businessTodayIso } from "@/lib/businessDate";
import { buildPipeline, type PipelineStage } from "@/lib/dashboard/pipeline";
import ContractPipeline from "@/components/dashboard/ContractPipeline";
import GettingStarted from "@/components/dashboard/GettingStarted";
import TodayList from "@/components/dashboard/TodayList";
import UnitStatusBoard from "@/components/dashboard/UnitStatusBoard";

type DashboardSummary = {
  totalProperties: number;
  totalUnits: number;
  occupiedUnits: number;
  reservedUnits: number;
  vacantUnits: number;
  occupancyRate: number;
  activeLeases: number;
  draftLeases: number;
  expiringLeases: number;
  totalRentRevenue: number;
  collectedAmount: number;
  pendingAmount: number;
  pendingThisMonthAmount: number;
  overdueAmount: number;
  recentActivity: ActivityItem[];
} & CollectionSummary;

type MonthlyPoint = {
  month: string;
  ym: string;
  expected: number;
  collected: number;
};

// "en" alone renders US-style MM/DD/YYYY; UAE wants DD/MM/YYYY.
const dateTag = (locale: string) => (locale === "ar" ? "ar-AE" : "en-GB");

// Takes the translator and locale rather than reaching for a hook: this is a
// module-level helper, not a component.
function formatTimeAgo(
  timestamp: string,
  t: (key: string, values?: Record<string, string | number | Date>) => string,
  locale: string,
): string {
  const now = new Date();
  const date = new Date(timestamp);
  const diffMs = now.getTime() - date.getTime();
  const diffMins = Math.floor(diffMs / 60000);
  const diffHours = Math.floor(diffMs / 3600000);
  const diffDays = Math.floor(diffMs / 86400000);

  if (diffMins < 1) return t("justNow");
  if (diffMins < 60) return t("minutesAgo", { n: diffMins });
  if (diffHours < 24) return t("hoursAgo", { n: diffHours });
  if (diffDays < 7) return t("daysAgo", { n: diffDays });
  return date.toLocaleDateString(dateTag(locale));
}

function Sparkline({ data, color }: { data: number[]; color: string }) {
  const w = 100;
  const h = 28;
  const max = Math.max(...data);
  const min = Math.min(...data);
  const span = max - min || 1;
  const points = data.map((d, i) => {
    const x = (i / (data.length - 1)) * w;
    const y = h - ((d - min) / span) * (h - 4) - 2;
    return `${x},${y}`;
  });
  const path = points.map((p, i) => `${i === 0 ? "M" : "L"}${p}`).join(" ");
  const area = `${path} L${w},${h} L0,${h} Z`;

  return (
    <svg viewBox={`0 0 ${w} ${h}`} preserveAspectRatio="none" className="w-full" style={{ height: h }}>
      <path d={area} fill={color} opacity="0.12" />
      <path d={path} fill="none" stroke={color} strokeWidth="1.5" strokeLinejoin="round" strokeLinecap="round" />
    </svg>
  );
}

function StatCard({
  label,
  value,
  unit,
  delta,
  deltaPos = true,
  sub,
  note,
  sparkData,
  sparkColor,
}: {
  label: string;
  value: string;
  unit?: string;
  delta?: string;
  deltaPos?: boolean;
  sub?: string;
  /** A second, quieter line under `sub`. */
  note?: string;
  sparkData?: number[];
  sparkColor?: string;
}) {
  return (
    <div className="bg-surface border border-border rounded-[var(--radius-lg)] p-5 flex flex-col gap-2.5">
      <div className="flex items-center justify-between">
        <span className="text-[12.5px] text-[var(--ink-500)] font-medium">{label}</span>
        {delta && (
          <span className={cn("flex items-center gap-1 text-[12px] font-semibold", deltaPos ? "text-[var(--green-600)]" : "text-[var(--red-600)]")}>
            {deltaPos ? <TrendingUp size={11} /> : <TrendingDown size={11} />} {delta}
          </span>
        )}
      </div>
      <div className="flex items-baseline gap-1.5">
        <span className="font-serif text-[28px] font-semibold tracking-tight leading-none">{value}</span>
        {unit && <span className="text-[13px] text-[var(--ink-500)] font-medium">{unit}</span>}
      </div>
      {sub && <p className="text-[12px] text-[var(--ink-500)]">{sub}</p>}
      {note && <p className="text-[11.5px] text-[var(--ink-500)]">{note}</p>}
      {sparkData && <Sparkline data={sparkData} color={sparkColor ?? "var(--accent)"} />}
    </div>
  );
}

function CollectionChart({ data }: { data: MonthlyPoint[] }) {
  const t = useTranslations("Dashboard");
  if (data.length === 0) {
    return (
      <div className="bg-surface border border-border rounded-[var(--radius-lg)] p-5">
        <div className="text-[13px] text-[var(--ink-500)] mb-0.5">{t("collectionVsExpected")}</div>
        <div className="font-serif text-[20px] font-semibold text-foreground mb-3">{t("twelveMonthPerformance")}</div>
        <p className="text-sm text-[var(--ink-500)] py-16 text-center">{t("noCollectionData")}</p>
      </div>
    );
  }
  const months = data.map((d) => d.month);
  const expected = data.map((d) => d.expected);
  const collected = data.map((d) => d.collected);
  // Headroom above the largest value so the lines don't touch the top edge.
  const max = Math.max(1, ...expected, ...collected) * 1.1;
  const w = 600;
  const h = 200;
  const p = { l: 40, r: 12, t: 12, b: 28 };
  const cw = w - p.l - p.r;
  const ch = h - p.t - p.b;
  const x = (i: number) => p.l + (i / (months.length - 1)) * cw;
  const y = (v: number) => p.t + ch - (v / max) * ch;

  const expPath = expected.map((v, i) => `${i === 0 ? "M" : "L"}${x(i)},${y(v)}`).join(" ");
  const colPath = collected.map((v, i) => `${i === 0 ? "M" : "L"}${x(i)},${y(v)}`).join(" ");
  const colArea = `${colPath} L${x(months.length - 1)},${p.t + ch} L${x(0)},${p.t + ch} Z`;

  return (
    <div className="bg-surface border border-border rounded-[var(--radius-lg)] p-5">
      <div className="flex justify-between items-start mb-3.5">
        <div>
          <div className="text-[13px] text-[var(--ink-500)] mb-0.5">{t("collectionVsExpected")}</div>
          <div className="font-serif text-[20px] font-semibold text-foreground">{t("twelveMonthPerformance")}</div>
        </div>
      </div>
      <svg viewBox={`0 0 ${w} ${h}`} className="w-full h-[200px] block">
        <path d={colArea} fill="var(--ink-900)" opacity="0.06" />
        <path d={expPath} fill="none" stroke="var(--gold-500)" strokeWidth="1.5" strokeDasharray="4 3" />
        <path d={colPath} fill="none" stroke="var(--ink-900)" strokeWidth="2" />
      </svg>
    </div>
  );
}

/**
 * Home for a role with no portfolio figures to show (TENANT_USER): the greeting
 * and the way to Help, which is the other page the role's menu offers.
 */
function LimitedHome({ name }: { name?: string | null }) {
  const t = useTranslations("Dashboard");
  const locale = useLocale();
  const now = new Date();
  const hour = now.getHours();
  const greetingKey = hour < 12 ? "greetingMorning" : hour < 18 ? "greetingAfternoon" : "greetingEvening";
  const firstName = name?.split(" ")[0] ?? "there";
  const dayLabel = now.toLocaleDateString(dateTag(locale), { weekday: "long", day: "2-digit", month: "short", year: "numeric" });
  return (
    <div className="flex flex-col gap-5" data-testid="home-limited">
      <div data-tour="dashboard-header">
        <p className="text-[12.5px] text-[var(--ink-500)] mb-1">{dayLabel}</p>
        <h1 className="font-serif text-[28px] font-semibold tracking-tight m-0">{t(greetingKey, { name: firstName })}</h1>
      </div>
      <div className="bg-surface border border-border rounded-[var(--radius-lg)] p-6 flex flex-col items-start gap-3">
        <p className="text-[14px] font-semibold text-foreground">{t("limitedHomeTitle")}</p>
        <p className="text-[13px] text-[var(--ink-600)]">{t("limitedHomeBody")}</p>
        <Link
          href="/dashboard/help"
          data-testid="home-limited-help"
          className="inline-flex items-center gap-1.5 h-8 px-3 text-[12.5px] font-semibold rounded-[var(--radius)] border border-border bg-surface hover:bg-input/40"
        >
          <LifeBuoy size={13} /> {t("limitedHomeHelp")}
        </Link>
      </div>
    </div>
  );
}

export default function DashboardPage() {
  const t = useTranslations("Dashboard");
  const tCheques = useTranslations("Cheques");
  const locale = useLocale();
  const { data: session, status: sessionStatus } = useSession();
  const tToday = useTranslations("Today");
  const role = session?.user?.role as UserRole | undefined;
  // Sandbox role test M4: a role the summary endpoints refuse (TENANT_USER) gets a
  // Home without figures instead of two 403s and "Unable to load dashboard data".
  // Decided only once the session has loaded, so no request goes out on a guess.
  const sessionLoading = sessionStatus === "loading";
  const noSummary = !!role && !hasPermission(role, "canViewDashboardSummary");
  const canManageLeases = hasPermission(role, "canManageLeases");
  const canViewLeases = hasPermission(role, "canViewLeases");
  const canSeeBoard = hasPermission(role, "canViewProperties");
  const [summary, setSummary] = useState<DashboardSummary | null>(null);
  const [pipeline, setPipeline] = useState<PipelineStage[] | null>(null);
  const [monthly, setMonthly] = useState<MonthlyPoint[]>([]);
  const [loading, setLoading] = useState(true);
  // Break round 3, F1: aborted on unmount (navigating away mid-load), silently.
  const beginSummary = useLatestRequest();

  useEffect(() => {
    if (sessionLoading) return;
    if (noSummary) {
      setLoading(false);
      return;
    }
    const { signal, isCurrent } = beginSummary();
    const load = async () => {
      try {
        const [summaryRes, monthlyRes] = await Promise.all([
          fetch("/api/proxy/v1/dashboard/summary", { signal }),
          fetch("/api/proxy/v1/dashboard/monthly-collections", { signal }),
        ]);
        // Review M4: each body is read and set on its own, as before — a bad
        // monthly body must not keep the summary cards empty.
        if (summaryRes.ok) {
          const summaryBody = await summaryRes.json();
          if (!isCurrent()) return;
          setSummary(summaryBody);
        }
        if (monthlyRes.ok) {
          const monthlyBody = await monthlyRes.json();
          if (!isCurrent()) return;
          setMonthly(Array.isArray(monthlyBody) ? monthlyBody : []);
        }
      } catch (err) {
        if (isAbortError(err) || !isCurrent()) return;
        console.error(err);
      } finally {
        if (isCurrent()) setLoading(false);
      }
    };

    load();
  }, [beginSummary, sessionLoading, noSummary]);

  // Spec §1a: the contract pipeline, from counts and bounded pages of GET /leases/paged.
  useEffect(() => {
    if (!canViewLeases) return;
    let alive = true;
    const today = businessTodayIso();
    Promise.all([
      leaseApi.paged({ status: "DRAFT", sort: "startDate,asc", size: 1 }),
      leaseApi.paged({ status: "PENDING_SIGNATURE", sort: "startDate,asc", size: 1 }),
      // #105 N3: matches the Contracts list's own Upcoming read (contractRead's
      // "bounded"/"upcoming" case) — a mismatched bound here made Home's count
      // (and whether it showed "N+") disagree with what the list showed after
      // the click-through.
      leaseApi.paged({ status: "ACTIVE", sort: "startDate,desc", size: 100 }),
      leaseApi.paged({ status: "ACTIVE", sort: "endDate,asc", size: 100 }),
      leaseApi.paged({ status: "NOTICE_GIVEN", sort: "endDate,asc", size: 1 }),
      leaseApi.paged({ status: "TERMINATED", sort: "endDate,asc", size: 1 }),
      leaseApi.paged({ status: "EXPIRED", sort: "endDate,asc", size: 1 }),
    ])
      .then(([draft, pending, activeByStart, activeByEnd, notice, terminated, expired]) => {
        if (alive) setPipeline(buildPipeline({ draft, pending, activeByStart, activeByEnd, notice, terminated, expired }, today));
      })
      .catch(() => {});
    return () => { alive = false; };
  }, [canViewLeases]);

  if (noSummary) {
    return <LimitedHome name={session?.user?.name} />;
  }

  if (loading) {
    return <div className="p-7 text-sm text-[var(--ink-500)]">Loading dashboard…</div>;
  }

  if (!summary) {
    return (
      <div className="p-7">
        <div className="text-center py-24 bg-surface border border-dashed border-border rounded-2xl flex flex-col items-center">
          <div className="w-16 h-16 bg-[var(--sand-100)] rounded-2xl flex items-center justify-center text-muted mb-6">
            <Activity size={32} />
          </div>
          <p className="text-sm font-semibold text-muted tracking-wide">{t("unableToLoad")}</p>
        </div>
      </div>
    );
  }

  const firstName = session?.user?.name?.split(" ")[0] ?? "there";
  const now = new Date();
  // The greeting was hardcoded "Good morning" at every hour of the day.
  const hour = now.getHours();
  const greetingKey = hour < 12 ? "greetingMorning" : hour < 18 ? "greetingAfternoon" : "greetingEvening";
  // `undefined` here meant the browser's locale, not the app's, so an Arabic
  // page still rendered its dates in whatever the browser was set to (#177).
  const dayLabel = now.toLocaleDateString(dateTag(locale), {
    weekday: "long",
    day: "2-digit",
    month: "short",
    year: "numeric",
  });

  // Collected against this month's dues (gap #59): both sides by due date, so
  // a catch-up banking run of old cheques shows as arrears rather than as a
  // multiple of the month. The sparkline is the monthly series, which is by
  // due month too.
  const tile = collectionTile(summary);
  // Older summaries (and test fixtures) may not carry the field yet.
  const reservedUnits = summary.reservedUnits ?? 0;
  const money = (v: number) => isolate(formatCurrencyCompact(v));
  const collectedSub =
    tile.percent == null
      ? t("nothingDueThisMonth")
      : t("ofDueThisMonth", { amount: money(tile.due), percent: tile.percent });
  let collectedNote: string | undefined;
  if (tile.arrears > 0 && tile.advance > 0) {
    collectedNote = t("collectedArrearsAndAdvance", { arrears: money(tile.arrears), advance: money(tile.advance) });
  } else if (tile.arrears > 0) {
    collectedNote = t("collectedArrearsOnly", { amount: money(tile.arrears) });
  } else if (tile.advance > 0) {
    collectedNote = t("collectedAdvanceOnly", { amount: money(tile.advance) });
  }
  const collectedSpark = monthly.map((m) => m.collected);
  // One "expiring" figure on the page: the pipeline's 60 days (the summary counts 30) once it has loaded.
  const expiringStage = pipeline?.find(s => s.id === "expiring");
  const expiringCount = expiringStage?.count ?? summary.expiringLeases;
  // A capped stage is a lower bound, and says so (R1 P3-6).
  const expiringLabel = expiringStage?.capped ? `${expiringCount}+` : String(expiringCount);

  return (
    <div className="flex flex-col gap-5">
      <div className="flex flex-wrap items-end justify-between gap-3" data-tour="dashboard-header">
        <div>
          <p className="text-[12.5px] text-[var(--ink-500)] mb-1">{dayLabel}</p>
          <h1 className="font-serif text-[28px] font-semibold tracking-tight m-0">{t(greetingKey, { name: firstName })}</h1>
          <p className="text-[13.5px] text-[var(--ink-600)] mt-1">
            <span className="text-[var(--gold-700)] font-semibold">{expiringStage?.capped ? tToday("expiringCapped", { count: expiringCount }) : t("expiringLeasesCount", { count: expiringCount })}</span>
            {summary.overdueAmount > 0 ? <span className="text-[var(--red-600)] font-semibold ml-1.5">· {t("overdueSuffix", { amount: formatCurrencyCompact(summary.overdueAmount) })}</span> : null}
          </p>
        </div>
        <div className="flex gap-2">
          {/* The month is a label, not a picker: the tiles are always this month. */}
          <span className="flex items-center gap-1.5 h-8 px-3 text-[12.5px] font-medium border border-border rounded-[var(--radius)] bg-surface">
            <Calendar size={13} />
            {now.toLocaleDateString(dateTag(locale), { month: "short", year: "numeric" })}
          </span>
          {canManageLeases && (
          <Link href="/dashboard/leases?new=1" data-testid="home-new-contract" className="flex items-center gap-1.5 h-8 px-3 text-[12.5px] font-semibold rounded-[var(--radius)] bg-[var(--ink-900)] text-white">
            <Plus size={13} /> {t("newLease")}
          </Link>
          )}
        </div>
      </div>

      {canManageLeases && (
        <GettingStarted
          projects={summary.totalProperties}
          units={summary.totalUnits}
          hasContracts={pipeline ? pipeline.some(s => s.count > 0) : null}
        />
      )}

      {pipeline && <ContractPipeline stages={pipeline} />}

      <TodayList role={role} pipeline={pipeline} />

      <div className="grid grid-cols-1 md:grid-cols-2 xl:grid-cols-4 gap-3.5">
        <StatCard
          label={t("collectedAgainstDues")}
          value={formatCurrencyCompact(tile.collected)}
          sub={collectedSub}
          note={collectedNote}
          sparkData={collectedSpark.length ? collectedSpark : undefined}
          sparkColor="var(--green-600)"
        />
        <StatCard
          label={t("pendingThisMonth")}
          value={formatCurrencyCompact(summary.pendingThisMonthAmount)}
          sub={t("dueThisMonthUnpaid")}
        />
        {/* Home › Unit Status lands on the board below; without it, here (/dashboard#unit-status). */}
        <div id={canSeeBoard ? undefined : "unit-status"} className="scroll-mt-6 [&>div]:h-full" data-testid="kpi-unit-status">
          <StatCard
            label={tToday("unitStatus")}
            value={summary.occupancyRate.toFixed(1)}
            unit="%"
            sub={tToday("unitStatusLine", {
              occupied: summary.occupiedUnits,
              expiring: expiringLabel,
              vacant: summary.vacantUnits,
            })}
            note={[
              t("unitsLeased", { occupied: summary.occupiedUnits, total: summary.totalUnits }),
              reservedUnits > 0 ? t("reservedSubline", { count: reservedUnits }) : null,
              tToday("portfolioNote", { properties: summary.totalProperties, active: summary.activeLeases }),
            ].filter(Boolean).join(" · ")}
          />
        </div>
        <Link
          href="/dashboard/collections?tab=overdue"
          data-testid="kpi-overdue"
          aria-label={t("viewOverduePayments")}
          className="block rounded-[var(--radius-lg)] transition-all hover:shadow-sm focus:outline-none focus:ring-2 focus:ring-primary/30 [&>div]:hover:border-primary"
        >
          <StatCard
            label={t("overdue")}
            value={formatCurrencyCompact(summary.overdueAmount)}
            sub={t("requiresFollowUp")}
          />
        </Link>
      </div>

      {/* Spec §6: one chart — collections against what fell due; occupancy is on Unit Status. */}
      <CollectionChart data={monthly} />

      {canSeeBoard && <UnitStatusBoard />}

      <div className="bg-surface border border-border rounded-[var(--radius-lg)] p-5" data-testid="recent-activity">
        <div className="font-serif text-[20px] font-semibold text-foreground mb-3">{t("recentActivity")}</div>
        {summary.recentActivity.length === 0 ? (
          <p className="text-[13px] text-[var(--ink-500)]">{t("noActivityYet")}</p>
        ) : (
          <div className="space-y-2">
            {summary.recentActivity.slice(0, 8).map((item, index) => (
              <div key={`${item.timestamp}-${index}`} className="flex items-center gap-3 py-2 border-t border-border first:border-t-0">
                <div className="w-7 h-7 rounded-full bg-[var(--sand-100)] flex items-center justify-center text-[10px] font-semibold text-[var(--ink-700)]">
                  {item.type.slice(0, 2)}
                </div>
                <div className="flex-1 min-w-0">
                  <p className="text-[13px] text-foreground truncate">{activityText(item, t, tCheques)}</p>
                </div>
                <div className="text-[11px] text-[var(--ink-500)] whitespace-nowrap">{formatTimeAgo(item.timestamp, t, locale)}</div>
              </div>
            ))}
          </div>
        )}
      </div>
    </div>
  );
}
