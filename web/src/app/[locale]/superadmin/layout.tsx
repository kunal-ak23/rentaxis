import AuthenticatedLayout from "@/components/layout/AuthenticatedLayout";
import { serverIdleMs } from "@/lib/session/idle";

export const dynamic = "force-dynamic";

export default function SuperAdminLayout({
    children,
}: {
    children: React.ReactNode;
}) {
    return (
        <AuthenticatedLayout idleMs={serverIdleMs()}>
            {children}
        </AuthenticatedLayout>
    );
}
