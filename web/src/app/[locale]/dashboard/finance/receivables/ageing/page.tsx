"use client";

import SummaryReportPage from "@/components/reports/SummaryReportPage";

/** Accounting › Accounts Receivable › Ageing Report - AR: each tenant's net due by contract, Current to 90+ days. */
export default function ArAgeingPage() {
    return <SummaryReportPage report="ar-ageing" />;
}
