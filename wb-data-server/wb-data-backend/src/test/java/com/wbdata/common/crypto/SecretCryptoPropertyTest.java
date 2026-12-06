package com.wbdata.common.crypto;

import com.wbdata.git.service.GitConfigService;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SecretCryptoPropertyTest {

    @Property(tries = 150)
    void aesGcmRoundTripsArbitraryUnicodeAndUsesRandomIv(
            @ForAll("nonEmptyUnicode") String plaintext,
            @ForAll("distinctKeyPair") KeyPair keys) {
        SecretCryptoService s1 = new SecretCryptoService(keys.k1(), null);
        SecretCryptoService s2 = new SecretCryptoService(keys.k2(), null);

        String c1 = s1.encrypt(plaintext);
        String c2 = s1.encrypt(plaintext);

        assertThat(c1).startsWith(SecretCryptoService.PREFIX_V1).isNotEqualTo(c2);
        assertThat(s1.decrypt(c1)).isEqualTo(plaintext);
        assertThat(s1.decrypt(c2)).isEqualTo(plaintext);
        assertThat(s1.decryptOrPlaintext(c1)).isEqualTo(plaintext);
        assertThatThrownBy(() -> s2.decrypt(c1))
                .isInstanceOf(IllegalStateException.class);
    }

    @Property(tries = 100)
    void flippingAnyBitInCiphertextPayloadFailsGcmAuthentication(
            @ForAll("nonEmptyUnicode") String plaintext,
            @ForAll int byteSeed,
            @ForAll int bitSeed) {
        SecretCryptoService service = new SecretCryptoService("secret-key-alpha", null);
        String encrypted = service.encrypt(plaintext);
        byte[] payload = Base64.getDecoder().decode(encrypted.substring(SecretCryptoService.PREFIX_V1.length()));

        int byteIdx = Math.floorMod(byteSeed, payload.length);
        int bitIdx = Math.floorMod(bitSeed, 8);
        payload[byteIdx] ^= (byte) (1 << bitIdx);

        String tampered = SecretCryptoService.PREFIX_V1 + Base64.getEncoder().encodeToString(payload);
        assertThatThrownBy(() -> service.decrypt(tampered))
                .isInstanceOf(IllegalStateException.class);
    }

    @Property(tries = 150)
    void legacyXorRoundTripsMultiByteUtf8TokensByByteLength(
            @ForAll("nonEmptyUnicode") String plaintext,
            @ForAll("nonEmptyKey") String legacyKey) throws Exception {
        byte[] plainBytes = plaintext.getBytes(StandardCharsets.UTF_8);
        byte[] keyBytes = MessageDigest.getInstance("SHA-256").digest(legacyKey.getBytes(StandardCharsets.UTF_8));
        byte[] xor = new byte[plainBytes.length];
        for (int i = 0; i < plainBytes.length; i++) {
            xor[i] = (byte) (plainBytes[i] ^ keyBytes[i % keyBytes.length]);
        }
        String legacyEncrypted = Base64.getEncoder().encodeToString(xor);
        assertThat(SecretCryptoService.decryptLegacyGitToken(legacyEncrypted, legacyKey)).isEqualTo(plaintext);
    }

    @Property(tries = 150)
    void maskTokenNeverSplitsUtf16SurrogatePairsOrLeaksFullToken(
            @ForAll("nonEmptyUnicode") String token) {
        String masked = GitConfigService.maskToken(token);
        assertThat(masked).endsWith("****");
        if (!"****".equals(token)) {
            assertThat(masked).isNotEqualTo(token);
        }
        for (int i = 0; i < masked.length(); i++) {
            char c = masked.charAt(i);
            if (Character.isHighSurrogate(c)) {
                assertThat(i + 1).isLessThan(masked.length());
                assertThat(Character.isLowSurrogate(masked.charAt(i + 1))).isTrue();
                i++;
            } else {
                assertThat(Character.isLowSurrogate(c)).isFalse();
            }
        }
    }

    @Provide
    Arbitrary<String> nonEmptyUnicode() {
        return Arbitraries.oneOf(
                Arbitraries.strings().ofMinLength(1).ofMaxLength(80),
                Arbitraries.of("🔑🔐🛡️🔒", "abc🔑def", "中文密钥测试", "ghp_1234567890abcdef")
        ).filter(s -> !s.isEmpty() && isWellFormedUtf16(s));
    }

    @Provide
    Arbitrary<String> nonEmptyKey() {
        return Arbitraries.strings().alpha().ofMinLength(4).ofMaxLength(24);
    }

    @Provide
    Arbitrary<KeyPair> distinctKeyPair() {
        return Arbitraries.strings().alpha().ofMinLength(4).ofMaxLength(16)
                .tuple2()
                .filter(pair -> !pair.get1().equals(pair.get2()))
                .map(pair -> new KeyPair(pair.get1(), pair.get2()));
    }

    private static boolean isWellFormedUtf16(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (Character.isHighSurrogate(c)) {
                if (i + 1 >= s.length() || !Character.isLowSurrogate(s.charAt(i + 1))) {
                    return false;
                }
                i++;
            } else if (Character.isLowSurrogate(c)) {
                return false;
            }
        }
        return true;
    }

    private record KeyPair(String k1, String k2) {
    }
}
