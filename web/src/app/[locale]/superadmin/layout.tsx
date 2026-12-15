import AuthenticatedLayout from "@/components/layout/AuthenticatedLayout";
import IdleTimeout from "@/components/layout/IdleTimeout";
import { serverIdleMs } from "@/lib/session/idle";

export const dynamic = "force-dynamic";

export default function SuperAdminLayout({
    children,
}: {
    children: React.ReactNode;
}) {
    return (
        <AuthenticatedLayout>
            <IdleTimeout idleMs={serverIdleMs()} />
            {children}
        </AuthenticatedLayout>
    );
}
