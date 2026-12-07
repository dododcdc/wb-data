import type { ReactNode } from 'react';
import { getTaskStatusIcon, isRunningStatus } from '../../components/execution/executionPresentation';
import { getInstanceStateLabel, getInstanceStateTone } from './instancePresentation';

export interface InstanceTrailEntry {
    group: number;
    branch: string;
    flowId: string;
    period: string;
}

export function InstanceStatusPill({
    state,
    label,
}: {
    state: string | null | undefined;
    label?: string;
}) {
    const tone = getInstanceStateTone(state);
    const Icon = getTaskStatusIcon(state);
    const spinning = isRunningStatus(state) || state === 'WAITING_UPSTREAM';
    return (
        <span className={`operations-execution-status operations-execution-status--${tone}`}>
            <Icon size={14} className={spinning ? 'operations-execution-spin' : undefined} />
            {label ?? getInstanceStateLabel(state)}
        </span>
    );
}

export function DetailMetric({
    label,
    value,
    emphasized = false,
}: {
    label: string;
    value: ReactNode;
    emphasized?: boolean;
}) {
    return (
        <div className="operations-execution-metric">
            <span className="operations-execution-metric__label">{label}</span>
            <strong className={`operations-execution-metric__value${emphasized ? ' is-emphasized' : ''}`}>
                {value}
            </strong>
        </div>
    );
}
