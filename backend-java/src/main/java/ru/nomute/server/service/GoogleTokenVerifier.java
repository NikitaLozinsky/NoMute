package ru.nomute.server.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import ru.nomute.server.config.NoMuteProperties;

import java.math.BigInteger;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.RSAPublicKeySpec;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;

@Service
public class GoogleTokenVerifier {
    private final String audience;
    private final ObjectMapper mapper;
    private final URI certs;
    private final HttpClient client;
    private final ReentrantLock keyLock = new ReentrantLock();
    private Map<String, PublicKey> keys = Map.of();
    private long keysUntil;
    private long refreshAfter;

    @Autowired
    public GoogleTokenVerifier(NoMuteProperties props, ObjectMapper mapper) {
        this(props.googleClientId(), mapper, URI.create("https://www.googleapis.com/oauth2/v3/certs"),
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build());
    }

    public GoogleTokenVerifier(String audience, ObjectMapper mapper, URI certs, HttpClient client) {
        this.audience = audience;
        this.mapper = mapper;
        this.certs = certs;
        this.client = client;
    }

    public JsonNode verify(String token) {
        if (audience.isBlank()) throw new HubApiException(HttpStatus.NOT_FOUND, "Вход через Google на этом сервере не настроен");
        try {
            if (token == null || token.length() > 16384) throw new IllegalArgumentException();
            String[] parts = token.split("\\.", -1);
            if (parts.length != 3) throw new IllegalArgumentException();
            JsonNode header = mapper.readTree(decode(parts[0]));
            JsonNode claims = mapper.readTree(decode(parts[1]));
            if (!header.path("alg").asText().equals("RS256") || !header.path("kid").isTextual()) throw new IllegalArgumentException();
            Signature signature = Signature.getInstance("SHA256withRSA");
            signature.initVerify(key(header.path("kid").asText()));
            signature.update((parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII));
            if (!signature.verify(decode(parts[2]))) throw new IllegalArgumentException();
            if (!Set.of("accounts.google.com", "https://accounts.google.com").contains(claims.path("iss").asText())) throw new IllegalArgumentException();
            JsonNode aud = claims.path("aud");
            boolean matches = aud.isTextual() && aud.asText().equals(audience);
            if (aud.isArray()) for (JsonNode item : aud) matches |= item.isTextual() && item.asText().equals(audience);
            long now = Instant.now().getEpochSecond();
            if (!matches || !claims.path("exp").isNumber() || !claims.path("iat").isNumber()
                    || claims.path("exp").asDouble() < now - 120 || claims.path("iat").asDouble() > now + 120
                    || !claims.path("sub").isTextual() || claims.path("sub").asText().isBlank()) throw new IllegalArgumentException();
            JsonNode verified = claims.path("email_verified");
            if (claims.hasNonNull("email") && !((verified.isBoolean() && verified.asBoolean())
                    || (verified.isTextual() && verified.asText().equals("true")))) throw new IllegalArgumentException();
            return claims;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw rejected();
        } catch (Exception ex) { throw rejected(); }
    }

    private PublicKey key(String kid) throws Exception {
        keyLock.lock();
        try {
            long now = System.nanoTime();
            // Unknown key IDs must not turn arbitrary unauthenticated tokens into a JWKS request flood.
            if (now >= keysUntil || (!keys.containsKey(kid) && now >= refreshAfter)) {
                var response = client.send(HttpRequest.newBuilder(certs).timeout(Duration.ofSeconds(15)).GET().build(), HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() != 200) throw new IllegalArgumentException();
                var next = new HashMap<String, PublicKey>();
                for (JsonNode jwk : mapper.readTree(response.body()).path("keys")) {
                    if (!jwk.path("kty").asText().equals("RSA") || !jwk.path("kid").isTextual()
                            || (jwk.has("use") && !jwk.path("use").asText().equals("sig"))
                            || (jwk.has("alg") && !jwk.path("alg").asText().equals("RS256"))) continue;
                    var spec = new RSAPublicKeySpec(new BigInteger(1, decode(jwk.path("n").asText())), new BigInteger(1, decode(jwk.path("e").asText())));
                    next.put(jwk.path("kid").asText(), KeyFactory.getInstance("RSA").generatePublic(spec));
                }
                var maxAge = Pattern.compile("max-age=(\\d+)").matcher(response.headers().firstValue("cache-control").orElse(""));
                long seconds = maxAge.find() ? Math.min(Long.parseLong(maxAge.group(1)), 86400) : 3600;
                keys = Map.copyOf(next);
                keysUntil = System.nanoTime() + Duration.ofSeconds(seconds).toNanos();
                refreshAfter = System.nanoTime() + Duration.ofSeconds(30).toNanos();
            }
            PublicKey key = keys.get(kid);
            if (key == null) throw new IllegalArgumentException();
            return key;
        } finally { keyLock.unlock(); }
    }

    private static byte[] decode(String part) { return Base64.getUrlDecoder().decode(part); }
    private static HubApiException rejected() { return new HubApiException(HttpStatus.UNAUTHORIZED, "Google не подтвердил вход, попробуйте ещё раз"); }
}
