import { useMemo } from 'react';
import GlassTorus from '@/components/ascii/pieces/glass-torus';

interface LoginAsciiBackdropProps {
    paused: boolean;
}

function canRenderAsciiStage(): boolean {
    if (typeof window === 'undefined' || typeof document === 'undefined') return false;
    if (
        typeof window.matchMedia !== 'function' ||
        typeof ResizeObserver === 'undefined' ||
        typeof IntersectionObserver === 'undefined' ||
        !('fonts' in document)
    ) {
        return false;
    }
    try {
        const probe = document.createElement('canvas');
        return Boolean(probe.getContext('2d'));
    } catch {
        return false;
    }
}

export function LoginAsciiBackdrop({ paused }: LoginAsciiBackdropProps) {
    const supported = useMemo(() => canRenderAsciiStage(), []);

    if (!supported) {
        return null;
    }

    return (
        <div className="login-backdrop" aria-hidden="true">
            <GlassTorus
                className="login-backdrop-stage"
                spin={0.65}
                glow={1.25}
                safeArea={{ x: 0, y: 20, w: 34, h: 60 }}
                transparent
                controls={false}
                paused={paused}
                ariaLabel=""
            />
        </div>
    );
}
