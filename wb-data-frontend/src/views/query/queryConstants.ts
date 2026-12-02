import { DATASOURCE_SELECTOR_PAGE_SIZE } from '@/constants/datasource';

/**
 * Query 页面常量
 */

// ==================== 分页和限制 ====================

export const DS_PAGE_SIZE = DATASOURCE_SELECTOR_PAGE_SIZE;
export const TABLE_PAGE_SIZE = 200;
export const RESULT_PAGE_SIZE_OPTIONS = [50, 100, 200, 500] as const;
export const DEFAULT_RESULT_PAGE_SIZE = 100;
export const RESULT_PAGE_SIZE_STORAGE_KEY = 'wb_query_result_page_size';

// ==================== 执行配置 ====================

export const QUERY_EXECUTION_TIMEOUT_MS = 65_000;
export const EXPORT_DOWNLOAD_TIMEOUT_MS = 120_000;
export const EXPORT_TASK_POLL_INTERVAL_MS = 2_000;
export const EXPORT_MAX_ROWS = 100_000;
export const PINNED_RESULT_LIMIT = 5;

// ==================== SQL 关键字 ====================

export {
    FALLBACK_SQL_KEYWORDS,
    SQL_ALIAS_RESERVED_WORDS,
} from '../../components/sql-editor/completion/sqlCompletionConstants';

// ==================== 平台检测 ====================

export const isMac = typeof navigator !== 'undefined' && /Mac|iPod|iPhone|iPad/.test(navigator.platform);
