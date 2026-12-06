"use client";

import SummaryReportPage from "@/components/reports/SummaryReportPage";

/** Accounting › Accounts Receivable › Cheque Bounce Report: the cheques returned in a period and what replaced them. */
export default function ChequeBouncesPage() {
    return <SummaryReportPage report="cheque-bounces" />;
}
