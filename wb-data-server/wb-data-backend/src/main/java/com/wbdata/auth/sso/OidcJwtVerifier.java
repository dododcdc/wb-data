package com.wbdata.auth.sso;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.AlgorithmParameters;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECParameterSpec;
import java.security.spec.ECPoint;
import java.security.spec.ECPublicKeySpec;
import java.security.spec.RSAPublicKeySpec;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import static com.wbdata.auth.sso.OidcHttpSupport.hasText;
import static com.wbdata.auth.sso.OidcHttpSupport.textOrNull;

/**
 * 标准 OIDC ID Token（JWS）验签与核心声明校验器。
 * 仅接受非对称算法（RS256/RS384/RS512、ES256/ES384/ES512），明确拒绝 alg=none 及对称算法。
 */
@Component
public class OidcJwtVerifier {

    public record IdTokenExpectations(
            String issuer,
            String clientId,
            String nonce,
            long clockSkewSeconds
    ) {
    }

    private record JwsEnvelope(
            String kid,
            String alg,
            String jcaAlgorithm,
            byte[] signingInput,
            byte[] signatureBytes
    ) {
    }

    private static final Map<String, String> SUPPORTED_ALGORITHMS = Map.of(
            "RS256", "SHA256withRSA",
            "RS384", "SHA384withRSA",
            "RS512", "SHA512withRSA",
            "ES256", "SHA256withECDSAinP1363Format",
            "ES384", "SHA384withECDSAinP1363Format",
            "ES512", "SHA512withECDSAinP1363Format"
    );

    private static final Map<String, String> EC_ALG_TO_CRV = Map.of(
            "ES256", "P-256",
            "ES384", "P-384",
            "ES512", "P-521"
    );

    private static final Map<String, String> EC_CURVES = Map.of(
            "P-256", "secp256r1",
            "P-384", "secp384r1",
            "P-521", "secp521r1"
    );

    private final OidcDiscoveryClient discoveryClient;
    private final ObjectMapper objectMapper;
    private final Clock clock;

    @Autowired
    public OidcJwtVerifier(OidcDiscoveryClient discoveryClient, ObjectMapper objectMapper) {
        this(discoveryClient, objectMapper, Clock.systemUTC());
    }

    OidcJwtVerifier(OidcDiscoveryClient discoveryClient, ObjectMapper objectMapper, Clock clock) {
        this.discoveryClient = discoveryClient;
        this.objectMapper = objectMapper;
        this.clock = clock;
    }

    public JsonNode verifyIdToken(String idToken, String jwksUri, IdTokenExpectations expectations) {
        if (!hasText(idToken)) {
            throw invalidToken("认证源未返回 id_token");
        }
        String[] parts = idToken.split("\\.", -1);
        if (parts.length != 3) {
            throw invalidToken("id_token 格式无效");
        }

        JsonNode header = decodeJsonSegment(parts[0], "id_token header 解析失败");
        JsonNode payload = decodeJsonSegment(parts[1], "id_token payload 解析失败");

        String alg = textOrNull(header, "alg");
        String jcaAlgorithm = alg != null ? SUPPORTED_ALGORITHMS.get(alg) : null;
        if (jcaAlgorithm == null) {
            throw invalidToken("不支持的 id_token 签名算法: " + alg);
        }
        if (parts[2].isBlank()) {
            throw invalidToken("id_token 缺少签名");
        }

        JwsEnvelope envelope = new JwsEnvelope(
                textOrNull(header, "kid"),
                alg,
                jcaAlgorithm,
                (parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII),
                decodeBase64Url(parts[2], "id_token 签名编码无效")
        );

        boolean verified = verifyWithJwks(jwksUri, envelope, false);
        if (!verified) {
            // 公钥轮换场景下强制刷新一次 JWKS 再验签
            verified = verifyWithJwks(jwksUri, envelope, true);
        }
        if (!verified) {
            throw invalidToken("id_token 签名校验未通过");
        }

        validateClaims(payload, expectations);
        return payload;
    }

    private boolean verifyWithJwks(String jwksUri, JwsEnvelope envelope, boolean forceRefresh) {
        JsonNode jwks = discoveryClient.fetchJwks(jwksUri, forceRefresh);
        JsonNode keys = jwks != null ? jwks.get("keys") : null;
        if (keys == null || !keys.isArray()) {
            return false;
        }

        String requiredKty = envelope.alg().startsWith("RS") ? "RSA" : "EC";
        String requiredCurve = EC_ALG_TO_CRV.get(envelope.alg());

        List<JsonNode> candidates = new ArrayList<>();
        for (JsonNode key : keys) {
            if (!requiredKty.equals(textOrNull(key, "kty"))) {
                continue;
            }
            String use = textOrNull(key, "use");
            if (use != null && !"sig".equals(use)) {
                continue;
            }
            String keyAlg = textOrNull(key, "alg");
            if (keyAlg != null && !envelope.alg().equals(keyAlg)) {
                continue;
            }
            if (requiredCurve != null && !requiredCurve.equals(textOrNull(key, "crv"))) {
                continue;
            }
            if (envelope.kid() != null) {
                if (envelope.kid().equals(textOrNull(key, "kid"))) {
                    candidates.add(key);
                }
            } else {
                candidates.add(key);
            }
        }

        for (JsonNode jwk : candidates) {
            try {
                PublicKey publicKey = toPublicKey(jwk, requiredKty);
                if (publicKey == null) {
                    continue;
                }
                Signature verifier = Signature.getInstance(envelope.jcaAlgorithm());
                verifier.initVerify(publicKey);
                verifier.update(envelope.signingInput());
                if (verifier.verify(envelope.signatureBytes())) {
                    return true;
                }
            } catch (Exception ignored) {
                // 尝试下一把候选公钥
            }
        }
        return false;
    }

    private void validateClaims(JsonNode payload, IdTokenExpectations expectations) {
        long now = Instant.now(clock).getEpochSecond();
        long skew = Math.max(0, expectations.clockSkewSeconds());

        if (!hasText(expectations.issuer())) {
            throw invalidToken("OIDC 缺少可校验的 issuer 配置");
        }
        String iss = textOrNull(payload, "iss");
        if (iss == null || !iss.equals(expectations.issuer().trim())) {
            throw invalidToken("id_token issuer 不匹配");
        }

        if (!audienceAndAzpMatch(payload, expectations.clientId())) {
            throw invalidToken("id_token audience 或 azp 不匹配");
        }

        JsonNode expNode = payload.get("exp");
        if (expNode == null || !expNode.isNumber() || expNode.asLong() + skew <= now) {
            throw invalidToken("id_token 已过期");
        }

        JsonNode nbfNode = payload.get("nbf");
        if (nbfNode != null && nbfNode.isNumber() && nbfNode.asLong() - skew > now) {
            throw invalidToken("id_token 尚未生效");
        }

        if (hasText(expectations.nonce())) {
            String nonce = textOrNull(payload, "nonce");
            if (!expectations.nonce().equals(nonce)) {
                throw invalidToken("id_token nonce 校验失败");
            }
        }

        if (textOrNull(payload, "sub") == null) {
            throw invalidToken("id_token 缺少 sub 标识");
        }
    }

    private static boolean audienceAndAzpMatch(JsonNode payload, String expectedClientId) {
        if (!hasText(expectedClientId)) {
            return false;
        }
        JsonNode aud = payload.get("aud");
        if (aud == null) {
            return false;
        }
        String azp = textOrNull(payload, "azp");
        if (azp != null && !expectedClientId.equals(azp)) {
            return false;
        }
        if (aud.isTextual()) {
            return expectedClientId.equals(aud.asText());
        }
        if (aud.isArray()) {
            boolean contains = false;
            for (JsonNode item : aud) {
                if (item.isTextual() && expectedClientId.equals(item.asText())) {
                    contains = true;
                    break;
                }
            }
            if (!contains) {
                return false;
            }
            return aud.size() <= 1 || expectedClientId.equals(azp);
        }
        return false;
    }

    private static PublicKey toPublicKey(JsonNode jwk, String kty) throws Exception {
        if ("RSA".equals(kty)) {
            String n = textOrNull(jwk, "n");
            String e = textOrNull(jwk, "e");
            if (n == null || e == null) {
                return null;
            }
            BigInteger modulus = new BigInteger(1, Base64.getUrlDecoder().decode(n));
            BigInteger exponent = new BigInteger(1, Base64.getUrlDecoder().decode(e));
            return KeyFactory.getInstance("RSA").generatePublic(new RSAPublicKeySpec(modulus, exponent));
        }
        if ("EC".equals(kty)) {
            String crv = textOrNull(jwk, "crv");
            String x = textOrNull(jwk, "x");
            String y = textOrNull(jwk, "y");
            String stdCurve = crv != null ? EC_CURVES.get(crv) : null;
            if (stdCurve == null || x == null || y == null) {
                return null;
            }
            AlgorithmParameters params = AlgorithmParameters.getInstance("EC");
            params.init(new ECGenParameterSpec(stdCurve));
            ECParameterSpec ecSpec = params.getParameterSpec(ECParameterSpec.class);
            ECPoint point = new ECPoint(
                    new BigInteger(1, Base64.getUrlDecoder().decode(x)),
                    new BigInteger(1, Base64.getUrlDecoder().decode(y)));
            return KeyFactory.getInstance("EC").generatePublic(new ECPublicKeySpec(point, ecSpec));
        }
        return null;
    }

    private JsonNode decodeJsonSegment(String base64Url, String errorMessage) {
        try {
            byte[] decoded = Base64.getUrlDecoder().decode(base64Url);
            return objectMapper.readTree(decoded);
        } catch (Exception ex) {
            throw invalidToken(errorMessage);
        }
    }

    private static byte[] decodeBase64Url(String base64Url, String errorMessage) {
        try {
            return Base64.getUrlDecoder().decode(base64Url);
        } catch (Exception ex) {
            throw invalidToken(errorMessage);
        }
    }

    private static ResponseStatusException invalidToken(String message) {
        return new ResponseStatusException(HttpStatus.UNAUTHORIZED, message);
    }
}
