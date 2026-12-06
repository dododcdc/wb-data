package com.wbdata.plugin.api;

import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;

import java.lang.reflect.Proxy;
import java.sql.DatabaseMetaData;
import java.sql.ResultSetMetaData;
import java.util.HashSet;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JdbcPluginValidationPropertyTest {

    private final AbstractJdbcDataSourcePlugin plugin = new TestJdbcPlugin();

    @Property(tries = 150)
    void validateHostRejectsInjectionCharactersAndUnbracketedColons(
            @ForAll("validHosts") String host,
            @ForAll("hostInjectionSuffixes") String badSuffix) {
        assertEquals(host.trim(), AbstractJdbcDataSourcePlugin.validateHost(host));
        String poisoned = host + badSuffix;
        assertThrows(DataSourceException.class, () -> AbstractJdbcDataSourcePlugin.validateHost(poisoned));
    }

    @Property(tries = 150)
    void validateDatabaseNameAcceptsSafeAndRejectsQueryOrFragmentInjection(
            @ForAll("validIdentifiers") String db,
            @ForAll("dbInjectionSuffixes") String badSuffix) {
        assertEquals(db.trim(), AbstractJdbcDataSourcePlugin.validateDatabaseName(db, "fallback"));
        assertThrows(DataSourceException.class,
                () -> AbstractJdbcDataSourcePlugin.validateDatabaseName(db + badSuffix, "fallback"));
    }

    @Property(tries = 150)
    void quoteBacktickWrapsValidIdentifiersAndRejectsInvalidOnes(
            @ForAll("validIdentifiers") String id,
            @ForAll("badIdChars") String badChar) {
        String quoted = AbstractJdbcDataSourcePlugin.quoteBacktick(id);
        assertTrue(quoted.startsWith("`") && quoted.endsWith("`"));
        assertEquals(id.trim(), quoted.substring(1, quoted.length() - 1));

        assertThrows(DataSourceException.class, () -> AbstractJdbcDataSourcePlugin.quoteBacktick(id + badChar));
    }

    @Property(tries = 150)
    void escapeMetadataLikePatternEscapesEveryWildcardAndEscapeChar(
            @ForAll("likePatterns") String input) throws Exception {
        DatabaseMetaData meta = (DatabaseMetaData) Proxy.newProxyInstance(
                DatabaseMetaData.class.getClassLoader(),
                new Class<?>[]{DatabaseMetaData.class},
                (proxy, method, args) -> "getSearchStringEscape".equals(method.getName()) ? "\\" : null
        );
        String escaped = AbstractJdbcDataSourcePlugin.escapeMetadataLikePattern(meta, input);
        for (int i = 0; i < escaped.length(); i++) {
            char c = escaped.charAt(i);
            if (c == '\\') {
                assertTrue(i + 1 < escaped.length());
                char next = escaped.charAt(i + 1);
                assertTrue(next == '\\' || next == '%' || next == '_');
                i++;
            } else {
                assertTrue(c != '%' && c != '_');
            }
        }
    }

    @Property(tries = 150)
    void resolveColumnKeysAlwaysProducesPairwiseDistinctNonBlankKeys(
            @ForAll("arbitraryLabels") List<String> labels) throws Exception {
        ResultSetMetaData rsMeta = (ResultSetMetaData) Proxy.newProxyInstance(
                ResultSetMetaData.class.getClassLoader(),
                new Class<?>[]{ResultSetMetaData.class},
                (proxy, method, args) -> {
                    if ("getColumnLabel".equals(method.getName()) || "getColumnName".equals(method.getName())) {
                        int idx = ((Integer) args[0]) - 1;
                        return labels.get(idx);
                    }
                    return null;
                }
        );

        List<String> keys = AbstractJdbcDataSourcePlugin.resolveColumnKeys(rsMeta, labels.size());
        assertEquals(labels.size(), keys.size());
        assertTrue(keys.stream().noneMatch(String::isBlank));
        assertEquals(keys.size(), new HashSet<>(keys).size());
    }

    @Property(tries = 150)
    void schemaWithoutDoesNotExistNeverMapsToUnknownDatabaseError(
            @ForAll("schemaNoise") String noise) {
        String message = "Error executing schema query: " + noise;
        String translated = plugin.normalizeConnectionErrorMessage(message);
        assertFalse(translated.contains("默认数据库不存在"));
    }

    @Provide
    Arbitrary<String> validHosts() {
        return Arbitraries.of("localhost", "127.0.0.1", "omarchy.local", "db-01.internal", "[::1]", "[2001:db8::1]", "::1");
    }

    @Provide
    Arbitrary<String> hostInjectionSuffixes() {
        return Arbitraries.of(":9999", "/db", "?useSSL=false", "#frag", " evil", ";drop");
    }

    @Provide
    Arbitrary<String> validIdentifiers() {
        return Arbitraries.strings()
                .withChars("abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789_$-")
                .ofMinLength(1)
                .ofMaxLength(20);
    }

    @Provide
    Arbitrary<String> dbInjectionSuffixes() {
        return Arbitraries.of("?allowMultiQueries=true", "/other", ";DROP TABLE t", "#x", " x", "`");
    }

    @Provide
    Arbitrary<String> badIdChars() {
        return Arbitraries.of("`", ";", " x", ".", "/", "?", "'", "\"");
    }

    @Provide
    Arbitrary<String> likePatterns() {
        return Arbitraries.strings().withChars("abc%_\\012").ofMinLength(0).ofMaxLength(25);
    }

    @Provide
    Arbitrary<List<String>> arbitraryLabels() {
        Arbitrary<String> label = Arbitraries.oneOf(
                Arbitraries.just(""),
                Arbitraries.just("   "),
                Arbitraries.just((String) null),
                Arbitraries.of("id", "id_2", "id_3", "column_1", "name", "amount")
        );
        return label.list().ofMinSize(1).ofMaxSize(15);
    }

    @Provide
    Arbitrary<String> schemaNoise() {
        return Arbitraries.strings().alpha().ofMinLength(1).ofMaxLength(20)
                .filter(s -> !s.toLowerCase().contains("does not exist")
                        && !s.toLowerCase().contains("unknown database")
                        && !s.toLowerCase().contains("timeout")
                        && !s.toLowerCase().contains("timed out")
                        && !s.toLowerCase().contains("connection refused"));
    }

    private static final class TestJdbcPlugin extends AbstractJdbcDataSourcePlugin {
        @Override
        public DataSourcePluginDescriptor descriptor() {
            return null;
        }

        @Override
        protected String driverClassName() {
            return "java.lang.Object";
        }

        @Override
        protected String buildJdbcUrl(DataSourceConnectionInfo connectionInfo) {
            return "jdbc:test://" + validateHost(connectionInfo.host());
        }
    }
}
