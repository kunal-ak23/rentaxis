"use client";

import { useTranslations } from "next-intl";
import { ExportMenu } from "@/components/reports/ExportMenu";

/** `GET /finance/vouchers/{id}/pdf?lang=` through the Next.js proxy: the printed payment voucher (BPV only). */
export function voucherPdfUrl(id: string, lang: "en" | "ar"): string {
    return `/api/proxy/v1/finance/vouchers/${encodeURIComponent(id)}/pdf?lang=${lang}`;
}

/**
 * "Print voucher": the payment voucher as a PDF in English or Arabic, with the invoices it settles
 * (`GET /finance/vouchers/{id}/pdf`). Saved through the report export menu, so a refusal arrives as a
 * message under the button rather than a raw error page. Payment vouchers only.
 */
export default function VoucherPrintMenu({ voucherId, voucherNumber, testId = "print-voucher" }: {
    voucherId: string;
    voucherNumber?: string | null;
    testId?: string;
}) {
    const t = useTranslations("Vouchers");
    const name = `payment-voucher-${(voucherNumber ?? "draft").replace(/[^A-Za-z0-9-]/g, "-")}`;
    return (
        <ExportMenu
            label={t("printVoucher")}
            testId={testId}
            options={[
                { id: "pdfEn", url: voucherPdfUrl(voucherId, "en"), fallbackName: `${name}-en.pdf` },
                { id: "pdfAr", url: voucherPdfUrl(voucherId, "ar"), fallbackName: `${name}-ar.pdf` },
            ]}
        />
    );
}
