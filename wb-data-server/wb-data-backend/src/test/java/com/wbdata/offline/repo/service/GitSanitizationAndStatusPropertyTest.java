package com.wbdata.offline.repo.service;

import com.wbdata.offline.config.OfflineProperties;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class GitSanitizationAndStatusPropertyTest {

    private final OfflineRepoStatusService statusService =
            new OfflineRepoStatusService(new OfflineProperties());

    @Property(tries = 200)
    void stripCredentialsIsIdempotentAndLeavesZeroHttpCredentials(
            @ForAll("arbitraryUrls") String url) {
        String once = GitRepositoryOperations.stripCredentials(url);
        String twice = GitRepositoryOperations.stripCredentials(once);

        assertThat(twice).isEqualTo(once);
        assertThat(GitRepositoryOperations.hasEmbeddedHttpCredentials(once)).isFalse();
    }

    @Property(tries = 200)
    void sanitizeGitOutputNeverLeaksPasswordsIncludingAtSigns(
            @ForAll("secretTokens") String user,
            @ForAll("secretTokensWithAt") String password,
            @ForAll("hosts") String host) {
        String urlWithCreds = "https://" + user + ":" + password + "@" + host + "/org/repo.git";
        String gitStderr = "fatal: unable to access '" + urlWithCreds + "': Authentication failed for " + password;

        String sanitized = GitRepositoryOperations.sanitizeGitOutput(
                gitStderr, Map.of(GitRepositoryOperations.GIT_PASSWORD_ENV, password));

        assertThat(sanitized).doesNotContain(password);
        assertThat(sanitized).contains("https://***@" + host + "/org/repo.git");
    }

    @Property(tries = 200)
    void parsePorcelainV2StatusPreservesBranchAheadUpstreamAndDirtyInvariants(
            @ForAll("branchNames") String branchName,
            @ForAll boolean hasUpstream,
            @ForAll int aheadCount,
            @ForAll int behindCount,
            @ForAll boolean hasChangedFile) {
        int safeAhead = Math.floorMod(aheadCount, 20);
        int safeBehind = Math.floorMod(behindCount, 20);
        StringBuilder out = new StringBuilder();
        out.append("# branch.oid 0123456789abcdef0123456789abcdef01234567\n");
        out.append("# branch.head ").append(branchName).append('\n');
        if (hasUpstream) {
            out.append("# branch.upstream origin/").append(branchName).append('\n');
            out.append("# branch.ab +").append(safeAhead).append(" -").append(safeBehind).append('\n');
        }
        if (hasChangedFile) {
            out.append("1 .M N... 100644 100644 100644 abc def _flows/demo/flow.yaml\n");
        }

        OfflineRepoStatusService.ParsedStatus parsed = statusService.parsePorcelainV2Status(out.toString());
        assertThat(parsed.branch()).isEqualTo(branchName);
        assertThat(parsed.hasUpstream()).isEqualTo(hasUpstream);
        assertThat(parsed.ahead()).isEqualTo(hasUpstream && safeAhead > 0);
        assertThat(parsed.dirty()).isEqualTo(hasChangedFile);
    }

    @Provide
    Arbitrary<String> secretTokens() {
        return Arbitraries.strings().withChars("abcdefghijklmnopqrstuvwxyz0123456789_-").ofMinLength(3).ofMaxLength(16);
    }

    @Provide
    Arbitrary<String> secretTokensWithAt() {
        return Arbitraries.oneOf(
                Arbitraries.of("p@ss@word", "tok:en@123", "ghp_abc@xyz"),
                Arbitraries.strings().withChars("abcdefghijklmnopqrstuvwxyz0123456789@:%_-").ofMinLength(5).ofMaxLength(20)
        );
    }

    @Provide
    Arbitrary<String> hosts() {
        return Arbitraries.of("github.com", "gitlab.internal:8443", "git.example.org");
    }

    @Provide
    Arbitrary<String> arbitraryUrls() {
        return Arbitraries.oneOf(
                Arbitraries.of(
                        "https://user:p@ss@github.com/org/repo.git",
                        "http://oauth2:secret@127.0.0.1:3000/a/b.git",
                        "https://github.com/org/repo.git",
                        "git@github.com:org/repo.git"
                ),
                secretTokensWithAt().map(pw -> "https://user:" + pw + "@git.example.com/team/repo.git")
        );
    }

    @Provide
    Arbitrary<String> branchNames() {
        return Arbitraries.of("main", "feature/a", "release-1.0", "fix_123");
    }
}
