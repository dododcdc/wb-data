import { TriangleAlert } from 'lucide-react';
import type { OperationsExecutionDetail } from '../../api/operations';

const PARAMETER_SOURCE_LABEL: Record<string, { label: string; tone: string }> = {
    MANUAL_OVERRIDE: { label: '手动覆盖', tone: 'warning' },
    SYSTEM_TIME: { label: '系统时间', tone: 'info' },
    EXPLICIT_INPUT: { label: '外部传入', tone: 'info' },
    RERUN: { label: '重跑沿用', tone: 'neutral' },
    CONSTANT: { label: '固定值', tone: 'neutral' },
};

interface OperationsInstanceParametersTabProps {
    detail: OperationsExecutionDetail;
    rawInputsEntries: [string, string][];
}

export function OperationsInstanceParametersTab({
    detail,
    rawInputsEntries,
}: OperationsInstanceParametersTabProps) {
    return (
        <section className="operations-execution-params" role="tabpanel" aria-label="运行参数">
            {detail.parameterSnapshotChanged === true ? (
                <div className="operations-execution-params__notice" role="alert">
                    <TriangleAlert size={15} className="mt-0.5 shrink-0" />
                    <span>原执行之后任务的参数定义已更新，下方展示本次执行时的实际解析值。</span>
                </div>
            ) : null}

            {detail.parameterResolutionStatus === 'NONE' ? (
                <div className="operations-execution-params__empty">本次执行未配置参数。</div>
            ) : detail.parameterResolutionStatus === 'PENDING' ? (
                <div className="operations-execution-params__empty">参数尚未解析完成，任务启动后将自动更新。</div>
            ) : detail.parameterResolutionStatus === 'UNAVAILABLE' ? (
                <>
                    <div className="operations-execution-params__notice" role="alert">
                        <TriangleAlert size={15} className="mt-0.5 shrink-0" />
                        <span>原执行的参数快照不可用，无法还原完整解析来源；以下为原始输入参数。</span>
                    </div>
                    {rawInputsEntries.length > 0 ? (
                        <div className="operations-execution-params__table-wrap">
                            <table className="operations-params-table">
                                <thead>
                                    <tr>
                                        <th>参数名</th>
                                        <th>原始输入值</th>
                                    </tr>
                                </thead>
                                <tbody>
                                    {rawInputsEntries.map(([key, value]) => (
                                        <tr key={key}>
                                            <td><code>{key}</code></td>
                                            <td><code>{value}</code></td>
                                        </tr>
                                    ))}
                                </tbody>
                            </table>
                        </div>
                    ) : (
                        <div className="operations-execution-params__empty">无原始输入参数。</div>
                    )}
                </>
            ) : detail.parameters.length === 0 ? (
                <div className="operations-execution-params__empty">本次执行未配置参数。</div>
            ) : (
                <div className="operations-execution-params__table-wrap">
                    <table className="operations-params-table">
                        <thead>
                            <tr>
                                <th>参数名</th>
                                <th>类型</th>
                                <th>实际解析值</th>
                                <th>来源</th>
                            </tr>
                        </thead>
                        <tbody>
                            {detail.parameters.map((param) => {
                                const sourceMeta = PARAMETER_SOURCE_LABEL[param.source] ?? {
                                    label: param.source,
                                    tone: 'neutral',
                                };
                                const displayValue = param.value === null
                                    ? '—'
                                    : param.value === ''
                                        ? '""'
                                        : param.value;
                                return (
                                    <tr key={param.key}>
                                        <td><code>{param.key}</code></td>
                                        <td><code>{param.dataType}</code></td>
                                        <td><code>{displayValue}</code></td>
                                        <td>
                                            <span className={`operations-param-source operations-param-source--${sourceMeta.tone}`}>
                                                {sourceMeta.label}
                                            </span>
                                        </td>
                                    </tr>
                                );
                            })}
                        </tbody>
                    </table>
                </div>
            )}
        </section>
    );
}
