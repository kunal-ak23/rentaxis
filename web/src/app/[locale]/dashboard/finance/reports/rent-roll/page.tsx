"use client";

import SummaryReportPage from "@/components/reports/SummaryReportPage";

/** Reports › Rent Roll: one row per occupied unit on a day, with tenant, contract, rent and deposit (14 Dec 2026). */
export default function RentRollPage() {
    return <SummaryReportPage report="rent-roll" />;
}
