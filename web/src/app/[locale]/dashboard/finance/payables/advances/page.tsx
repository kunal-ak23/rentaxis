"use client";

import SummaryReportPage from "@/components/reports/SummaryReportPage";

/** Accounting › Accounts Payable › Advance Paid Report: every vendor's payments not yet allocated to an invoice. */
export default function AdvancesPaidPage() {
    return <SummaryReportPage report="advances-paid" />;
}
