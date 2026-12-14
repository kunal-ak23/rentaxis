"use client";

import SummaryReportPage from "@/components/reports/SummaryReportPage";

/**
 * Accounting › Accounts Payable › Supplier Ledger: one supplier's payable account over a period, brought forward,
 * every entry with its voucher and the supplier's invoice or payment reference, running and closing balance.
 */
export default function SupplierLedgerPage() {
    return <SummaryReportPage report="supplier-ledger" />;
}
