/**
 * Query 页面 SQL 解析工具（复用共享 SQL 补全上下文解析模块）
 */

export {
    getCurrentStatement,
    parseSqlSourceTables,
    isSelectListContext,
    isExpressionClauseContext,
    type CurrentStatement,
    type SqlSourceTable,
} from '../../components/sql-editor/completion/sqlContextParser';
