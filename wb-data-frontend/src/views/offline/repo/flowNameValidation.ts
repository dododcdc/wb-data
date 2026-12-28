/**
 * 任务名称校验规则。
 *
 * 任务名称同时是仓库目录名与调度标识，因此必须是「字母或数字开头，
 * 后续仅允许字母、数字、点、下划线与短横线」的 ASCII 名称。
 * 校验按原始输入判定，不做任何裁剪：首尾空格同样视为非法字符。
 */
export const FLOW_NAME_MAX_LENGTH = 100;

export const FLOW_NAME_PATTERN = /^[a-zA-Z0-9][a-zA-Z0-9._-]*$/;

export const FLOW_NAME_INVALID_MESSAGE = '任务名称需以字母或数字开头，仅包含字母、数字、点、下划线和短横线';

export const FLOW_NAME_TOO_LONG_MESSAGE = `任务名称长度不能超过 ${FLOW_NAME_MAX_LENGTH} 个字符`;

export const FLOW_NAME_CONSECUTIVE_DOT_MESSAGE = '任务名称不能包含连续的点（..）';

export const FLOW_NAME_HELPER_TEXT = '将作为仓库目录与调度标识，支持字母、数字、点、下划线、短横线';

export const FLOW_RENAME_NOTICE_TEXT = '重命名会同时更新仓库目录与调度标识；已开启调度的任务需在推送并同步后才会在线上按新标识运行。';

const FLOW_ROOT_SEGMENT = '_flows';

/**
 * 校验任务名称，返回错误文案；合法时返回 null。
 */
export function validateFlowName(rawName: string): string | null {
    if (rawName.length > FLOW_NAME_MAX_LENGTH) {
        return FLOW_NAME_TOO_LONG_MESSAGE;
    }
    if (rawName.includes('..')) {
        return FLOW_NAME_CONSECUTIVE_DOT_MESSAGE;
    }
    if (!FLOW_NAME_PATTERN.test(rawName)) {
        return FLOW_NAME_INVALID_MESSAGE;
    }
    return null;
}

/**
 * 把仓库根路径转换成根目录之下的相对路径。
 *
 * 只剥离完整的根目录段 `_flows`（其后必须是斜杠边界或路径结束），
 * 因此 `_flows_backup/T` 这样的同名前缀目录不会被误截断。
 */
/**
 * 入站边界只剥一次开头的完整 `_flows` 根段；内部 `newFlowParentPath` 始终保存相对 `_flows/` 的路径。
 */
export function toFlowRelativeParent(repoOrRelPath: string): string {
    const hasRootSegment = repoOrRelPath === FLOW_ROOT_SEGMENT
        || repoOrRelPath.startsWith(`${FLOW_ROOT_SEGMENT}/`);
    const relativePath = hasRootSegment ? repoOrRelPath.slice(FLOW_ROOT_SEGMENT.length) : repoOrRelPath;
    return relativePath.replace(/^\/+/, '').replace(/\/+$/, '');
}

/**
 * 用内部相对父目录拼接任务文档路径（仅整理斜杠，绝不二次剥 `_flows` 段）。
 */
export function buildNewFlowDocumentPath(relParentPath: string, name: string): string {
    const rel = relParentPath.replace(/^\/+/, '').replace(/\/+$/, '');
    return rel ? `${FLOW_ROOT_SEGMENT}/${rel}/${name}/flow.yaml` : `${FLOW_ROOT_SEGMENT}/${name}/flow.yaml`;
}
