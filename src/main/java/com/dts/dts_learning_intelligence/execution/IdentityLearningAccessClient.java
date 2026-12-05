package com.dts.dts_learning_intelligence.execution;

import com.dts.dts_learning_intelligence.security.JwtAccessVerifier;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

final class IdentityLearningAccessClient {
    private static final ObjectMapper JSON=new ObjectMapper();
    private static final Set<String> LEARNER_RIGHTS=Set.of("practice:read","practice:exam");
    private static final Set<String> SERVICE_RIGHTS=Set.of("learning-results:reconcile","learning-executions:start");
    private static final String SERVICE_ROLE="ROLE_LEARNING_SERVICE";
    private static final int MAX_RESPONSE_BYTES=128_000;
    private final RestClient identity;
    private final URI origin;
    private final JwtAccessVerifier verifier;
    private final String serviceUsername;
    private final String servicePassword;
    private Credentials cached;

    IdentityLearningAccessClient(URI origin,JwtAccessVerifier verifier,String serviceUsername,String servicePassword) {
        String host=origin.getHost();
        boolean local=host!=null && List.of("localhost","127.0.0.1","[::1]").contains(host);
        if (host==null || !("https".equals(origin.getScheme()) || (local && "http".equals(origin.getScheme())))
                || origin.getUserInfo()!=null || origin.getQuery()!=null || origin.getFragment()!=null
                || !List.of("","/").contains(origin.getPath())) {
            throw new IllegalArgumentException("Invalid Identity origin");
        }
        if (serviceUsername.isBlank() || servicePassword.isBlank()) {
            throw new IllegalArgumentException("Learning service credentials required");
        }
        this.origin=origin;
        this.verifier=verifier;
        this.serviceUsername=serviceUsername;
        this.servicePassword=servicePassword;
        var http=HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(Duration.ofSeconds(2)).build();
        var factory=new JdkClientHttpRequestFactory(http);
        factory.setReadTimeout(Duration.ofSeconds(4));
        identity=RestClient.builder().requestFactory(factory).build();
    }

    String authorize(UUID learner,String requestedLicense,String authorization) {
        return authorizeFor(learner,requestedLicense,authorization,LEARNER_RIGHTS);
    }

    String authorizeFor(UUID learner,String license,String authorization,Set<String> permissions) {
        if (!authorizedLearner(learner,license,authorization,permissions)) return null;
        try {
            return serviceToken();
        } catch (RestClientException | Rejected error) {
            return null;
        }
    }

    boolean authorizedLearner(UUID learner,String license,String authorization,Set<String> required) {
        return learnerAccessFailure(learner,license,authorization,required)==null;
    }

    String learnerAccessFailure(UUID learner,String license,String authorization,Set<String> required) {
        String token=learnerToken(authorization);
        if (token==null) return "BEARER_MISSING_OR_INVALID";
        if (!ownsPermissions(token,learner,required)) return "TOKEN_PERMISSION_OR_VERIFICATION_FAILED";

        String stage="IDENTITY_PROFILE";
        try {
            var profile=get("/api/v1/users/me",token);
            if (!learner.toString().equals(profile.path("id").asText())) return "IDENTITY_PROFILE_USER_MISMATCH";
            if (!"ACTIVE".equals(profile.path("status").asText())) return "IDENTITY_PROFILE_INACTIVE";
            if (!license.equals(profile.path("selectedLicenseClass").asText())) return "IDENTITY_PROFILE_LICENSE_MISMATCH";

            stage="IDENTITY_ROLES";
            var roles=get("/api/v1/users/me/roles",token);
            if (!roles.isArray()) return "IDENTITY_ROLES_FORMAT_INVALID";
            var livePermissions=new HashSet<String>();
            for (var role : roles) livePermissions.addAll(strings(role.path("permissions")));
            return livePermissions.containsAll(required) ? null : "IDENTITY_ROLES_PERMISSION_MISSING";
        } catch (Rejected error) {
            return stage+(error.status==0 ? "_RESPONSE_INVALID" : "_HTTP_"+error.status);
        } catch (RestClientException error) {
            return stage+"_TRANSPORT_FAILURE";
        }
    }

    private synchronized String serviceToken() {
        var now=Instant.now();
        if (cached!=null && cached.expiresAt().isAfter(now.plusSeconds(30))) return cached.accessToken();
        if (cached!=null) {
            String refresh=cached.refreshToken();
            cached=null;
            try {
                cached=readCredentials(post("/api/v1/auth/refresh",Map.of("refreshToken",refresh)),now);
            } catch (Rejected failed) {
                if (failed.status!=401 && failed.status!=403) throw failed;
            }
        }
        if (cached==null) {
            cached=readCredentials(post("/api/v1/auth/login",Map.of(
                    "username",serviceUsername,"password",servicePassword,"deviceInfo","dts-learning-intelligence")),now);
        }
        return cached.accessToken();
    }

    private Credentials readCredentials(JsonNode response,Instant now) {
        var user=response.path("user");
        if (!serviceUsername.equals(user.path("username").asText())
                || !Set.of(SERVICE_ROLE).equals(strings(user.path("roles")))
                || !SERVICE_RIGHTS.equals(strings(user.path("permissions")))) throw new Rejected(0);
        String token=response.path("accessToken").asText(),refresh=response.path("refreshToken").asText();
        long expires=response.path("expiresIn").asLong();
        try {
            UUID service=UUID.fromString(user.path("id").asText());
            if (!safeToken(token) || !safeToken(refresh) || expires<15 || expires>86400
                    || !ownsPermissions(token,service,SERVICE_RIGHTS)) throw new Rejected(0);
        } catch (IllegalArgumentException invalid) {
            throw new Rejected(0);
        }
        return new Credentials(token,refresh,now.plusSeconds(expires));
    }

    private boolean ownsPermissions(String token,UUID user,Set<String> permissions) {
        try {
            return verifier.hasPermissions(token,user,permissions);
        } catch (io.jsonwebtoken.JwtException | IllegalArgumentException rejected) {
            return false;
        }
    }

    private JsonNode get(String path,String token) {
        return identity.get().uri(origin.resolve(path)).headers(h -> h.setBearerAuth(token))
                .exchange((req,res) -> data(res.getStatusCode().value(),res.getBody()));
    }

    private JsonNode post(String path,Map<String,String> body) {
        return identity.post().uri(origin.resolve(path)).contentType(MediaType.APPLICATION_JSON).body(body)
                .exchange((req,res) -> data(res.getStatusCode().value(),res.getBody()));
    }

    private static JsonNode data(int status,InputStream input) throws IOException {
        if (status<200 || status>=300) throw new Rejected(status);
        byte[] bytes=input.readNBytes(MAX_RESPONSE_BYTES+1);
        if (bytes.length>MAX_RESPONSE_BYTES) throw new Rejected(0);
        var response=JSON.readTree(bytes);
        if (response==null || !response.path("success").asBoolean(false) || !response.hasNonNull("data")) {
            throw new Rejected(0);
        }
        return response.get("data");
    }

    private static Set<String> strings(JsonNode entries) {
        var values=new HashSet<String>();
        if (entries.isArray()) entries.forEach(value -> {
            if (value.isTextual()) values.add(value.textValue());
        });
        return values;
    }

    private static String learnerToken(String authorization) {
        if (authorization==null || !authorization.startsWith("Bearer ")) return null;
        String token=authorization.substring(7);
        return safeToken(token) ? token : null;
    }

    private static boolean safeToken(String token) {
        return token.matches("[A-Za-z0-9._~-]{1,8192}");
    }

    private record Credentials(String accessToken,String refreshToken,Instant expiresAt) {
        @Override public String toString() {return "Identity learning credential";}
    }

    private static final class Rejected extends RuntimeException {
        private final int status;
        private Rejected(int status) {
            super("IDENTITY_LEARNING_ACCESS_UNAVAILABLE");
            this.status=status;
        }
    }
}
