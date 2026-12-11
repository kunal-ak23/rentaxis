"use client";

import SummaryReportPage from "@/components/reports/SummaryReportPage";

/** Reports › Lease Dump: every contract ever created, one row each, in any status (the accountant's 9 Dec 2026 request). */
export default function LeaseDumpPage() {
    return <SummaryReportPage report="lease-dump" />;
}
