import { Link, Outlet, NavLink, useLocation, useNavigate } from 'react-router-dom';
import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { useQueryClient } from '@tanstack/react-query';
import { isAxiosError } from 'axios';
import type { LucideIcon } from 'lucide-react';
import { Activity, Braces, ChevronDown, Database, FolderOpen, Globe, Home, KeyRound, Layers, LogOut, ScrollText, Search, Settings, Shield, Table2, Users } from 'lucide-react';
import { useAuthStore } from '../../utils/auth';
import { logout } from '../../api/auth';
import { selectAuthGroup } from '../../hooks/useAuthContext';
import { getDataSourcePage } from '../../api/datasource';
import { TopProgressBar } from '../../components/loading/TopProgressBar';
import { buildDataSourcePageQueryKey, DATASOURCE_LIST_DEFAULT_PAGE_SIZE as DEFAULT_PAGE_SIZE } from '@/constants/datasource';
import {
    Select,
    SelectContent,
    SelectItem,
    SelectTrigger,
    SelectValue,
} from '../../components/ui/select';
import {
    loadDashboardModule,
    loadDataSourceListModule,
    loadGroupListModule,
    loadGroupSettingsModule,
    loadOfflineWorkbenchModule,
    loadOperationsCenterModule,
    loadDataCatalogPageModule,
    loadParameterGroupPageModule,
    loadQueryModule,
    loadUserListModule,
    loadSystemEnvironmentPageModule,
    loadSystemParameterGroupPageModule,
    loadSystemAuditLogPageModule,
} from '../../router/routeModules';
import { useDelayedBusy } from '../../hooks/useDelayedBusy';
import { useOperationFeedback } from '../../hooks/useOperationFeedback';
import { OperationFeedback } from '../../components/OperationFeedback';
import { loadSqlEditorModule } from '../../components/sql-editor/sqlEditorModule';
import { BrandLogo } from '../../components/BrandLogo';
import { ChangePasswordDialog } from '../../components/ChangePasswordDialog';
import './Layout.css';
import { TooltipProvider } from '../../components/ui/tooltip';

interface NavItem {
    kind: 'link';
    path: string;
    label: string;
    icon: LucideIcon;
    end?: boolean;
}

interface NavDropdownItem {
    kind: 'dropdown';
    id: string;
    label: string;
    icon: LucideIcon;
    children: { path: string; label: string; icon: LucideIcon }[];
}

type NavigationItem = NavItem | NavDropdownItem;

export default function Layout() {
    const userInfo = useAuthStore((s) => s.userInfo);
    const currentGroup = useAuthStore((s) => s.currentGroup);
    const accessibleGroups = useAuthStore((s) => s.accessibleGroups);
    const permissions = useAuthStore((s) => s.permissions);
    const systemAdmin = useAuthStore((s) => s.systemAdmin);
    const queryClient = useQueryClient();
    const location = useLocation();
    const clearAuth = useAuthStore((s) => s.clearAuth);
    const switchingGroup = useAuthStore((s) => s.switchingGroup);
    const [loggingOut, setLoggingOut] = useState(false);
    const logoutPendingRef = useRef(false);
    const { showFeedback, showError } = useOperationFeedback();

    const navItems = useMemo(() => {
        const hasPermission = (perm: string) => systemAdmin || permissions.includes(perm);

        const items: NavigationItem[] = [
            { kind: 'link', path: '/', label: '首页', icon: Home, end: true },
        ];

        if (hasPermission('datasource.read')) {
            items.push({ kind: 'link', path: '/datasources', label: '数据源管理', icon: Database });
        }

        if (hasPermission('query.use')) {
            items.push({ kind: 'link', path: '/query', label: '自助查询', icon: Search });
        }

        if (hasPermission('offline.read')) {
            items.push({ kind: 'link', path: '/offline', label: '离线开发', icon: Layers });
            items.push({ kind: 'link', path: '/operations', label: '运维中心', icon: Activity });
            items.push({ kind: 'link', path: '/catalog', label: '数据资产', icon: Table2 });
        }

        if (hasPermission('parameter.read')) {
            items.push({ kind: 'link', path: '/parameters', label: '参数组', icon: Braces });
        }

        if (hasPermission('member.read')) {
            items.push({ kind: 'link', path: '/group-settings', label: '项目组设置', icon: Settings });
        }

        if (systemAdmin) {
            items.push({
                kind: 'dropdown',
                id: 'system-admin',
                label: '系统管理',
                icon: Shield,
                children: [
                    { path: '/users', label: '用户管理', icon: Users },
                    { path: '/groups', label: '项目组管理', icon: FolderOpen },
                    { path: '/system/environments', label: '环境管理', icon: Globe },
                    { path: '/system/parameters', label: '公共参数组', icon: Braces },
                    { path: '/system/audit-logs', label: '安全审计', icon: ScrollText },
                ],
            });
        }

        return items;
    }, [permissions, systemAdmin]);

    const [openDropdown, setOpenDropdown] = useState<string | null>(null);
    const dropdownRef = useRef<HTMLDivElement>(null);
    const userMenuRef = useRef<HTMLDivElement>(null);
    const [userMenuOpen, setUserMenuOpen] = useState(false);
    const [changePasswordOpen, setChangePasswordOpen] = useState(false);
    const mustChangePassword = Boolean(userInfo?.mustChangePassword);
    const navigate = useNavigate();

    const handleGroupChange = useCallback(async (groupId: number) => {
        if (useAuthStore.getState().switchingGroup) return;
        try {
            await selectAuthGroup(queryClient, groupId);
        } catch (error) {
            showError(error, '切换项目组失败');
        }
    }, [queryClient, showError]);

    const handleLogout = async () => {
        if (logoutPendingRef.current) return;
        logoutPendingRef.current = true;
        setLoggingOut(true);
        setUserMenuOpen(false);
        try {
            await logout();
            clearAuth();
            queryClient.clear();
            navigate('/login', { replace: true, state: null });
        } catch (error) {
            // 401 is handled by the shared request interceptor (clear auth and redirect).
            if (isAxiosError(error) && error.response?.status === 401) return;
            showFeedback({
                tone: 'error',
                title: '退出失败',
                detail: '请稍后重试',
            });
        } finally {
            logoutPendingRef.current = false;
            setLoggingOut(false);
        }
    };
    const isFullBleedPage = location.pathname.startsWith('/query') || location.pathname.startsWith('/offline');
    const isListViewportPage =
        location.pathname === '/datasources'
        || location.pathname === '/operations'
        || location.pathname === '/catalog'
        || location.pathname === '/parameters'
        || location.pathname === '/users'
        || location.pathname === '/groups'
        || location.pathname === '/group-settings'
        || location.pathname === '/system/audit-logs';
    const [routeIntent, setRouteIntent] = useState<string | null>(null);

    const routeBusy = Boolean(routeIntent && routeIntent !== location.pathname);
    const showRouteProgress = useDelayedBusy(routeBusy, { delayMs: 110, minVisibleMs: 260 });
    const routeProgressSettling = Boolean(routeIntent && routeIntent === location.pathname && showRouteProgress);

    useEffect(() => {
        if (!routeIntent || routeIntent !== location.pathname) return;

        const clearTimer = window.setTimeout(() => {
            setRouteIntent(null);
        }, showRouteProgress ? 220 : 0);

        return () => window.clearTimeout(clearTimer);
    }, [location.pathname, routeIntent, showRouteProgress]);

    useEffect(() => {
        if (!openDropdown) return;
        const handleClickOutside = (e: MouseEvent) => {
            if (dropdownRef.current && !dropdownRef.current.contains(e.target as Node)) {
                setOpenDropdown(null);
            }
        };
        document.addEventListener('mousedown', handleClickOutside);
        return () => document.removeEventListener('mousedown', handleClickOutside);
    }, [openDropdown]);

    useEffect(() => {
        if (!userMenuOpen) return;
        const handleClickOutside = (e: MouseEvent) => {
            if (userMenuRef.current && !userMenuRef.current.contains(e.target as Node)) {
                setUserMenuOpen(false);
            }
        };
        document.addEventListener('mousedown', handleClickOutside);
        return () => document.removeEventListener('mousedown', handleClickOutside);
    }, [userMenuOpen]);

    useEffect(() => {
        setOpenDropdown(null);
    }, [location.pathname]);

    const warmRoute = useMemo(() => {
        const prefetchModule = (loader: () => Promise<unknown>) => {
            try {
                void Promise.resolve(loader()).catch(() => {
                    // Ignore speculative prefetch failures; actual navigation handles module load errors.
                });
            } catch {
                // Ignore synchronous loader errors during speculative prefetching.
            }
        };

        return (path: string) => {
            if (path === '/') {
                prefetchModule(loadDashboardModule);
                return;
            }

            if (path === '/datasources') {
                prefetchModule(loadDataSourceListModule);
                if (currentGroup?.id == null) {
                    return;
                }
                void queryClient.prefetchQuery({
                    queryKey: buildDataSourcePageQueryKey({
                        currentPage: 1,
                        pageSize: DEFAULT_PAGE_SIZE,
                        keyword: '',
                        groupId: currentGroup.id,
                    }),
                    queryFn: () => getDataSourcePage({
                        page: 1,
                        size: DEFAULT_PAGE_SIZE,
                        groupId: currentGroup.id,
                    }),
                });
                return;
            }

            if (path === '/query') {
                prefetchModule(loadQueryModule);
                prefetchModule(loadSqlEditorModule);
                return;
            }

            if (path === '/offline') {
                prefetchModule(loadOfflineWorkbenchModule);
                return;
            }

            if (path === '/operations') {
                prefetchModule(loadOperationsCenterModule);
                return;
            }

            if (path === '/catalog') {
                prefetchModule(loadDataCatalogPageModule);
                return;
            }

            if (path === '/parameters') {
                prefetchModule(loadParameterGroupPageModule);
                return;
            }

            if (path === '/group-settings') {
                prefetchModule(loadGroupSettingsModule);
                return;
            }

            if (path === '/users') {
                prefetchModule(loadUserListModule);
                return;
            }

            if (path === '/groups') {
                prefetchModule(loadGroupListModule);
                return;
            }

            if (path === '/system/environments') {
                prefetchModule(loadSystemEnvironmentPageModule);
                return;
            }

            if (path === '/system/parameters') {
                prefetchModule(loadSystemParameterGroupPageModule);
                return;
            }

            if (path === '/system/audit-logs') {
                prefetchModule(loadSystemAuditLogPageModule);
            }
        };
    }, [currentGroup?.id, queryClient]);

    const warmDropdownChildren = useCallback((item: NavDropdownItem) => {
        for (const child of item.children) {
            warmRoute(child.path);
        }
    }, [warmRoute]);

    useEffect(() => {
        warmRoute('/query');
    }, [warmRoute]);

    const bindNavIntent = (path: string) => ({
        onClick: () => {
            if (path === location.pathname) return;
            warmRoute(path);
            setRouteIntent(path);
        },
        onFocus: () => {
            if (path === location.pathname) return;
            warmRoute(path);
        },
        onMouseEnter: () => {
            if (path === location.pathname) return;
            warmRoute(path);
        },
    });

    const handleDropdownKeyDown = (e: React.KeyboardEvent, item: NavDropdownItem) => {
        const isOpen = openDropdown === item.id;

        if (e.key === 'Enter' || e.key === ' ') {
            e.preventDefault();
            if (isOpen) {
                setOpenDropdown(null);
            } else {
                setOpenDropdown(item.id);
                warmDropdownChildren(item);
            }
            return;
        }

        if (e.key === 'Escape' && isOpen) {
            e.preventDefault();
            setOpenDropdown(null);
            return;
        }

        if (isOpen && (e.key === 'ArrowDown' || e.key === 'ArrowUp')) {
            e.preventDefault();
            const panel = dropdownRef.current?.querySelector('.nav-dropdown-panel');
            if (!panel) return;
            const items = Array.from(panel.querySelectorAll<HTMLElement>('.nav-dropdown-item'));
            if (items.length === 0) return;
            const focused = document.activeElement as HTMLElement;
            const idx = items.indexOf(focused);
            if (e.key === 'ArrowDown') {
                items[idx < items.length - 1 ? idx + 1 : 0].focus();
            } else {
                items[idx > 0 ? idx - 1 : items.length - 1].focus();
            }
        }
    };

    const handleDropdownItemKeyDown = (e: React.KeyboardEvent, path: string) => {
        if (e.key === 'Enter' || e.key === ' ') {
            e.preventDefault();
            warmRoute(path);
            setRouteIntent(path);
            navigate(path);
            setOpenDropdown(null);
            return;
        }

        if (e.key === 'Escape') {
            e.preventDefault();
            setOpenDropdown(null);
            return;
        }

        if (e.key === 'ArrowDown' || e.key === 'ArrowUp') {
            e.preventDefault();
            const panel = dropdownRef.current?.querySelector('.nav-dropdown-panel');
            if (!panel) return;
            const items = Array.from(panel.querySelectorAll<HTMLElement>('.nav-dropdown-item'));
            const idx = items.indexOf(e.currentTarget as HTMLElement);
            if (e.key === 'ArrowDown') {
                items[idx < items.length - 1 ? idx + 1 : 0].focus();
            } else {
                items[idx > 0 ? idx - 1 : items.length - 1].focus();
            }
        }

        if (e.key === 'Tab') {
            setOpenDropdown(null);
        }
    };

    const isDropdownChildActive = (item: NavDropdownItem) =>
        item.children.some((child) => location.pathname === child.path || location.pathname.startsWith(child.path + '/'));

    return (
        <TooltipProvider delayDuration={400} disableHoverableContent>
        <div className="layout-container">
            <header className="global-navbar">
                <TopProgressBar visible={showRouteProgress} settling={routeProgressSettling} />
                <div className="navbar-left">
                    <Link
                        to="/"
                        className="brand-link"
                        aria-label="WB Data 首页"
                        {...bindNavIntent('/')}
                    >
                        <BrandLogo size="md" />
                    </Link>
                    <span className="navbar-brand-divider" aria-hidden="true" />
                    <nav className="nav-menu">
                        {navItems.map((item) =>
                            item.kind === 'link' ? (
                                <NavLink
                                    key={item.path}
                                    to={item.path}
                                    className={({ isActive }) => `nav-item ${isActive ? 'active' : ''}`.trim()}
                                    end={item.end}
                                    {...bindNavIntent(item.path)}
                                >
                                    <item.icon size={18} className="nav-item-icon" />
                                    <span>{item.label}</span>
                                </NavLink>
                            ) : (
                                <div
                                    key={item.id}
                                    className={`nav-dropdown-wrapper${openDropdown === item.id ? ' open' : ''}`}
                                    ref={dropdownRef}
                                    onMouseEnter={() => {
                                        setOpenDropdown(item.id);
                                        warmDropdownChildren(item);
                                    }}
                                    onMouseLeave={() => setOpenDropdown(null)}
                                >
                                    <button
                                        type="button"
                                        className={`nav-item nav-dropdown-trigger${openDropdown === item.id ? ' open' : ''}${isDropdownChildActive(item) ? ' active' : ''}`}
                                        onClick={() => {
                                            if (openDropdown === item.id) {
                                                setOpenDropdown(null);
                                            } else {
                                                setOpenDropdown(item.id);
                                                warmDropdownChildren(item);
                                            }
                                        }}
                                        onFocus={() => warmDropdownChildren(item)}
                                        onKeyDown={(e) => handleDropdownKeyDown(e, item)}
                                        aria-expanded={openDropdown === item.id}
                                        aria-haspopup="true"
                                    >
                                        <item.icon size={18} className="nav-item-icon" />
                                        <span>{item.label}</span>
                                        <ChevronDown size={14} className={`nav-dropdown-chevron${openDropdown === item.id ? ' open' : ''}`} />
                                    </button>
                                    <div className={`nav-dropdown-panel${openDropdown === item.id ? ' open' : ''}`} role="menu">
                                        <div className="nav-dropdown-panel-inner">
                                            {item.children.map((child) => {
                                                const isChildActive = location.pathname === child.path || location.pathname.startsWith(child.path + '/');
                                                return (
                                                    <button
                                                        key={child.path}
                                                        type="button"
                                                        role="menuitem"
                                                        className={`nav-dropdown-item${isChildActive ? ' active' : ''}`}
                                                        tabIndex={openDropdown === item.id ? 0 : -1}
                                                        onClick={() => {
                                                            warmRoute(child.path);
                                                            setRouteIntent(child.path);
                                                            navigate(child.path);
                                                            setOpenDropdown(null);
                                                        }}
                                                        onKeyDown={(e) => handleDropdownItemKeyDown(e, child.path)}
                                                    >
                                                        <child.icon size={16} className="nav-item-icon" />
                                                        <span>{child.label}</span>
                                                    </button>
                                                );
                                            })}
                                        </div>
                                    </div>
                                </div>
                            ),
                        )}
                    </nav>
                </div>
                <div className="navbar-right">
                    {currentGroup && (
                        <div className="workspace-context">
                            {accessibleGroups.length > 1 ? (
                                <Select
                                    value={currentGroup.id}
                                    onValueChange={(val: number | null) => { if (val != null) handleGroupChange(val); }}
                                    disabled={switchingGroup}
                                    items={accessibleGroups.map((g) => ({ value: g.id, label: g.name }))}
                                >
                                    <SelectTrigger
                                        size="sm"
                                        className="group-switcher-trigger workspace-context-project"
                                    >
                                        <FolderOpen className="size-3.5 text-muted-foreground" />
                                        <SelectValue />
                                    </SelectTrigger>
                                    <SelectContent align="end">
                                        {accessibleGroups.map((g) => (
                                            <SelectItem key={g.id} value={g.id}>
                                                {g.name}
                                            </SelectItem>
                                        ))}
                                    </SelectContent>
                                </Select>
                            ) : (
                                <div className="group-switcher-static workspace-context-project-static">
                                    <FolderOpen size={14} className="text-muted-foreground" />
                                    <span>{currentGroup.name}</span>
                                </div>
                            )}
                        </div>
                    )}
                    <div className="user-menu-wrapper" ref={userMenuRef}>
                        <button
                            className="user-menu-trigger"
                            onClick={() => setUserMenuOpen((v) => !v)}
                            aria-expanded={userMenuOpen}
                            aria-haspopup="true"
                            aria-label={userMenuOpen ? '关闭账户菜单' : '打开账户菜单'}
                        >
                            <span className="user-avatar">{userInfo?.displayName?.charAt(0).toUpperCase() || '?'}</span>
                            <span className="user-name">{userInfo?.displayName || userInfo?.username || '未知用户'}</span>
                            <ChevronDown size={14} className={`user-menu-chevron${userMenuOpen ? ' open' : ''}`} />
                        </button>
                        <div className={`user-menu-dropdown${userMenuOpen ? ' open' : ''}`} role="menu">
                            <div className="user-menu-dropdown-inner">
                                <div className="user-menu-header">
                                    <span className="user-avatar-lg">{userInfo?.displayName?.charAt(0).toUpperCase() || '?'}</span>
                                    <div className="user-menu-info">
                                        <div className="user-menu-name-row">
                                            <span className="user-menu-name">{userInfo?.displayName || userInfo?.username || '未知用户'}</span>
                                            <span className={`user-menu-role-badge ${systemAdmin ? 'is-admin' : 'is-user'}`}>
                                                {systemAdmin ? '系统管理员' : currentGroup?.role === 'GROUP_ADMIN' ? '组管理员' : '开发者'}
                                            </span>
                                        </div>
                                        {userInfo?.username ? (
                                            <span className="user-menu-username">@{userInfo.username}</span>
                                        ) : null}
                                    </div>
                                </div>
                                <div className="user-menu-divider" />
                                <button
                                    type="button"
                                    className="user-menu-item"
                                    role="menuitem"
                                    onClick={() => {
                                        setUserMenuOpen(false);
                                        setChangePasswordOpen(true);
                                    }}
                                >
                                    <KeyRound size={15} />
                                    <span>修改密码</span>
                                </button>
                                <button
                                    type="button"
                                    className="user-menu-item"
                                    role="menuitem"
                                    disabled={loggingOut}
                                    onClick={handleLogout}
                                >
                                    <LogOut size={15} />
                                    <span>退出登录</span>
                                </button>
                            </div>
                        </div>
                    </div>
                </div>
            </header>
            <OperationFeedback />
            <ChangePasswordDialog
                open={mustChangePassword || changePasswordOpen}
                forced={mustChangePassword}
                onLogout={() => { void handleLogout(); }}
                onOpenChange={setChangePasswordOpen}
            />
            <main className="main-content">
                <div className={`content-area ${isFullBleedPage ? 'full-bleed' : isListViewportPage ? 'list-viewport' : ''}`.trim()}>
                    {mustChangePassword ? (
                        <div className="flex h-full min-h-[320px] items-center justify-center text-sm text-muted-foreground">
                            请先完成密码修改以继续使用系统。
                        </div>
                    ) : (
                        <Outlet />
                    )}
                </div>
            </main>
        </div>
        </TooltipProvider>
    );
}
