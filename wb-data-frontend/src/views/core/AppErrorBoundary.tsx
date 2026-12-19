import { Component, type ErrorInfo, type ReactNode } from 'react';
import { Home, RefreshCw } from 'lucide-react';
import { isDynamicImportPreloadError, recoverFromVitePreloadError } from '../../utils/vitePreloadRecovery';
import './RouteState.css';

interface AppErrorBoundaryProps {
    children: ReactNode;
}

interface AppErrorBoundaryState {
    hasError: boolean;
    message: string;
}

export default class AppErrorBoundary extends Component<AppErrorBoundaryProps, AppErrorBoundaryState> {
    state: AppErrorBoundaryState = {
        hasError: false,
        message: '',
    };

    static getDerivedStateFromError(error: Error): AppErrorBoundaryState {
        return {
            hasError: true,
            message: error?.message || '应用在渲染过程中遇到了未预期的错误，请刷新后重试。',
        };
    }

    componentDidCatch(error: Error, errorInfo: ErrorInfo) {
        if (isDynamicImportPreloadError(error.message || '') && recoverFromVitePreloadError()) {
            return;
        }
        console.error('Unhandled application error:', error, errorInfo);
    }

    private handleGoHome = () => {
        window.location.assign('/');
    };

    render() {
        if (!this.state.hasError) {
            return this.props.children;
        }

        return (
            <div className="route-error-screen">
                <section className="route-state-card route-state-card-error animate-enter">
                    <div className="route-state-code">500</div>
                    <div className="route-state-copy">
                        <span className="route-state-kicker">Application Error</span>
                        <h1>发生了运行时错误</h1>
                        <p>{this.state.message}</p>
                    </div>
                    <div className="route-state-actions">
                        <button
                            className="route-state-secondary"
                            onClick={() => window.location.reload()}
                            type="button"
                        >
                            <RefreshCw size={16} />
                            刷新页面
                        </button>
                        <button
                            className="route-state-primary"
                            onClick={this.handleGoHome}
                            type="button"
                        >
                            <Home size={16} />
                            返回首页
                        </button>
                    </div>
                </section>
            </div>
        );
    }
}
