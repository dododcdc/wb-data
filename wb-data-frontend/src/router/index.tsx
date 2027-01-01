/* eslint-disable react-refresh/only-export-components */
import { lazy } from 'react';
import { createBrowserRouter, Outlet } from 'react-router-dom';
import { useAuthStore } from '../utils/auth';
import DashboardSkeleton from '../views/dashboard/DashboardSkeleton';
import DataSourceListSkeleton from '../views/datasources/DataSourceListSkeleton';
import Layout from '../views/layout/Layout';
import QuerySkeleton from '../views/query/QuerySkeleton';
import RouteErrorPage from '../views/core/RouteErrorPage';
import { AuthGuard, withRouteSuspense } from './AuthGuard';
import {
    loadDashboardModule,
    loadDataSourceListModule,
    loadExecutionDetailPageModule,
    loadLoginModule,
    loadSsoCallbackModule,
    loadNoGroupStateModule,
    loadNotFoundModule,
    loadOfflineWorkbenchModule,
    loadOperationsCenterModule,
    loadOperationsInstancePageModule,
    loadDataCatalogPageModule,
    loadParameterGroupPageModule,
    loadQueryModule,
    loadUnauthorizedModule,
    loadUserListModule,
    loadGroupListModule,
    loadSystemEnvironmentPageModule,
    loadSystemParameterGroupPageModule,
    loadSystemAuthProviderPageModule,
    loadSystemAuditLogPageModule,
    loadGroupSettingsModule,
} from './routeModules';

const Login = lazy(loadLoginModule);
const SsoCallback = lazy(loadSsoCallbackModule);
const Dashboard = lazy(loadDashboardModule);
const DataSourceList = lazy(loadDataSourceListModule);
const OfflineWorkbench = lazy(loadOfflineWorkbenchModule);
const ExecutionDetailPage = lazy(loadExecutionDetailPageModule);
const OperationsCenter = lazy(loadOperationsCenterModule);
const OperationsInstancePage = lazy(loadOperationsInstancePageModule);
const DataCatalogPage = lazy(loadDataCatalogPageModule);
const ParameterGroupPage = lazy(loadParameterGroupPageModule);
const Query = lazy(loadQueryModule);
const UserList = lazy(loadUserListModule);
const GroupList = lazy(loadGroupListModule);
const SystemEnvironmentPage = lazy(loadSystemEnvironmentPageModule);
const SystemParameterGroupPage = lazy(loadSystemParameterGroupPageModule);
const SystemAuthProviderPage = lazy(loadSystemAuthProviderPageModule);
const SystemAuditLogPage = lazy(loadSystemAuditLogPageModule);
const GroupSettings = lazy(loadGroupSettingsModule);
const NotFound = lazy(loadNotFoundModule);
const NoGroupState = lazy(loadNoGroupStateModule);
const Unauthorized = lazy(loadUnauthorizedModule);

/**
 * Requires a current project group to be set.
 * systemAdmin bypasses — they can access the app even without group membership.
 * Users with no group see the NoGroupState page.
 */
function RequireGroup() {
    const currentGroup = useAuthStore((s) => s.currentGroup);
    const systemAdmin = useAuthStore((s) => s.systemAdmin);

    if (!currentGroup && !systemAdmin) {
        return withRouteSuspense(<NoGroupState />);
    }

    return <Outlet />;
}

/**
 * Requires specific permissions to render children.
 * systemAdmin always passes.
 * Users without the required permission see the Unauthorized page.
 */
function RequirePermission({ required }: { required: string }) {
    const permissions = useAuthStore((s) => s.permissions);
    const systemAdmin = useAuthStore((s) => s.systemAdmin);

    if (!systemAdmin && !permissions.includes(required)) {
        return withRouteSuspense(<Unauthorized />);
    }

    return <Outlet />;
}

/**
 * Requires SYSTEM_ADMIN role to render children.
 * Non-admin users see the Unauthorized page.
 */
function RequireSystemAdmin() {
    const systemAdmin = useAuthStore((s) => s.systemAdmin);

    if (!systemAdmin) {
        return withRouteSuspense(<Unauthorized />);
    }

    return <Outlet />;
}

const router = createBrowserRouter([
    {
        path: '/login',
        element: withRouteSuspense(<Login />),
        errorElement: <RouteErrorPage />,
    },
    {
        path: '/login/sso/callback',
        element: withRouteSuspense(<SsoCallback />),
        errorElement: <RouteErrorPage />,
    },
    {
        path: '/login/sso/callback/:providerId',
        element: withRouteSuspense(<SsoCallback />),
        errorElement: <RouteErrorPage />,
    },
    {
        path: '/',
        element: <AuthGuard />,
        errorElement: <RouteErrorPage />,
        children: [
            {
                element: <Layout />,
                children: [
                    {
                        index: true,
                        element: withRouteSuspense(<Dashboard />, <DashboardSkeleton />),
                    },
                    {
                        element: <RequireGroup />,
                        children: [
                            {
                                path: 'datasources',
                                element: <RequirePermission required="datasource.read" />,
                                children: [
                                    {
                                        index: true,
                                        element: withRouteSuspense(<DataSourceList />, <DataSourceListSkeleton />),
                                    },
                                ],
                            },
                            {
                                path: 'query',
                                element: <RequirePermission required="query.use" />,
                                children: [
                                    {
                                        index: true,
                                        element: withRouteSuspense(<Query />, <QuerySkeleton />),
                                    },
                                ],
                            },
                            {
                                path: 'offline',
                                element: <RequirePermission required="offline.read" />,
                                children: [
                                    {
                                        index: true,
                                        element: withRouteSuspense(<OfflineWorkbench />),
                                    },
                                ],
                            },
                            {
                                path: 'operations',
                                element: <RequirePermission required="offline.read" />,
                                children: [
                                    {
                                        index: true,
                                        element: withRouteSuspense(<OperationsCenter />),
                                    },
                                ],
                            },
                            {
                                path: 'catalog',
                                element: <RequirePermission required="offline.read" />,
                                children: [
                                    {
                                        index: true,
                                        element: withRouteSuspense(<DataCatalogPage />),
                                    },
                                ],
                            },
                            {
                                path: 'parameters',
                                element: <RequirePermission required="parameter.read" />,
                                children: [
                                    {
                                        index: true,
                                        element: withRouteSuspense(<ParameterGroupPage />),
                                    },
                                ],
                            },
                            {
                                path: 'group-settings',
                                element: <RequirePermission required="member.read" />,
                                children: [
                                    {
                                        index: true,
                                        element: withRouteSuspense(<GroupSettings />),
                                    },
                                ],
                            },
                        ],
                    },
                    {
                        path: 'users',
                        element: <RequireSystemAdmin />,
                        children: [
                            {
                                index: true,
                                element: withRouteSuspense(<UserList />),
                            },
                        ],
                    },
                    {
                        path: 'groups',
                        element: <RequireSystemAdmin />,
                        children: [
                            {
                                index: true,
                                element: withRouteSuspense(<GroupList />),
                            },
                        ],
                    },
                    {
                        path: 'system/environments',
                        element: <RequireSystemAdmin />,
                        children: [
                            {
                                index: true,
                                element: withRouteSuspense(<SystemEnvironmentPage />),
                            },
                        ],
                    },
                    {
                        path: 'system/parameters',
                        element: <RequireSystemAdmin />,
                        children: [
                            {
                                index: true,
                                element: withRouteSuspense(<SystemParameterGroupPage />),
                            },
                        ],
                    },
                    {
                        path: 'system/auth-providers',
                        element: <RequireSystemAdmin />,
                        children: [
                            {
                                index: true,
                                element: withRouteSuspense(<SystemAuthProviderPage />),
                            },
                        ],
                    },
                    {
                        path: 'system/audit-logs',
                        element: <RequireSystemAdmin />,
                        children: [
                            {
                                index: true,
                                element: withRouteSuspense(<SystemAuditLogPage />),
                            },
                        ],
                    },
                    {
                        path: '*',
                        element: withRouteSuspense(<NotFound />),
                    },
                ],
            },
            {
                element: <RequireGroup />,
                children: [
                    {
                        path: 'offline/executions/:executionId',
                        element: <RequirePermission required="offline.read" />,
                        children: [
                            {
                                index: true,
                                element: withRouteSuspense(<ExecutionDetailPage />),
                            },
                        ],
                    },
                    {
                        path: 'operations/instances',
                        element: <RequirePermission required="offline.read" />,
                        children: [
                            {
                                index: true,
                                element: withRouteSuspense(<OperationsInstancePage />),
                            },
                        ],
                    },
                    {
                        path: 'operations/executions/:executionId',
                        element: <RequirePermission required="offline.read" />,
                        children: [
                            {
                                index: true,
                                element: withRouteSuspense(<OperationsInstancePage />),
                            },
                        ],
                    },
                ],
            },
        ],
    },
]);

export default router;
