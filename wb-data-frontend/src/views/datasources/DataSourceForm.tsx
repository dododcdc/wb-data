import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { useQuery } from '@tanstack/react-query';
import { useForm, type FieldError, type FieldPath } from 'react-hook-form';
import {
    Dialog,
    DialogContent,
    DialogDescription,
    DialogHeader,
    DialogTitle,
    DialogFooter,
} from '../../components/ui/dialog';
import { useDelayedBusy } from '../../hooks/useDelayedBusy';
import {
    PluginFieldDescriptor,
    createDataSource,
    getDataSourceById,
    getDataSourcePlugins,
    testExistingConnection,
    testNewConnection,
    updateDataSource,
} from '../../api/datasource';
import { Button } from '../../components/ui/button';
import { FormFeedbackBanner, FormFieldGroup } from '../../components/ui/form';
import { SimpleSelect } from '../../components/SimpleSelect';
import { OwnerSelect } from '../../components/owner/OwnerSelect';
import { useAuthStore } from '../../utils/auth';
import { getErrorMessage } from '../../utils/error';
import { DataSourceDetailSheet } from './DataSourceDetailSheet';
import {
    applyPluginDefaults,
    createEmptyFormValues,
    getFieldLayoutClass,
    getFieldPlaceholder,
    isPluginEditableField,
    MASKED_PASSWORD,
    normalizeConnectionParams,
    validateDataSourceValues,
    type DataSourceFormValues,
    type PluginEditableField,
} from './dataSourceFormSchema';
import './DataSourceForm.css';

interface DataSourceFormProps {
    open: boolean;
    onOpenChange: (details: { open: boolean }) => void;
    dataSourceId: number | null;
    groupId?: number;
    readOnly?: boolean;
    onSuccess: (details: DataSourceFormSuccessDetails) => void;
}

export interface DataSourceFormSuccessDetails {
    action: 'create' | 'edit';
    dataSourceId: number | null;
    payload: {
        name: string;
        type: string;
        description: string;
        ownerUserId?: number | null;
        owner: string;
        host: string;
        port?: number;
        databaseName: string;
        queryReadOnly: boolean;
    };
}

function toFieldErrorProp(error: FieldError | undefined): string | boolean | undefined {
    if (!error) return undefined;
    return error.message ? error.message : true;
}

interface PluginFieldInputProps {
    id: string;
    field: PluginFieldDescriptor;
    layoutClassName?: string;
    value: string;
    placeholder?: string;
    inputName?: string;
    disabled: boolean;
    error?: string | boolean;
    onChange: (value: string) => void;
}

function PluginFieldInput({
    id,
    field,
    layoutClassName,
    value,
    placeholder,
    inputName,
    disabled,
    error,
    onChange,
}: PluginFieldInputProps) {
    const isPassword = field.inputType === 'password';
    return (
        <FormFieldGroup
            htmlFor={id}
            label={field.label}
            required={field.required}
            className={layoutClassName}
            error={error}
        >
            <input
                id={id}
                type={isPassword ? 'password' : 'text'}
                name={inputName}
                autoComplete={isPassword || field.key === 'password' ? 'new-password' : 'off'}
                value={value}
                onChange={(event) => onChange(event.target.value)}
                placeholder={placeholder}
                disabled={disabled}
                readOnly={disabled}
            />
        </FormFieldGroup>
    );
}

export default function DataSourceForm({ open, onOpenChange, dataSourceId, groupId, readOnly = false, onSuccess }: DataSourceFormProps) {
    const isEdit = Boolean(dataSourceId);
    const isView = readOnly && isEdit;
    const currentUserId = useAuthStore((s) => s.userInfo?.id ?? null);
    const detailRequestIdRef = useRef(0);
    const [dialogEl, setDialogEl] = useState<HTMLDivElement | null>(null);

    const {
        watch,
        getValues,
        setValue,
        reset,
        setError,
        clearErrors,
        formState: { errors },
    } = useForm<DataSourceFormValues>({
        defaultValues: createEmptyFormValues(currentUserId),
    });

    const formData = watch();

    const [passwordDirty, setPasswordDirty] = useState(false);
    const [isLoadingDetails, setIsLoadingDetails] = useState(false);
    const [loadError, setLoadError] = useState('');

    const [testResult, setTestResult] = useState<'none' | 'success' | 'fail'>('none');
    const [testMessage, setTestMessage] = useState('');
    const [testing, setTesting] = useState(false);
    const [saving, setSaving] = useState(false);
    const [saveError, setSaveError] = useState('');

    const pluginQuery = useQuery({
        queryKey: ['dataSourcePlugins'],
        queryFn: getDataSourcePlugins,
        staleTime: 5 * 60 * 1000,
    });
    const { refetch: refetchPlugins } = pluginQuery;

    const pluginDescriptors = useMemo(() => pluginQuery.data ?? [], [pluginQuery.data]);
    const typeOptions = useMemo(
        () => pluginDescriptors.map((plugin) => ({ label: plugin.label, value: plugin.type })),
        [pluginDescriptors],
    );

    const effectiveType = formData.type || pluginDescriptors[0]?.type || '';

    const selectedPlugin = useMemo(
        () => pluginDescriptors.find((plugin) => plugin.type === effectiveType) ?? pluginDescriptors[0],
        [effectiveType, pluginDescriptors],
    );

    const supportsConnectionTest = selectedPlugin?.supportsConnectionTest ?? false;
    const connectionFields = selectedPlugin?.fields.filter((field) => field.section === 'connection') ?? [];
    const connectionParamFields = selectedPlugin?.fields.filter((field) => field.section === 'connectionParams') ?? [];
    const authenticationFields = selectedPlugin?.fields.filter((field) => field.section === 'authentication') ?? [];
    const pluginError = pluginQuery.error as Error | null;
    const testingIndicatorVisible = useDelayedBusy(testing, { delayMs: 0, minVisibleMs: 420 });

    const clearFeedback = useCallback(() => {
        setTestResult('none');
        setTestMessage('');
        setSaveError('');
    }, []);

    // Reset form when opened with no ID, or fetch data when opened with an ID
    useEffect(() => {
        if (!open) return;

        const requestId = ++detailRequestIdRef.current;
        refetchPlugins();
        clearErrors();
        clearFeedback();
        setLoadError('');
        setPasswordDirty(false);
        if (isEdit && dataSourceId) {
            setIsLoadingDetails(true);
            reset(createEmptyFormValues());

            getDataSourceById(dataSourceId, groupId)
                .then((res) => {
                    if (detailRequestIdRef.current !== requestId || !res) {
                        return;
                    }

                    reset({
                        name: res.name || '',
                        type: res.type || '',
                        description: res.description || '',
                        owner: res.owner || '',
                        ownerUserId: res.ownerUserId ?? null,
                        ownerName: res.ownerName || '',
                        ownerUsername: res.ownerUsername || '',
                        ownerStatus: res.ownerStatus ?? null,
                        host: res.host || '',
                        port: res.port ? String(res.port) : '',
                        databaseName: res.databaseName || '',
                        username: res.username || '',
                        password: readOnly ? '********' : '',
                        connectionParams: normalizeConnectionParams((res.connectionParams || {}) as Record<string, unknown>),
                        queryReadOnly: Boolean(res.queryReadOnly),
                    });
                })
                .catch((error) => {
                    if (detailRequestIdRef.current !== requestId) {
                        return;
                    }

                    setLoadError(getErrorMessage(error, '加载数据源详情失败，请稍后重试'));
                })
                .finally(() => {
                    if (detailRequestIdRef.current === requestId) {
                        setIsLoadingDetails(false);
                    }
                });
        } else {
            setIsLoadingDetails(false);
            reset(createEmptyFormValues(currentUserId));
        }
    }, [clearErrors, clearFeedback, currentUserId, dataSourceId, groupId, isEdit, open, readOnly, refetchPlugins, reset]);

    useEffect(() => {
        if (!open || pluginDescriptors.length === 0 || (isEdit && isLoadingDetails)) {
            return;
        }

        const currentValues = getValues();
        const activePlugin = pluginDescriptors.find((plugin) => plugin.type === currentValues.type);
        const nextValues = activePlugin
            ? applyPluginDefaults(currentValues, activePlugin)
            : isEdit && currentValues.type
                ? currentValues
                : applyPluginDefaults(
                    {
                        ...currentValues,
                        type: pluginDescriptors[0].type,
                    },
                    pluginDescriptors[0],
                );
        if (nextValues !== currentValues) {
            reset(nextValues);
        }
    }, [getValues, isEdit, isLoadingDetails, open, pluginDescriptors, reset]);

    useEffect(() => {
        if (!open || !effectiveType || formData.type === effectiveType) {
            return;
        }
        setValue('type', effectiveType);
    }, [effectiveType, formData.type, open, setValue]);

    const handleFieldChange = (field: 'name' | 'description' | PluginEditableField, value: string) => {
        clearFeedback();
        clearErrors(field);
        setValue(field, value, { shouldDirty: true });
    };

    const handlePluginFieldChange = (field: PluginEditableField, value: string) => {
        if (field === 'password') {
            setPasswordDirty(true);
        }
        handleFieldChange(field, value);
    };

    const handleConnectionParamFieldChange = (field: PluginFieldDescriptor, value: string) => {
        const path = `connectionParams.${field.key}` as FieldPath<DataSourceFormValues>;
        clearFeedback();
        clearErrors(path);
        setValue(path, value, { shouldDirty: true });
    };

    const handleTypeChange = (nextType: string) => {
        clearFeedback();
        clearErrors();
        const currentValues = getValues();
        const previousType = currentValues.type || effectiveType;
        const previousPlugin = pluginDescriptors.find((plugin) => plugin.type === previousType);
        const nextPlugin = pluginDescriptors.find((plugin) => plugin.type === nextType);

        const nextValues = applyPluginDefaults(
            {
                ...currentValues,
                type: nextType,
            },
            nextPlugin,
            previousPlugin,
        );
        reset(nextValues);
    };

    const validateForm = (mode: 'test' | 'save') => {
        clearErrors();
        const snapshot: DataSourceFormValues = {
            ...getValues(),
            type: effectiveType,
        };
        const result = validateDataSourceValues(snapshot, selectedPlugin, mode);
        if (!result.success) {
            for (const issue of result.error.issues) {
                const path = issue.path.join('.');
                if (path) {
                    setError(path as FieldPath<DataSourceFormValues>, {
                        type: 'manual',
                        message: issue.message,
                    });
                }
            }
            return false;
        }
        return Boolean(selectedPlugin);
    };

    const runExistingConnectionTest = async () => {
        if (!dataSourceId || groupId == null) {
            return;
        }

        setTesting(true);
        setTestResult('none');
        setTestMessage('正在验证连接配置，请稍等...');
        setSaveError('');
        try {
            const result = await testExistingConnection(dataSourceId, groupId);
            setTestResult(result.success ? 'success' : 'fail');
            setTestMessage(result.message || (result.success ? '连接成功' : '连接失败'));
        } catch (error) {
            setTestResult('fail');
            setTestMessage(getErrorMessage(error, '连接失败'));
        } finally {
            setTesting(false);
        }
    };

    const onTestConnection = async () => {
        if (!supportsConnectionTest || !selectedPlugin || isLoadingDetails) {
            return;
        }

        if (isView) {
            await runExistingConnectionTest();
            return;
        }

        // Edit keeps stored secrets unless the user explicitly changed the password field
        // (empty string OR browser autofill without a user edit should not hit test-new).
        if (isEdit && dataSourceId && !passwordDirty) {
            await runExistingConnectionTest();
            return;
        }

        if (!validateForm('test')) {
            return;
        }

        const currentValues = getValues();
        setTesting(true);
        setTestResult('none');
        setTestMessage('正在验证连接配置，请稍等...');
        setSaveError('');
        try {
            const requestPayload = {
                type: effectiveType,
                host: currentValues.host,
                port: currentValues.port ? parseInt(currentValues.port, 10) : undefined,
                databaseName: currentValues.databaseName,
                username: currentValues.username,
                password: currentValues.password,
                connectionParams: normalizeConnectionParams(currentValues.connectionParams),
            };
            const result = await testNewConnection(requestPayload, groupId!);
            setTestResult(result.success ? 'success' : 'fail');
            setTestMessage(result.message || (result.success ? '连接成功' : '连接失败'));
        } catch (error) {
            setTestResult('fail');
            setTestMessage(getErrorMessage(error, '连接失败'));
        } finally {
            setTesting(false);
        }
    };

    const onSave = async () => {
        if (isView || !selectedPlugin || isLoadingDetails) {
            return;
        }

        if (!validateForm('save')) {
            return;
        }

        const currentValues = getValues();
        setSaving(true);
        setSaveError('');
        try {
            const payload = {
                name: currentValues.name,
                type: effectiveType,
                description: currentValues.description,
                ownerUserId: currentValues.ownerUserId ?? undefined,
                host: currentValues.host,
                port: currentValues.port ? parseInt(currentValues.port, 10) : undefined,
                databaseName: currentValues.databaseName,
                username: currentValues.username,
                password: currentValues.password,
                connectionParams: normalizeConnectionParams(currentValues.connectionParams),
                queryReadOnly: Boolean(currentValues.queryReadOnly),
            };
            if (isEdit && dataSourceId) {
                await updateDataSource(dataSourceId, payload, groupId!);
                onSuccess({
                    action: 'edit',
                    dataSourceId,
                    payload: {
                        name: payload.name,
                        type: payload.type,
                        description: payload.description,
                        ownerUserId: payload.ownerUserId ?? null,
                        owner: currentValues.owner,
                        host: payload.host ?? '',
                        port: payload.port,
                        databaseName: payload.databaseName ?? '',
                        queryReadOnly: payload.queryReadOnly,
                    },
                });
            } else {
                await createDataSource(payload, groupId!);
                onSuccess({
                    action: 'create',
                    dataSourceId: null,
                    payload: {
                        name: payload.name,
                        type: payload.type,
                        description: payload.description,
                        ownerUserId: payload.ownerUserId ?? null,
                        owner: currentValues.owner,
                        host: payload.host ?? '',
                        port: payload.port,
                        databaseName: payload.databaseName ?? '',
                        queryReadOnly: payload.queryReadOnly,
                    },
                });
            }
        } catch (error) {
            console.error(error);
            setSaveError(getErrorMessage(error, '保存失败'));
        } finally {
            setSaving(false);
        }
    };

    const connectionParamErrors = (errors.connectionParams ?? {}) as Record<string, FieldError | undefined>;

    return (
        <Dialog open={open} onOpenChange={(nextOpen) => onOpenChange({ open: nextOpen })}>
            <DialogContent ref={setDialogEl} style={{ maxWidth: '960px' }}>
                <DialogHeader>
                    <DialogTitle>
                        {isView ? '数据源详情' : isEdit ? '编辑数据源' : '新建数据源'}
                    </DialogTitle>
                    <DialogDescription className="sr-only">
                        {isView
                            ? 'View read-only data source connection details.'
                            : 'Form to configure settings for a data source connection.'}
                    </DialogDescription>
                </DialogHeader>

                <div className="dialog-body form-content">
                    {isLoadingDetails ? (
                        <div className="form-loading-state" role="status">
                            <span className="sr-only">正在加载数据源信息</span>
                            <div className="form-loading-skeleton" aria-hidden="true">
                                {Array.from({ length: 4 }).map((_, index) => (
                                    <div className="form-loading-skeleton-field" key={index}>
                                        <span className="skeleton-line form-loading-skeleton-label" />
                                        <span className="skeleton-line form-loading-skeleton-input" />
                                    </div>
                                ))}
                            </div>
                        </div>
                    ) : isView ? (
                        <DataSourceDetailSheet
                            formData={formData}
                            selectedPlugin={selectedPlugin}
                            loadError={loadError}
                            pluginError={pluginError}
                        />
                    ) : (
                        <div className="form-main-layout">
                            <div className="form-side-panel">
                                <div className="side-panel-section">
                                    <h3 className="sub-section-title">标识与类型</h3>
                                    <FormFieldGroup
                                        htmlFor="ds-name"
                                        label="数据源名称"
                                        required
                                        error={toFieldErrorProp(errors.name)}
                                    >
                                        <input
                                            id="ds-name"
                                            type="text"
                                            value={formData.name}
                                            onChange={(e) => handleFieldChange('name', e.target.value)}
                                            placeholder="如：生产环境主库"
                                            disabled={isView}
                                            readOnly={isView}
                                        />
                                    </FormFieldGroup>

                                    <FormFieldGroup
                                        htmlFor="datasource-form-type-select"
                                        label="数据库类型"
                                        required
                                        error={toFieldErrorProp(errors.type)}
                                    >
                                        <SimpleSelect
                                            id="datasource-form-type-select"
                                            value={effectiveType}
                                            onChange={handleTypeChange}
                                            disabled={isView || pluginQuery.isLoading || typeOptions.length === 0}
                                            options={typeOptions}
                                            menuContainer={dialogEl}
                                        />
                                    </FormFieldGroup>

                                    {pluginError ? (
                                        <p className="config-section-tip">
                                            数据源插件加载失败：{pluginError.message}
                                        </p>
                                    ) : null}
                                    {loadError ? (
                                        <FormFeedbackBanner tone="error" message={loadError} />
                                    ) : null}

                                    <FormFieldGroup htmlFor="ds-owner" label="负责人">
                                        <OwnerSelect
                                            id="ds-owner"
                                            ariaLabel="负责人"
                                            groupId={groupId}
                                            value={formData.ownerUserId}
                                            onChange={(nextUserId) => {
                                                setValue('ownerUserId', nextUserId, { shouldDirty: true });
                                                setValue('ownerName', '');
                                                setValue('ownerUsername', '');
                                                setValue('ownerStatus', null);
                                            }}
                                            disabled={isView}
                                            menuContainer={dialogEl}
                                            fallbackLabel={formData.ownerName || formData.owner}
                                            fallbackUsername={formData.ownerUsername}
                                            fallbackStatus={formData.ownerStatus}
                                        />
                                    </FormFieldGroup>

                                    <FormFieldGroup htmlFor="ds-description" label="备注描述">
                                        <textarea
                                            id="ds-description"
                                            value={formData.description}
                                            onChange={(e) => handleFieldChange('description', e.target.value)}
                                            rows={3}
                                            disabled={isView}
                                            readOnly={isView}
                                        />
                                    </FormFieldGroup>

                                    <div className="datasource-readonly-toggle">
                                        <label htmlFor="ds-query-readonly" className="datasource-readonly-checkbox">
                                            <input
                                                id="ds-query-readonly"
                                                type="checkbox"
                                                checked={Boolean(formData.queryReadOnly)}
                                                onChange={(e) => {
                                                    clearFeedback();
                                                    setValue('queryReadOnly', e.target.checked, { shouldDirty: true });
                                                }}
                                                disabled={isView}
                                            />
                                            <span className="datasource-readonly-label">自助查询只读保护</span>
                                        </label>
                                        <p className="datasource-readonly-hint">
                                            开启后，自助查询仅允许只读语句（SELECT / SHOW / EXPLAIN 等），不影响离线开发任务写入。
                                        </p>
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
                                                <PluginFieldInput
                                                    key={fieldKey}
                                                    id={`ds-conn-${fieldKey}`}
                                                    field={field}
                                                    layoutClassName={getFieldLayoutClass(field)}
                                                    value={formData[fieldKey]}
                                                    placeholder={getFieldPlaceholder(field, isEdit, isView)}
                                                    disabled={isView}
                                                    error={toFieldErrorProp(errors[fieldKey])}
                                                    onChange={(val) => handlePluginFieldChange(fieldKey, val)}
                                                />
                                            );
                                        })}
                                        {connectionParamFields.map((field) => (
                                            <PluginFieldInput
                                                key={field.key}
                                                id={`ds-conn-param-${field.key}`}
                                                field={field}
                                                layoutClassName={getFieldLayoutClass(field)}
                                                value={String(formData.connectionParams[field.key] ?? '')}
                                                placeholder={field.placeholder ?? undefined}
                                                disabled={isView}
                                                error={toFieldErrorProp(connectionParamErrors[field.key])}
                                                onChange={(val) => handleConnectionParamFieldChange(field, val)}
                                            />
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

                                            if (fieldKey === 'password' && isEdit && !isView) {
                                                return (
                                                    <FormFieldGroup
                                                        key={fieldKey}
                                                        htmlFor="ds-auth-password"
                                                        label={field.label}
                                                        className={getFieldLayoutClass(field)}
                                                        error={toFieldErrorProp(errors[fieldKey])}
                                                    >
                                                        {passwordDirty ? (
                                                            <input
                                                                id="ds-auth-password"
                                                                type="password"
                                                                name="wb-data-ds-new-password"
                                                                autoComplete="new-password"
                                                                value={formData.password}
                                                                onChange={(event) => handlePluginFieldChange('password', event.target.value)}
                                                                onBlur={() => {
                                                                    if (!getValues('password').trim()) {
                                                                        setPasswordDirty(false);
                                                                    }
                                                                }}
                                                                autoFocus
                                                            />
                                                        ) : (
                                                            <button
                                                                type="button"
                                                                id="ds-auth-password"
                                                                className="datasource-password-mask"
                                                                aria-label="当前密码已保存，点击后可输入新密码"
                                                                onClick={() => {
                                                                    setPasswordDirty(true);
                                                                    handleFieldChange('password', '');
                                                                }}
                                                            >
                                                                <span aria-hidden="true">{MASKED_PASSWORD}</span>
                                                            </button>
                                                        )}
                                                    </FormFieldGroup>
                                                );
                                            }

                                            return (
                                                <PluginFieldInput
                                                    key={fieldKey}
                                                    id={`ds-auth-${fieldKey}`}
                                                    field={field}
                                                    layoutClassName={getFieldLayoutClass(field)}
                                                    value={formData[fieldKey]}
                                                    placeholder={getFieldPlaceholder(field, isEdit, isView)}
                                                    inputName={fieldKey === 'password' ? 'wb-data-ds-password' : undefined}
                                                    disabled={isView}
                                                    error={toFieldErrorProp(errors[fieldKey])}
                                                    onChange={(val) => handlePluginFieldChange(fieldKey, val)}
                                                />
                                            );
                                        })}
                                    </div>
                                </div>
                            </div>
                        </div>
                    )}
                </div>

                <DialogFooter className="console-form-footer" style={{ padding: '16px 24px' }}>
                    <div className="footer-left" style={{ display: 'flex', alignItems: 'center', gap: 12, flex: 1 }}>
                        <button
                            className="test-action-btn"
                            onClick={onTestConnection}
                            disabled={testing || isLoadingDetails || !supportsConnectionTest || !selectedPlugin}
                            type="button"
                        >
                            {testing || testingIndicatorVisible ? '正在测试...' : supportsConnectionTest ? '测试连接' : '测试连接（待支持）'}
                        </button>
                        {(testing || testingIndicatorVisible || testResult === 'success' || (testResult === 'fail' && testMessage)) ? (
                            <FormFeedbackBanner
                                tone={testing || testingIndicatorVisible ? 'info' : testResult === 'success' ? 'success' : 'error'}
                                loading={testing || testingIndicatorVisible}
                                message={testing || testingIndicatorVisible ? '正在验证连接配置，请稍等...' : testMessage}
                                role="status"
                                ariaLive="polite"
                                style={{ margin: 0 }}
                            />
                        ) : null}
                        {saveError ? (
                            <FormFeedbackBanner tone="error" message={saveError} style={{ margin: 0 }} />
                        ) : null}
                    </div>
                    <div className="footer-right" style={{ display: 'flex', gap: 12 }}>
                        <Button variant="outline" onClick={() => onOpenChange({ open: false })} disabled={saving}>
                            {isView ? '关闭' : '取消'}
                        </Button>
                        {!isView ? (
                            <Button variant="default" onClick={onSave} disabled={saving || isLoadingDetails || !selectedPlugin}>
                                {saving ? '保存中...' : '确认保存'}
                            </Button>
                        ) : null}
                    </div>
                </DialogFooter>
            </DialogContent>
        </Dialog>
    );
}
