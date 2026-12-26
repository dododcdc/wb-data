import { ArrowRightLeft, ShieldCheck, TerminalSquare } from 'lucide-react';

import type { OfflineFlowNodeKind } from '../../api/offline';
import {
    ClickHouseMarkIcon,
    HiveMarkIcon,
    MysqlDolphinIcon,
    PostgresElephantIcon,
} from '../DataSourceTypeIcon';
import { getOfflineNodeKindLabel } from './offlineNodeKinds';

interface NodeKindIconProps {
    kind: OfflineFlowNodeKind;
    size?: number;
    decorative?: boolean;
}

export function NodeKindIcon({ kind, size = 16, decorative = false }: NodeKindIconProps) {
    const label = getOfflineNodeKindLabel(kind);

    switch (kind) {
        case 'MYSQL':
        case 'SQL':
            return <MysqlDolphinIcon size={size} decorative={decorative} />;
        case 'POSTGRESQL':
            return <PostgresElephantIcon size={size} decorative={decorative} />;
        case 'CLICKHOUSE':
            return <ClickHouseMarkIcon size={size} decorative={decorative} />;
        case 'HIVE_SQL':
            return (
                <HiveMarkIcon
                    size={size}
                    decorative={decorative}
                    title="HiveSQL"
                    className="offline-node-kind-image"
                />
            );
        case 'SHELL':
            return <TerminalSquare size={size} aria-hidden="true" />;
        case 'TRANSFER':
            return <ArrowRightLeft size={size} aria-hidden="true" />;
        case 'DATA_QUALITY':
            return <ShieldCheck size={size} aria-hidden="true" />;
        default:
            return <span className="sr-only">{label}</span>;
    }
}
