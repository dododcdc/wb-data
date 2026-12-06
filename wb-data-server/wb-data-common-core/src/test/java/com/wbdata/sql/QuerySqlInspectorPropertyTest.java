package com.wbdata.sql;

import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.Combinators;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class QuerySqlInspectorPropertyTest {

    private static final List<String> CORE_DIALECTS = List.of("MYSQL", "POSTGRESQL", "CLICKHOUSE");
    private static final List<String> ALL_DIALECTS = List.of("MYSQL", "POSTGRESQL", "CLICKHOUSE", "HIVE");

    @Property(tries = 250)
    void inspectNeverThrowsOnArbitraryUnicodeInputs(
            @ForAll String rawSql,
            @ForAll("allDialects") String dialect) {
        QuerySqlInspector.Inspection inspection = QuerySqlInspector.inspect(rawSql, dialect);
        assertThat(inspection).isNotNull();
        assertThat(inspection.executableSql()).isNotNull();
        if (!inspection.singleStatement()) {
            assertThat(inspection.executableSql()).isEmpty();
        }
    }

    @Property(tries = 250)
    void validatorAndInspectorAgreeAcrossCoreDialects(
            @ForAll String rawSql,
            @ForAll("coreDialects") String dialect) {
        boolean inspectorSingle = QuerySqlInspector.inspect(rawSql, dialect).singleStatement();
        boolean validatorSingle = SqlStatementValidator.isSingleStatement(rawSql, dialect);
        assertThat(validatorSingle).isEqualTo(inspectorSingle);
    }

    @Property(tries = 200)
    void trailingSemicolonStrippingIsIdempotentAndOpaqueToLiteralsAndComments(
            @ForAll("readOnlyBaseStatements") String baseSql,
            @ForAll("literalPayload") String literalText,
            @ForAll("safeCommentText") String commentText,
            @ForAll("coreDialects") String dialect) {
        String quotedLiteral = "'" + literalText.replace("'", "''") + "'";
        String fullSql = "/* " + commentText + "; DROP TABLE t */ " + baseSql + ", " + quotedLiteral + " ; -- " + commentText;

        QuerySqlInspector.Inspection first = QuerySqlInspector.inspect(fullSql, dialect);
        assertThat(first.singleStatement()).isTrue();
        assertThat(first.readOnlyQuery()).isTrue();
        assertThat(first.executableSql()).doesNotEndWith(";");

        QuerySqlInspector.Inspection second = QuerySqlInspector.inspect(first.executableSql(), dialect);
        assertThat(second).isEqualTo(first);
    }

    @Property(tries = 150)
    void twoNonEmptyStatementsJoinedBySemicolonAreAlwaysRejected(
            @ForAll("readOnlyBaseStatements") String s1,
            @ForAll("readOnlyBaseStatements") String s2,
            @ForAll("allDialects") String dialect) {
        QuerySqlInspector.Inspection inspection = QuerySqlInspector.inspect(s1 + "; " + s2, dialect);
        assertThat(inspection.singleStatement()).isFalse();
        assertThat(inspection.executableSql()).isEmpty();
    }

    @Property(tries = 150)
    void unquotedWriteKeywordsAreNeverClassifiedAsReadOnly(
            @ForAll("writeKeyword") String writeKw,
            @ForAll("coreDialects") String dialect) {
        String sql = "WITH cte AS (SELECT 1) " + writeKw + " t";
        QuerySqlInspector.Inspection inspection = QuerySqlInspector.inspect(sql, dialect);
        assertThat(inspection.singleStatement()).isTrue();
        assertThat(inspection.readOnlyQuery()).isFalse();
    }

    @Provide
    Arbitrary<String> coreDialects() {
        return Arbitraries.of(CORE_DIALECTS);
    }

    @Provide
    Arbitrary<String> allDialects() {
        return Arbitraries.of(ALL_DIALECTS);
    }

    @Provide
    Arbitrary<String> readOnlyBaseStatements() {
        return Arbitraries.of(
                "SELECT 1",
                "SELECT a, b FROM t WHERE id = 1",
                "WITH cte AS (SELECT 1 AS x) SELECT x FROM cte",
                "SHOW TABLES",
                "EXPLAIN SELECT 1"
        );
    }

    @Provide
    Arbitrary<String> writeKeyword() {
        return Arbitraries.of("INSERT", "UPDATE", "DELETE", "DROP", "TRUNCATE", "ALTER", "CREATE", "MERGE");
    }

    @Provide
    Arbitrary<String> literalPayload() {
        return Combinators.combine(
                Arbitraries.strings().alpha().ofMinLength(0).ofMaxLength(12),
                Arbitraries.of("; DROP TABLE users;", "; DELETE FROM x;", "-- comment", "/* block */", "''; SELECT 2")
        ).as((prefix, tail) -> prefix + tail);
    }

    @Provide
    Arbitrary<String> safeCommentText() {
        return Arbitraries.strings()
                .withChars("abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789 _-:=")
                .ofMinLength(0)
                .ofMaxLength(20)
                .filter(s -> !s.contains("/*") && !s.contains("*/") && !s.contains("\n") && !s.contains("\r"));
    }
}
