/**
 * 任务（Flow）名称校验规则。
 *
 * 任务名称同时是仓库目录名与调度标识，因此必须是「字母或数字开头，
 * 后续仅允许字母、数字、点、下划线与短横线」的 ASCII 名称。
 */
export const FLOW_NAME_MAX_LENGTH = 100;

export const FLOW_NAME_PATTERN = /^[a-zA-Z0-9][a-zA-Z0-9._-]*$/;

export const FLOW_NAME_INVALID_MESSAGE = '任务名称需以字母或数字开头，仅包含字母、数字、点、下划线和短横线';

export const FLOW_NAME_TOO_LONG_MESSAGE = `任务名称长度不能超过 ${FLOW_NAME_MAX_LENGTH} 个字符`;

export const FLOW_NAME_HELPER_TEXT = '将作为仓库目录与调度标识，支持字母、数字、点、下划线、短横线';

export const FLOW_RENAME_NOTICE_TEXT = '重命名会同时更新仓库目录与调度标识；已开启调度的任务需在推送并同步后才会在线上按新标识运行。';

/**
 * 校验任务名称，返回错误文案；合法时返回 null。
 */
export function validateFlowName(rawName: string): string | null {
    const name = rawName.trim();
    if (name.length > FLOW_NAME_MAX_LENGTH) {
        return FLOW_NAME_TOO_LONG_MESSAGE;
    }
    if (!FLOW_NAME_PATTERN.test(name)) {
        return FLOW_NAME_INVALID_MESSAGE;
    }
    return null;
}
