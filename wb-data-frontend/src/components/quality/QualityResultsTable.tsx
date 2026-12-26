import { useState } from 'react';
import { ChevronDown, ChevronRight } from 'lucide-react';

import type { QualityCheckRunResponse } from '../../api/quality';
import { StatusPill } from '../ui/list/StatusPill';
import './QualityResultsTable.css';

export function QualityResultsTable({ run }: { run: QualityCheckRunResponse }) {
    const [expandedSql, setExpandedSql] = useState<Record<string, boolean>>({});
    return (
        <div className="ops-dq-results-wrap">
            <table className="ops-dq-results-table">
                <thead>
                    <tr>
                        <th>规则</th>
                        <th>级别</th>
                        <th>实际值</th>
                        <th>期望条件</th>
                        <th>结果</th>
                        <th>耗时</th>
                    </tr>
                </thead>
                <tbody>
                    {run.results.map((r) => {
                        const badge = r.status === 'PASSED'
                            ? { label: '通过', tone: 'success' as const }
                            : r.status === 'WARNED'
                                ? { label: '弱规则告警', tone: 'warning' as const }
                                : r.status === 'BLOCKED'
                                    ? { label: '强规则阻断', tone: 'danger' as const }
                                    : { label: '执行异常', tone: 'danger' as const };
                        const openSql = Boolean(expandedSql[r.ruleId]);
                        return (
                            <tr key={r.ruleId}>
                                <td>
                                    <div className="ops-dq-rule-name">{r.ruleName}</div>
                                    {r.errorMessage ? <div className="ops-dq-rule-err">{r.errorMessage}</div> : null}
                                    {r.executedSql ? (
                                        <button
                                            type="button"
                                            className="ops-dq-sql-btn"
                                            onClick={() => setExpandedSql((prev) => ({ ...prev, [r.ruleId]: !prev[r.ruleId] }))}
                                        >
                                            {openSql ? <ChevronDown size={11} /> : <ChevronRight size={11} />}
                                            {openSql ? '收起 SQL' : '查看 SQL'}
                                        </button>
                                    ) : null}
                                    {openSql && r.executedSql ? (
                                        <pre className="ops-dq-sql-box">{r.executedSql}</pre>
                                    ) : null}
                                </td>
                                <td>
                                    <span className={`ops-dq-sev-pill is-${String(r.severity).toLowerCase()}`}>
                                        {r.severity === 'BLOCK' ? '强规则' : '弱规则'}
                                    </span>
                                </td>
                                <td className="ops-dq-mono">
                                    {r.actualValue == null ? '—' : `${r.actualValue}${r.ruleType === 'NULL_RATE' ? '%' : ''}`}
                                </td>
                                <td className="ops-dq-mono">{r.expectedText || '—'}</td>
                                <td>
                                    <StatusPill tone={badge.tone}>{badge.label}</StatusPill>
                                </td>
                                <td className="ops-dq-mono">{r.durationMs} ms</td>
                            </tr>
                        );
                    })}
                </tbody>
            </table>
        </div>
    );
}
