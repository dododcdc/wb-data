import { useEffect, useRef } from 'react';
import { useNodesInitialized, useReactFlow } from '@xyflow/react';
import type { DagFitViewOptions } from './dagCanvasConfig';

export interface UseDagAutoFitOptions {
    layoutKey: string;
    fitTrigger?: number;
    fitViewOptions: DagFitViewOptions;
    animatedDuration?: number;
    onFit?: (duration: number) => void;
}

export function useDagAutoFit({
    layoutKey,
    fitTrigger = 0,
    fitViewOptions,
    animatedDuration = 200,
    onFit,
}: UseDagAutoFitOptions) {
    const reactFlow = useReactFlow();
    const nodesInitialized = useNodesInitialized();
    const hasInitialFitRef = useRef(false);
    const prevLayoutKeyRef = useRef<string | null>(null);
    const fitViewOptionsRef = useRef(fitViewOptions);
    fitViewOptionsRef.current = fitViewOptions;
    const onFitRef = useRef(onFit);
    onFitRef.current = onFit;

    const runFit = (duration: number) => {
        if (onFitRef.current) {
            onFitRef.current(duration);
            return;
        }
        void Promise.resolve(reactFlow.fitView?.({ ...fitViewOptionsRef.current, duration }));
    };

    useEffect(() => {
        if (!nodesInitialized) return;
        const layoutChanged = prevLayoutKeyRef.current !== layoutKey;
        if (!hasInitialFitRef.current || layoutChanged) {
            let raf2 = 0;
            const raf1 = window.requestAnimationFrame(() => {
                raf2 = window.requestAnimationFrame(() => {
                    hasInitialFitRef.current = true;
                    prevLayoutKeyRef.current = layoutKey;
                    runFit(0);
                });
            });
            return () => {
                window.cancelAnimationFrame(raf1);
                if (raf2) window.cancelAnimationFrame(raf2);
            };
        }
    // runFit intentionally reads latest options/callback via refs so inline literals never re-trigger initial fit.
    // eslint-disable-next-line react-hooks/exhaustive-deps
    }, [layoutKey, nodesInitialized, reactFlow]);

    useEffect(() => {
        if (fitTrigger === 0) return;
        runFit(animatedDuration);
    // eslint-disable-next-line react-hooks/exhaustive-deps
    }, [animatedDuration, fitTrigger, reactFlow]);
}
