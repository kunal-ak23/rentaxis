"use client";

import { Suspense, useCallback, useEffect, useState } from "react";
import { useSearchParams } from "next/navigation";
import { useSession } from "next-auth/react";
import { useLocale, useTranslations } from "next-intl";
import { Link } from "@/i18n/routing";
import { formatCurrencyCompact } from "@/lib/format";
import { activityText, isolate, type ActivityItem } from "@/components/dashboard/activityText";
import { collectionTile, type CollectionSummary } from "@/components/dashboard/collectionTile";
import { cn } from "@/lib/utils";
import {
  Activity, AlertTriangle, Building2, Calendar, Clock, LifeBuoy, Loader2, Plus, RefreshCw, TrendingDown, TrendingUp, Wallet,
  type LucideIcon,
} from "lucide-react";
import { hasPermission, type UserRole } from "@/lib/rbac";
import { leaseApi } from "@/lib/api/leasing";
import { isAbortError } from "@/lib/api/abort";
import { useLatestRequest } from "@/hooks/useLatestRequest";
import { businessTodayIso } from "@/lib/businessDate";
import { buildPipeline, type PipelineStage } from "@/lib/dashboard/pipeline";
import ContractPipeline from "@/components/dashboard/ContractPipeline";
import GettingStarted from "@/components/dashboard/GettingStarted";
import TodayList from "@/components/dashboard/TodayList";
import PortfolioSection from "@/components/dashboard/portfolio/PortfolioSection";
import {
  fetchActivities, fetchNonRenewals, fetchPortfolioProperties, fetchVacancy,
  type DashboardActivity, type DashboardVacancy, type NonRenewalBuildings, type PortfolioProperty,
} from "@/lib/api/portfolioDashboard";
import VacancyCard from "@/components/dashboard/home/VacancyCard";
import NonRenewalCard from "@/components/dashboard/home/NonRenewalCard";
import DailyActivitiesCard from "@/components/dashboard/home/DailyActivitiesCard";
import { monthLabel, monthOf, monthOptions, pendingSeries, percentChange, propertyName } from "@/lib/dashboard/portfolio";
import { parseHomeTab, type HomeTab } from "@/lib/dashboard/brief";
import HomeTabsBar from "@/components/dashboard/home/tabs/HomeTabsBar";
import BriefTab from "@/components/dashboard/home/tabs/BriefTab";
import LeasingTab from "@/components/dashboard/home/tabs/LeasingTab";
import ChequeReturnsTab from "@/components/dashboard/home/tabs/ChequeReturnsTab";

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
  /** The month's rows still to clear (REGISTERED / DEPOSITED / ONLINE_PENDING): the pending card's basis. */
  pending?: number;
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
  const h = 22;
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

type Tone = "ink" | "teal" | "green" | "amber";

const TONES: Record<Tone, { card: string; icon: string; label: string; sub: string; spark: string }> = {
  ink: {
    card: "bg-[var(--ink-900)] border-[var(--ink-900)] text-white",
    icon: "bg-[var(--gold-500)] text-[var(--ink-900)]",
    label: "text-white/70",
    sub: "text-white/65",
    spark: "var(--gold-500)",
  },
  teal: {
    card: "bg-[var(--teal-100)]/55 border-[var(--teal-100)]",
    icon: "bg-[var(--teal-600)] text-white",
    label: "text-[var(--teal-700)]",
    sub: "text-[var(--ink-500)]",
    spark: "var(--teal-600)",
  },
  green: {
    card: "bg-[var(--green-100)]/55 border-[var(--green-100)]",
    icon: "bg-[var(--green-600)] text-white",
    label: "text-[var(--green-600)]",
    sub: "text-[var(--ink-500)]",
    spark: "var(--green-600)",
  },
  amber: {
    card: "bg-[var(--amber-100)]/60 border-[var(--amber-100)]",
    icon: "bg-[var(--amber-600)] text-white",
    label: "text-[var(--amber-600)]",
    sub: "text-[var(--ink-500)]",
    spark: "var(--amber-600)",
  },
};

function StatCard({
  tone,
  icon: Icon,
  label,
  value,
  unit,
  delta,
  deltaPos = true,
  sub,
  note,
  sparkData,
  children,
}: {
  tone: Tone;
  icon: LucideIcon;
  label: string;
  value: string;
  unit?: string;
  delta?: string;
  deltaPos?: boolean;
  sub?: string;
  /** A second, quieter line under `sub`. */
  note?: string;
  sparkData?: number[];
  /** Anything drawn under the figures instead of a sparkline (a bar, a breakdown). */
  children?: React.ReactNode;
}) {
  const c = TONES[tone];
  return (
    // 14 Dec 2026 meeting: at 100% zoom on a 1366×768 laptop the KPI row and the
    // building tiles must fit without zooming out, so the cards are tighter.
    <div className={cn("h-full border rounded-[var(--radius-lg)] p-4 flex flex-col gap-1.5 shadow-[var(--shadow-sm)]", c.card)}>
      <div className="flex items-start justify-between gap-2">
        <span className={cn("text-[12px] font-semibold leading-snug", c.label)}>{label}</span>
        <span className={cn("shrink-0 grid place-items-center w-7 h-7 rounded-full", c.icon)} aria-hidden>
          <Icon size={14} />
        </span>
      </div>
      <div className="flex items-baseline gap-1.5 -mt-1">
        <span className="font-serif text-[24px] font-semibold tracking-tight leading-none"><bdi dir="ltr">{value}</bdi></span>
        {unit && <span className={cn("text-[12.5px] font-medium", c.sub)}>{unit}</span>}
      </div>
      {sub && <p className={cn("text-[11.5px] leading-snug", c.sub)}>{sub}</p>}
      {note && <p className={cn("text-[11px] leading-snug", c.sub)}>{note}</p>}
      {delta && (
        <span data-testid="kpi-delta" className={cn("inline-flex w-fit items-center gap-1 rounded-full px-2 py-0.5 text-[11.5px] font-semibold",
          tone === "ink"
            ? deltaPos ? "bg-white/10 text-[var(--gold-400)]" : "bg-white/10 text-[#F2A79F]"
            : deltaPos ? "bg-[var(--green-100)] text-[var(--green-600)]" : "bg-[var(--red-100)] text-[var(--red-600)]")}>
          {deltaPos ? <TrendingUp size={11} aria-hidden /> : <TrendingDown size={11} aria-hidden />} {delta}
        </span>
      )}
      <div className="mt-auto pt-0.5">
        {children ?? (sparkData && sparkData.length > 1 ? <Sparkline data={sparkData} color={c.spark} /> : null)}
      </div>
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

/**
 * Home, in three tabs (client meeting, 16 Dec 2026): Brief (the default, buildings first), Leasing & renewals and
 * Cheque returns. The tab is in the URL (`?tab=leasing`, `?tab=cheques`; Brief has none), so it can be linked and
 * survives a reload. `useSearchParams` needs a Suspense boundary for `next build`.
 */
export default function DashboardPage() {
  return (
    <Suspense fallback={<HomeFallback />}>
      <DashboardHome />
    </Suspense>
  );
}

function HomeFallback() {
  const tTabs = useTranslations("HomeTabs");
  return <div className="p-7 text-sm text-[var(--ink-500)]">{tTabs("loading")}</div>;
}

/** The tab asked for in the URL, kept in step with back/forward; a click pushes the new tab onto the history. */
function useHomeTab(): [HomeTab, (tab: HomeTab) => void] {
  const params = useSearchParams();
  const requested = params?.get("tab") ?? null;
  const [tab, setTab] = useState<HomeTab>(() => parseHomeTab(requested ?? readTabFromLocation()));
  // A client-side navigation to another `?tab=` (a link, not this hook's own pushState) moves the tab, during render.
  const [seen, setSeen] = useState(requested);
  if (requested !== seen) {
    setSeen(requested);
    if (requested != null) setTab(parseHomeTab(requested));
  }
  useEffect(() => {
    const onPop = () => setTab(parseHomeTab(readTabFromLocation()));
    window.addEventListener("popstate", onPop);
    return () => window.removeEventListener("popstate", onPop);
  }, []);
  const select = useCallback((next: HomeTab) => {
    setTab(next);
    if (typeof window === "undefined") return;
    const q = new URLSearchParams(window.location.search);
    if (next === "brief") q.delete("tab");
    else q.set("tab", next);
    const query = q.toString();
    window.history.pushState(null, "", `${window.location.pathname}${query ? `?${query}` : ""}`);
  }, []);
  return [tab, select];
}

function readTabFromLocation(): string | null {
  return typeof window === "undefined" ? null : new URLSearchParams(window.location.search).get("tab");
}

function DashboardHome() {
  const t = useTranslations("Dashboard");
  const tCheques = useTranslations("Cheques");
  const locale = useLocale();
  const { data: session, status: sessionStatus } = useSession();
  const tToday = useTranslations("Today");
  const tPortfolio = useTranslations("Portfolio");
  const tTabs = useTranslations("HomeTabs");
  const role = session?.user?.role as UserRole | undefined;
  // Sandbox role test M4: a role the summary endpoints refuse (TENANT_USER) gets a
  // Home without figures instead of two 403s and "Unable to load dashboard data".
  // Decided only once the session has loaded, so no request goes out on a guess.
  const sessionLoading = sessionStatus === "loading";
  const noSummary = !!role && !hasPermission(role, "canViewDashboardSummary");
  const canManageLeases = hasPermission(role, "canManageLeases");
  const canViewLeases = hasPermission(role, "canViewLeases");
  // The buildings section reads GET /dashboard/properties, which admits the summary's
  // roles; only the property page behind "View full report" needs canViewProperties.
  const canOpenProperty = hasPermission(role, "canViewProperties");
  const canOpenCheques = hasPermission(role, "canManageCheques");
  const [tab, selectTab] = useHomeTab();
  const currentMonth = monthOf(businessTodayIso());
  const [month, setMonth] = useState(currentMonth);
  const [reload, setReload] = useState(0);
  const [summary, setSummary] = useState<DashboardSummary | null>(null);
  const [pipeline, setPipeline] = useState<PipelineStage[] | null>(null);
  const [monthly, setMonthly] = useState<MonthlyPoint[]>([]);
  const [properties, setProperties] = useState<PortfolioProperty[] | null>(null);
  // A failed tiles read says so (with Retry) instead of dropping the section.
  const [propertiesFailed, setPropertiesFailed] = useState(false);
  const [propertiesReload, setPropertiesReload] = useState(0);
  const [loading, setLoading] = useState(true);
  const [refreshing, setRefreshing] = useState(false);
  // Break round 3, F1: aborted on unmount (navigating away mid-load), silently.
  const beginSummary = useLatestRequest();
  const beginProperties = useLatestRequest();
  // Home's lower cards (client mockup, 15 Dec 2026): positions as of today, not the picked month.
  // null while loading; "failed" says so in the card instead of loading for ever.
  const [vacancy, setVacancy] = useState<DashboardVacancy | null | "failed">(null);
  const [nonRenewals, setNonRenewals] = useState<NonRenewalBuildings | null | "failed">(null);
  const [activities, setActivities] = useState<DashboardActivity[] | null | "failed">(null);
  const beginCards = useLatestRequest();

  useEffect(() => {
    if (sessionLoading) return;
    if (noSummary) {
      setLoading(false);
      return;
    }
    const { signal, isCurrent } = beginSummary();
    const q = `?month=${encodeURIComponent(month)}`;
    setRefreshing(true);
    const load = async () => {
      try {
        const [summaryRes, monthlyRes] = await Promise.all([
          fetch(`/api/proxy/v1/dashboard/summary${q}`, { signal }),
          fetch(`/api/proxy/v1/dashboard/monthly-collections${q}`, { signal }),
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
        if (isCurrent()) {
          setLoading(false);
          setRefreshing(false);
        }
      }
    };

    load();
  }, [beginSummary, sessionLoading, noSummary, month, reload]);

  // The building tiles, for the same month (client request, Dec 2026).
  useEffect(() => {
    if (sessionLoading || noSummary) return;
    const { signal, isCurrent } = beginProperties();
    fetchPortfolioProperties(month, signal)
      .then(rows => { if (isCurrent()) { setProperties(rows); setPropertiesFailed(false); } })
      .catch(err => { if (!isAbortError(err) && isCurrent()) { setProperties([]); setPropertiesFailed(true); } });
  }, [beginProperties, sessionLoading, noSummary, month, reload, propertiesReload]);

  // Building-wise vacancy, non-renewal buildings and the day's new contracts and renewals.
  // Each card loads on its own; one that fails shows empty rather than holding up the others.
  useEffect(() => {
    if (sessionLoading || noSummary) return;
    const { signal, isCurrent } = beginCards();
    const failed = (set: (v: "failed") => void) => (err: unknown) => { if (!isAbortError(err) && isCurrent()) set("failed"); };
    fetchVacancy(signal).then(v => { if (isCurrent()) setVacancy(v); }).catch(failed(setVacancy));
    fetchNonRenewals(signal).then(v => { if (isCurrent()) setNonRenewals(v); }).catch(failed(setNonRenewals));
    fetchActivities({ page: 0, size: 10 }, signal)
      .then(v => { if (isCurrent()) setActivities(Array.isArray(v.content) ? v.content : []); })
      .catch(failed(setActivities));
  }, [beginCards, sessionLoading, noSummary, reload]);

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
  // due month too — and so is the comparison with the month before.
  const tile = collectionTile(summary);
  const isCurrentMonth = month === currentMonth;
  const monthName = monthLabel(month, locale);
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
  const pendingSpark = pendingSeries(monthly);
  // The same basis both sides: the month's cleared rows against the month before's.
  const previousPoint = monthly.length >= 2 && monthly[monthly.length - 1]?.ym === month ? monthly[monthly.length - 2] : null;
  const collectedChange = previousPoint ? percentChange(tile.collected, previousPoint.collected) : null;
  const collectedDelta = collectedChange == null ? undefined
    : t("vsLastMonth", { delta: isolate(`${collectedChange > 0 ? "+" : ""}${collectedChange.toFixed(1)}%`) });
  // One "expiring" figure on the page: the pipeline's 60 days (the summary counts 30) once it has loaded.
  const expiringStage = pipeline?.find(s => s.id === "expiring");
  const expiringCount = expiringStage?.count ?? summary.expiringLeases;
  // A capped stage is a lower bound, and says so (R1 P3-6).
  const expiringLabel = expiringStage?.capped ? `${expiringCount}+` : String(expiringCount);
  const totalUnits = summary.totalUnits || 0;
  const bar = (part: number) => `${totalUnits > 0 ? Math.min(100, (part / totalUnits) * 100) : 0}%`;
  const overdueBuildings = (properties ?? []).filter(p => p.overdueAmount > 0).sort((a, b) => b.overdueAmount - a.overdueAmount);
  const overdueMax = overdueBuildings[0]?.overdueAmount ?? 0;
  const buildingCount = properties?.length ?? summary.totalProperties;

  return (
    <div className="flex flex-col gap-4">
      <div className="flex flex-wrap items-end justify-between gap-3" data-tour="dashboard-header">
        <div className="min-w-0">
          <p className="text-[12px] text-[var(--ink-500)] mb-0.5">
            <span className="font-medium text-[var(--ink-700)]">{t(greetingKey, { name: firstName })}</span>
            <span aria-hidden> · </span>
            <span>{dayLabel}</span>
          </p>
          <h1 className="font-serif text-[24px] font-semibold tracking-tight m-0">{t("portfolioTitle")}</h1>
          <p className="text-[13px] text-[var(--ink-600)] mt-0.5">
            <span data-testid="home-subtitle">{t("portfolioSubtitle", { count: buildingCount })}</span>
            <span aria-hidden className="mx-1.5 text-[var(--ink-300)]">|</span>
            <span className="text-[var(--gold-700)] font-semibold">{expiringStage?.capped ? tToday("expiringCapped", { count: expiringCount }) : t("expiringLeasesCount", { count: expiringCount })}</span>
            {summary.overdueAmount > 0 ? <span className="text-[var(--red-600)] font-semibold ms-1.5">· {t("overdueSuffix", { amount: formatCurrencyCompact(summary.overdueAmount) })}</span> : null}
          </p>
        </div>
        <div className="flex flex-wrap items-center gap-2">
          {tab === "brief" && refreshing && <Loader2 size={14} className="animate-spin text-[var(--ink-400)]" aria-hidden />}
          {/* The month moves the month's money (cards, tiles, chart); occupancy and overdue are as of today. */}
          {tab === "brief" && (
          <label className="relative flex items-center h-8 ps-3 pe-2 gap-1.5 text-[12.5px] font-medium border border-border rounded-[var(--radius)] bg-surface shadow-[var(--shadow-sm)] focus-within:ring-2 focus-within:ring-[var(--gold-500)]/30">
            <Calendar size={14} className="text-[var(--gold-600)]" aria-hidden />
            <span className="sr-only">{t("month")}</span>
            <select data-testid="home-month" value={month} onChange={(e) => setMonth(e.target.value)}
              className="bg-transparent pe-1 text-[12.5px] font-semibold text-foreground focus:outline-none cursor-pointer">
              {monthOptions(currentMonth).map((m) => <option key={m} value={m}>{monthLabel(m, locale)}</option>)}
            </select>
          </label>
          )}
          {canManageLeases && (
          <Link href="/dashboard/leases?new=1" data-testid="home-new-contract" className="flex items-center gap-1.5 h-8 px-3.5 text-[12.5px] font-semibold rounded-[var(--radius)] bg-[var(--ink-900)] text-white shadow-[var(--shadow-sm)]">
            <Plus size={13} /> {t("newLease")}
          </Link>
          )}
        </div>
      </div>

      <HomeTabsBar active={tab} onSelect={selectTab} />

      {tab === "leasing" && (
        <div role="tabpanel" id="home-panel-leasing" aria-labelledby="home-tab-leasing" className="flex flex-col gap-4">
          <LeasingTab canOpenProperty={canOpenProperty} />
          <NonRenewalCard data={nonRenewals} canOpenReport={canViewLeases} />
          <DailyActivitiesCard rows={activities} />
        </div>
      )}

      {tab === "cheques" && (
        <div role="tabpanel" id="home-panel-cheques" aria-labelledby="home-tab-cheques" className="flex flex-col gap-4">
          <ChequeReturnsTab canOpenProperty={canOpenProperty} canOpenCheques={canOpenCheques} />
        </div>
      )}

      {tab === "brief" && (
      <div role="tabpanel" id="home-panel-brief" aria-labelledby="home-tab-brief" className="flex flex-col gap-4">
      {canManageLeases && (
        <GettingStarted
          projects={summary.totalProperties}
          units={summary.totalUnits}
          hasContracts={pipeline ? pipeline.some(s => s.count > 0) : null}
        />
      )}

      {/* Client mock-up, 17 Dec 2026: the buildings first; the month's money and the tiles below. */}
      <BriefTab canOpenProperty={canOpenProperty} canOpenCheques={canOpenCheques} canOpenActivities />

      <div className="flex items-center gap-3 pt-2" data-testid="home-collections">
        <h2 className="font-serif text-[20px] font-semibold text-foreground m-0 shrink-0">{tTabs("collectionsTitle")}</h2>
        <span className="h-px flex-1 bg-border" aria-hidden />
      </div>

      <div className="grid grid-cols-1 sm:grid-cols-2 xl:grid-cols-4 gap-3" data-testid="home-kpis">
        <StatCard
          tone="ink"
          icon={Wallet}
          label={isCurrentMonth ? t("collectedAgainstDues") : t("collectedAgainstMonthDues", { month: monthName })}
          value={formatCurrencyCompact(tile.collected)}
          sub={collectedSub}
          note={collectedNote}
          delta={collectedDelta}
          deltaPos={(collectedChange ?? 0) >= 0}
          sparkData={collectedSpark.length ? collectedSpark : undefined}
        />
        <StatCard
          tone="teal"
          icon={Clock}
          label={isCurrentMonth ? t("pendingThisMonth") : t("pendingInMonth", { month: monthName })}
          value={formatCurrencyCompact(summary.pendingThisMonthAmount)}
          sub={isCurrentMonth ? t("dueThisMonthUnpaid") : t("dueInMonthUnpaid", { month: monthName })}
          sparkData={pendingSpark.length ? pendingSpark : undefined}
        />
        {/* Home › Unit Status lands on the buildings below; without them, here (/dashboard#unit-status). */}
        <div id={(properties && properties.length > 0) || propertiesFailed ? undefined : "unit-status"} className="scroll-mt-6" data-testid="kpi-unit-status">
          <StatCard
            tone="green"
            icon={Building2}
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
          >
            {/* Occupied, then reserved, on one track; what is left is vacant or under maintenance. */}
            <div className="flex h-2 w-full rounded-full overflow-hidden bg-[var(--ink-100)]" data-testid="kpi-unit-status-bar" aria-hidden>
              <span className="h-full bg-[var(--green-600)]" style={{ width: bar(summary.occupiedUnits) }} />
              <span className="h-full bg-[var(--gold-500)]" style={{ width: bar(reservedUnits) }} />
            </div>
          </StatCard>
        </div>
        <Link
          href="/dashboard/collections?tab=overdue"
          data-testid="kpi-overdue"
          aria-label={t("viewOverduePayments")}
          className="block rounded-[var(--radius-lg)] transition-all hover:shadow-[var(--shadow)] focus:outline-none focus:ring-2 focus:ring-[var(--gold-500)]/40 [&>div]:hover:border-[var(--amber-600)]"
        >
          <StatCard
            tone="amber"
            icon={AlertTriangle}
            label={t("overdue")}
            value={formatCurrencyCompact(summary.overdueAmount)}
            sub={t("requiresFollowUp")}
            note={overdueBuildings.length > 0 ? t("overdueAcross", { count: overdueBuildings.length }) : undefined}
          >
            {overdueBuildings.length > 0 ? (
              <div className="flex items-end gap-1 h-6" data-testid="kpi-overdue-bars" aria-hidden>
                {overdueBuildings.slice(0, 12).map((p) => (
                  <span key={p.id} title={propertyName(p, locale)} className="flex-1 max-w-4 rounded-sm bg-[var(--amber-600)]/70"
                    style={{ height: `${Math.max(12, (p.overdueAmount / overdueMax) * 100)}%` }} />
                ))}
              </div>
            ) : null}
          </StatCard>
        </Link>
      </div>

      {propertiesFailed && (
        <section id="unit-status" data-testid="portfolio-buildings" role="alert"
          className="scroll-mt-6 bg-surface border border-border rounded-[var(--radius-lg)] p-6 flex flex-col items-center gap-3 text-center">
          <p className="text-[13px] text-[var(--ink-500)] m-0" data-testid="portfolio-buildings-failed">{tPortfolio("buildingsLoadFailed")}</p>
          <button type="button" data-testid="portfolio-buildings-retry" onClick={() => setPropertiesReload((r) => r + 1)}
            className="inline-flex items-center gap-2 h-9 px-4 rounded-[var(--radius)] bg-[var(--ink-900)] text-white text-[12.5px] font-semibold hover:opacity-90 cursor-pointer">
            <RefreshCw size={13} aria-hidden /> {tPortfolio("retry")}
          </button>
        </section>
      )}

      {!propertiesFailed && properties && properties.length > 0 && (
        <PortfolioSection
          properties={properties}
          canOpenProperty={canOpenProperty}
          onRefresh={() => setReload((r) => r + 1)}
        />
      )}

      {/* Client mockup, 15 Dec 2026: under the buildings, vacancy; non-renewals and the day's contracts are on Leasing & renewals. */}
      <VacancyCard data={vacancy} />

      {/* The client's "keep all the performance stuff down below". */}
      <div className="flex items-center gap-3 pt-2" data-testid="home-performance">
        <h2 className="font-serif text-[20px] font-semibold text-foreground m-0 shrink-0">{t("performanceTitle")}</h2>
        <span className="h-px flex-1 bg-border" aria-hidden />
      </div>

      {pipeline && <ContractPipeline stages={pipeline} />}

      <TodayList role={role} pipeline={pipeline} />

      {/* Spec §6: one chart — collections against what fell due; occupancy is on Unit Status. */}
      <CollectionChart data={monthly} />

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
      )}
    </div>
  );
}
