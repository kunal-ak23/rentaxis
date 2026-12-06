"use client";

import SummaryReportPage from "@/components/reports/SummaryReportPage";

/** Accounting › Accounts Receivable › Tenant Outstanding: one row per tenant, ledger balance, uncleared PDCs and net due on a day. */
export default function TenantOutstandingPage() {
    return <SummaryReportPage report="tenant-outstanding" />;
}
