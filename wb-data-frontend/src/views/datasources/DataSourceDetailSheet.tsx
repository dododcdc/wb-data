import type { DataSourcePluginDescriptor } from '../../api/datasource';
import { OwnerCell } from '../../components/owner/OwnerCell';
import { FormFeedbackBanner } from '../../components/ui/form';
import {
    formatPlainValue,
    getFieldLayoutClass,
    isPluginEditableField,
    isSecretConnectionParam,
    MASKED_PASSWORD,
    type DataSourceFormValues,
} from './dataSourceFormSchema';

function DetailValue({
    value,
    multiline = false,
    masked = false,
}: {
    value?: unknown;
    multiline?: boolean;
    masked?: boolean;
}) {
    if (masked) {
        return (
            <div className="datasource-detail-value datasource-detail-password">
                {MASKED_PASSWORD}
            </div>
        );
    }

    const text = formatPlainValue(value);
    if (!text) {
        return <div className="datasource-detail-value datasource-detail-empty">—</div>;
    }

    return (
        <div className={`datasource-detail-value${multiline ? ' is-multiline' : ''}`}>
            {text}
        </div>
    );
}

function detailFieldGroupClass(layoutClass: string | undefined) {
    return layoutClass ? `form-input-group ${layoutClass}` : 'form-input-group';
}

export function DataSourceDetailSheet({
    formData,
    selectedPlugin,
    loadError,
    pluginError,
}: {
    formData: DataSourceFormValues;
    selectedPlugin?: DataSourcePluginDescriptor;
    loadError: string;
    pluginError: Error | null;
}) {
    const connectionFields = selectedPlugin?.fields.filter((field) => field.section === 'connection') ?? [];
    const connectionParamFields = selectedPlugin?.fields.filter((field) => field.section === 'connectionParams') ?? [];
    const authenticationFields = selectedPlugin?.fields.filter((field) => field.section === 'authentication') ?? [];

    return (
        <div className="form-main-layout">
            <div className="form-side-panel">
                <div className="side-panel-section">
                    <h3 className="sub-section-title">标识与类型</h3>
                    <div className="form-input-group">
                        <label>数据源名称</label>
                        <DetailValue value={formData.name} />
                    </div>
                    <div className="form-input-group">
                        <label>数据库类型</label>
                        <div className="datasource-detail-value">
                            {formData.type ? (
                                <span className={`type-badge ${formData.type.toLowerCase()}`}>{formData.type}</span>
                            ) : (
                                <span className="datasource-detail-empty">—</span>
                            )}
                        </div>
                    </div>
                    {pluginError ? (
                        <p className="config-section-tip">
                            数据源插件加载失败：{pluginError.message}
                        </p>
                    ) : null}
                    {loadError ? (
                        <FormFeedbackBanner tone="error" message={loadError} />
                    ) : null}
                    <div className="form-input-group">
                        <label>负责人</label>
                        {(formData.ownerName || formData.ownerUsername || formData.owner) ? (
                            <div className="datasource-detail-value">
                                <OwnerCell
                                    name={formData.ownerName}
                                    username={formData.ownerUsername}
                                    status={formData.ownerStatus}
                                    fallback={formData.owner}
                                />
                            </div>
                        ) : (
                            <DetailValue value="" />
                        )}
                    </div>
                    <div className="form-input-group">
                        <label>备注描述</label>
                        <DetailValue value={formData.description} multiline />
                    </div>
                    <div className="form-input-group">
                        <label>自助查询保护</label>
                        <DetailValue value={formData.queryReadOnly ? '仅允许只读查询（离线任务写入不受影响）' : '允许读写'} />
                    </div>
                </div>
            </div>

            <div className="form-main-panel">
                <div className="config-section">
                    <h3 className="sub-section-title">连接配置</h3>
                    {selectedPlugin?.helperText ? (
                        <p className="config-section-tip">{selectedPlugin.helperText}</p>
                    ) : null}
                    <div className="field-grid">
                        {connectionFields.map((field) => {
                            if (!isPluginEditableField(field.key)) {
                                return null;
                            }

                            const fieldKey = field.key;

                            return (
                                <div key={fieldKey} className={detailFieldGroupClass(getFieldLayoutClass(field))}>
                                    <label>{field.label}</label>
                                    <DetailValue
                                        value={formData[fieldKey]}
                                        masked={field.inputType === 'password' || fieldKey === 'password'}
                                    />
                                </div>
                            );
                        })}
                        {connectionParamFields.map((field) => (
                            <div key={field.key} className={detailFieldGroupClass(getFieldLayoutClass(field))}>
                                <label>{field.label}</label>
                                <DetailValue
                                    value={formData.connectionParams[field.key]}
                                    masked={isSecretConnectionParam(field.key, field)}
                                />
                            </div>
                        ))}
                    </div>
                </div>

                <div className="panel-divider" />

                <div className="config-section">
                    <h3 className="sub-section-title">身份核验</h3>
                    <div className="field-grid">
                        {authenticationFields.map((field) => {
                            if (!isPluginEditableField(field.key)) {
                                return null;
                            }

                            const fieldKey = field.key;

                            return (
                                <div key={fieldKey} className={detailFieldGroupClass(getFieldLayoutClass(field))}>
                                    <label>{field.label}</label>
                                    <DetailValue
                                        value={formData[fieldKey]}
                                        masked={field.inputType === 'password' || fieldKey === 'password'}
                                    />
                                </div>
                            );
                        })}
                    </div>
                </div>
            </div>
        </div>
    );
}
