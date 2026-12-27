package com.wbdata.git.service;

import com.wbdata.git.entity.WbGitSyncConfig;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.Combinators;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import org.yaml.snakeyaml.Yaml;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class GitSyncFlowSourceBuilderPropertyTest {

    @Property(tries = 200)
    void namespaceAndSyncFlowIdRespectKestraIdentifierBounds(
            @ForAll("groupIds") long groupId,
            @ForAll("branches") String branch) {
        String namespace = GitSyncFlowSourceBuilder.buildKestraNamespace(groupId, branch);
        String flowId = GitSyncFlowSourceBuilder.buildSyncFlowId(groupId, branch);

        assertThat(namespace)
                .matches("^[a-z0-9][a-z0-9-]*$")
                .hasSizeLessThanOrEqualTo(150);
        assertThat(flowId)
                .matches("^[a-z0-9][a-z0-9-]*$")
                .hasSizeLessThanOrEqualTo(150);
    }

    @Property(tries = 200)
    void distinctBranchesInSameGroupProduceDistinctNamespacesAndFlowIds(
            @ForAll("groupIds") long groupId,
            @ForAll("distinctBranches") BranchPair pair) {
        String ns1 = GitSyncFlowSourceBuilder.buildKestraNamespace(groupId, pair.b1());
        String ns2 = GitSyncFlowSourceBuilder.buildKestraNamespace(groupId, pair.b2());
        String id1 = GitSyncFlowSourceBuilder.buildSyncFlowId(groupId, pair.b1());
        String id2 = GitSyncFlowSourceBuilder.buildSyncFlowId(groupId, pair.b2());

        assertThat(ns1).isNotEqualTo(ns2);
        assertThat(id1).isNotEqualTo(id2);
    }

    @Property(tries = 150)
    @SuppressWarnings("unchecked")
    void buildSyncFlowSourceAlwaysProducesValidYamlRoundTrippingBranch(
            @ForAll("groupIds") long groupId,
            @ForAll("yamlSafeBranches") String branch,
            @ForAll boolean enabled) {
        WbGitSyncConfig config = new WbGitSyncConfig();
        config.setId(1L);
        config.setGroupId(groupId);
        config.setGitConfigId(2L);
        config.setBranch(branch);
        config.setEnabled(enabled);

        String source = GitSyncFlowSourceBuilder.buildSyncFlowSource(
                config, "*/5 * * * *", "http://127.0.0.1:8080", "WB_DATA_INTERNAL_TOKEN");

        Map<String, Object> parsed = new Yaml().load(source);
        assertThat(parsed.get("id")).isEqualTo(GitSyncFlowSourceBuilder.buildSyncFlowId(groupId, branch));
        List<Map<String, Object>> tasks = (List<Map<String, Object>>) parsed.get("tasks");
        Map<String, Object> incrementalTask = tasks.stream()
                .filter(task -> "sync_incremental".equals(task.get("id")))
                .findFirst().orElseThrow();
        assertThat(tasks.get(1).get("branch")).isEqualTo(branch);
        assertThat(incrementalTask.get("branch")).isEqualTo(branch);
        assertThat(incrementalTask.get("targetNamespace"))
                .isEqualTo(GitSyncFlowSourceBuilder.buildKestraNamespace(groupId, branch));
        List<String> taskIds = tasks.stream().map(task -> String.valueOf(task.get("id"))).toList();
        assertThat(taskIds.indexOf("sync_env_kv")).isGreaterThan(taskIds.indexOf("sync_incremental"));
    }

    @Provide
    Arbitrary<Long> groupIds() {
        return Arbitraries.longs().between(1L, 1_000_000L);
    }

    @Provide
    Arbitrary<String> branches() {
        return Arbitraries.oneOf(
                Arbitraries.of("main", "feature/foo", "feature-foo", "feature_foo", "Feature/foo",
                        "release/1.0:\"hotfix\"\n", "feat/中文分支", "a".repeat(220)),
                Arbitraries.strings().withChars("abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789/_-.:@#")
                        .ofMinLength(1)
                        .ofMaxLength(40)
        );
    }

    @Provide
    Arbitrary<String> yamlSafeBranches() {
        // SnakeYAML 1.1 permits printable Unicode + \n/\r/\t when double-quoted; disallow raw NUL/non-printable control chars outside \n/\r/\t
        return Arbitraries.oneOf(
                Arbitraries.of("main", "feature/foo", "release/1.0:\"hotfix\"\n\t\\end", "feat/中文: #1 [ok]", "---"),
                Arbitraries.strings().withChars("abcdefghijklmnopqrstuvwxyz0123456789/_-:\"'\\#[]{}\n\t ")
                        .ofMinLength(1)
                        .ofMaxLength(35)
        );
    }

    @Provide
    Arbitrary<BranchPair> distinctBranches() {
        Arbitrary<BranchPair> adversarialHashCollision = branches().map(b -> {
            String derived = GitSyncFlowSourceBuilder.buildKestraNamespace(1L, b).replaceFirst("^g1-", "");
            return new BranchPair(b, derived);
        }).filter(p -> !p.b1().equals(p.b2()));

        Arbitrary<BranchPair> randomPairs = Combinators.combine(branches(), branches())
                .as(BranchPair::new)
                .filter(p -> !p.b1().equals(p.b2()));

        return Arbitraries.oneOf(adversarialHashCollision, randomPairs);
    }

    private record BranchPair(String b1, String b2) {
    }
}
