"use client";

import SummaryReportPage from "@/components/reports/SummaryReportPage";
import { RevenueTieOutPanel } from "@/components/reports/RevenueTieOutPanel";

/**
 * Accounting › General Ledger › Revenue recognition reconciliation: per contract, the rent recognised
 * before, in and to the end of a period and what is still deferred, against the per-day rule, with the
 * two tie-outs to the general ledger above the table.
 */
export default function RevenueRecognitionReconciliationPage() {
    return (
        <SummaryReportPage
            report="revenue-recognition"
            summary={(applied, run) => <RevenueTieOutPanel query={applied} run={run} />}
        />
    );
}
