/*
 * Copyright 2025 Mark Andrew Ray-Smith Cityline Ltd
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package dev.mars.qraft.server.http;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.mars.qraft.common.acl.AclDefaultPolicy;
import dev.mars.qraft.common.acl.AclRulesJson;
import dev.mars.qraft.common.async.RaftExecutorsFixture;
import dev.mars.qraft.raft.PeerlessTransportFixture;
import dev.mars.qraft.raft.RaftCommand;
import dev.mars.qraft.raft.RaftCommandResult;
import dev.mars.qraft.raft.RaftNode;
import dev.mars.qraft.raft.RaftNodeMode;
import dev.mars.qraft.server.ui.AdminUiConfig;
import dev.mars.qraft.state.AclCommand;
import dev.mars.qraft.state.ProtobufRaftCommandCodec;
import dev.mars.qraft.state.QraftStateStore;
import dev.mars.qraft.state.acl.AclPolicy;
import dev.mars.qraft.state.acl.AclSecrets;
import dev.mars.qraft.state.acl.AclToken;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.security.KeyPairGenerator;
import java.security.spec.ECGenParameterSpec;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * Tests the auth method and binding rule API (authentication list, Phase 1), on Consul's: a {@code jwt} method with a
 * PEM public key is created, read, listed, updated and deleted, with its rules; a rule gets an ID and is listed by its
 * method; a key that is not one, a selector this server cannot read, and a missing method are refused; and with ACLs a
 * change needs {@code acl:write} and a read {@code acl:read}.
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2026-11-08
 * @version 1.0
 */
class HttpApiServerAuthMethodApiTest {
    @Test
    void malformedMethodAndRuleRequestsDoNotCreateOrReplaceAnything() throws Exception {
        startWriting();
        String path = "/v1/acl/auth-method";
        for (String suffix : List.of("/", "/a/b")) {
            refused(send("GET", path + suffix, null), 404, "not_found");
        }
        refused(send("POST", path + "/a", "{}"), 405, "method_not_allowed");
        refused(send("DELETE", path + "s", null), 405, "method_not_allowed");
        refused(send("GET", "/v1/acl/binding-rule/gone", null), 404, "binding_rule_not_found");
        refused(send("DELETE", "/v1/acl/binding-rule/gone", null), 404, "binding_rule_not_found");
        refused(send("PUT", "/v1/acl/binding-rule", "{\"bindName\":\"  \"}"), 400, "invalid_binding_rule");
        for (String body : List.of("", "null", "[]", "{\"name\":null}", "{\"name\":2}",
                "{\"name\":\"x\",\"type\":\"jwt\"}",
                "{\"name\":\"x\",\"type\":\"jwt\",\"config\":{\"jwtValidationPubKeys\":null}}",
                "{\"name\":\"x\",\"type\":\"jwt\",\"config\":{\"jwtValidationPubKeys\":5}}")) {
            refused(send("PUT", path, body), 400, "invalid_auth_method");
        }
        assertEquals(0, ok(send("GET", path + "s", null)).size());
        String key = publicKeyPem();
        String original = methodBody("web", key);
        JsonNode created = ok(send("PUT", path, original));
        String update = path + "/web";
        for (String field : List.of("claimMappings", "listClaimMappings", "boundAudiences")) {
            var body = (ObjectNode) JSON.readTree(original);
            body.withObject("/config").put(field, "wrong shape");
            refused(send("PUT", update, body.toString()), 400, "invalid_auth_method");
        }
        var body = (ObjectNode) JSON.readTree(original);
        body.put("maxTokenTtl", "59s");
        refused(send("PUT", update, body.toString()), 400, "invalid_auth_method");
        assertEquals(created, ok(send("GET", update, null)));
        body.put("maxTokenTtl", "1h").put("description", "updated");
        body.withObject("/config").putNull("boundAudiences").putNull("claimMappings").put("expirationLeeway", "0");
        JsonNode updated = ok(send("PUT", update, body.toString()));
        assertEquals("updated", updated.path("description").asText());
        assertEquals("web", updated.path("name").asText());
    }

    private static final ObjectMapper JSON = new ObjectMapper();

    @TempDir
    Path dataRoot;

    private RaftExecutorsFixture runtime;
    private RaftNode node;
    private HttpApiServer server;
    private final HttpClient http = HttpClient.newHttpClient();

    @AfterEach
    void stop() throws Exception {
        try {
            if (server != null) server.close();
            if (node != null) node.stop().get(10, TimeUnit.SECONDS);
        } finally {
            if (runtime != null) runtime.close().get(10, TimeUnit.SECONDS);
            http.close();
        }
    }

    /** A token with {@code acl:write} that {@link #send} carries when a request names none. */
    private String writer;

    /**
     * ACLs enabled, and every request sent with an {@code acl:write} token unless it names one: with ACLs disabled the
     * routes answer 401 {@code acl_disabled}.
     */
    private void startWriting() throws Exception {
        start(true);
        writer = token("{\"acl\":\"write\"}");
    }

    private void start(boolean acl) throws Exception {
        start(acl ? new AclHttpSettings(true, dataRoot.resolve("server"), AclDefaultPolicy.DENY)
                : AclHttpSettings.disabled());
    }

    private void start(AclHttpSettings acl) throws Exception {
        runtime = RaftExecutorsFixture.create();
        QraftStateStore store = new QraftStateStore();
        node = RaftNode.builder().stateLoop(runtime.stateLoop()).blockingTasks(runtime.blockingTasks())
                .nodeId("auth-node").clusterNodes(Set.of("auth-node")).transport(new PeerlessTransportFixture())
                .stateMachine(store).commandCodec(new ProtobufRaftCommandCodec()).mode(RaftNodeMode.volatileMode())
                .electionTimeout(25).heartbeatInterval(10_000).build();
        node.start().get(10, TimeUnit.SECONDS);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!node.isLeader() && System.nanoTime() < deadline) Thread.sleep(10);
        server = new HttpApiServer(0, node, store, Clock.systemUTC(), AdminUiConfig.disabled(), null,
                HttpApiServer.DEFAULT_RAFT_TIMEOUT, null, acl);
        server.start().get(10, TimeUnit.SECONDS);
    }

    static String publicKeyPem() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp256r1"));
        String body = Base64.getMimeEncoder(64, "\n".getBytes()).encodeToString(
                generator.generateKeyPair().getPublic().getEncoded());
        return "-----BEGIN PUBLIC KEY-----\n" + body + "\n-----END PUBLIC KEY-----";
    }

    private HttpResponse<String> send(String method, String path, String body, String... headers) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(body));
        for (int i = 0; i < headers.length; i += 2) request.header(headers[i], headers[i + 1]);
        if (writer != null && !List.of(headers).contains("X-Qraft-Token")) request.header("X-Qraft-Token", writer);
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static JsonNode ok(HttpResponse<String> response) throws Exception {
        assertEquals(200, response.statusCode(), response.body());
        return JSON.readTree(response.body());
    }

    private static void refused(HttpResponse<String> response, int status, String code) throws Exception {
        assertEquals(status, response.statusCode(), response.body());
        if (code != null) assertEquals(code, JSON.readTree(response.body()).path("code").asText(), response.body());
    }

    private static String methodBody(String name, String key) throws Exception {
        return JSON.writeValueAsString(java.util.Map.of("name", name, "type", "jwt", "description", "Workloads",
                "maxTokenTtl", "30m", "config", java.util.Map.of("jwtValidationPubKeys", List.of(key),
                        "boundIssuer", "https://issuer.example", "boundAudiences", List.of("qraft"),
                        "claimMappings", java.util.Map.of("sub", "name"), "expirationLeeway", "5s")));
    }

    private static String kubernetesBody(String name, java.util.Map<String, String> config) throws Exception {
        return JSON.writeValueAsString(java.util.Map.of("name", name, "type", "kubernetes", "maxTokenTtl", "10m",
                "config", config));
    }

    @Test
    void aKubernetesMethodIsWrittenAndReadWithoutItsReviewerToken() throws Exception {
        startWriting();
        String ca = java.nio.file.Files.readString(Path.of(getClass().getResource("/tls/ca.pem").toURI()));
        java.util.Map<String, String> config = java.util.Map.of("host", "https://kubernetes.default.svc", "caCert", ca,
                "serviceAccountJwt", "reviewer-secret");
        JsonNode created = ok(send("PUT", "/v1/acl/auth-method", kubernetesBody("pods", config)));
        assertEquals("kubernetes", created.path("type").asText());
        assertEquals("https://kubernetes.default.svc", created.path("config").path("host").asText());
        assertEquals(ca, created.path("config").path("caCert").asText());
        java.util.Set<String> fields = new java.util.HashSet<>();
        created.path("config").fieldNames().forEachRemaining(fields::add);
        assertEquals(java.util.Set.of("host", "caCert"), fields, "the reviewer token is never answered");
        assertEquals(created, ok(send("GET", "/v1/acl/auth-method/pods", null)));
        assertFalse(send("GET", "/v1/acl/auth-methods", null).body().contains("reviewer-secret"));

        for (java.util.Map<String, String> incomplete : List.of(
                java.util.Map.of("caCert", ca, "serviceAccountJwt", "t"),
                java.util.Map.of("host", "https://k8s", "serviceAccountJwt", "t"),
                java.util.Map.of("host", "https://k8s", "caCert", ca),
                java.util.Map.of("host", "https://k8s", "caCert", "not a certificate", "serviceAccountJwt", "t"),
                java.util.Map.of("host", "http://k8s", "caCert", ca, "serviceAccountJwt", "t"))) {
            refused(send("PUT", "/v1/acl/auth-method", kubernetesBody("bad", incomplete)), 400, null);
        }
        refused(send("PUT", "/v1/acl/auth-method", JSON.writeValueAsString(java.util.Map.of("name", "o", "type",
                "oidc", "config", config))), 400, null);
    }

    @Test
    void methodsAndRulesAreWrittenReadListedAndDeleted() throws Exception {
        startWriting();
        String key = publicKeyPem();

        JsonNode created = ok(send("PUT", "/v1/acl/auth-method", methodBody("workloads", key)));
        assertEquals("workloads", created.path("name").asText());
        assertEquals("30m0s", created.path("maxTokenTtl").asText());
        assertEquals("https://issuer.example", created.path("config").path("boundIssuer").asText());
        assertEquals(List.of("workloads"), names(ok(send("GET", "/v1/acl/auth-methods", null)), "name"));
        assertEquals("Workloads", ok(send("GET", "/v1/acl/auth-method/workloads", null)).path("description").asText());

        JsonNode rule = ok(send("PUT", "/v1/acl/binding-rule", "{\"authMethod\":\"workloads\",\"selector\":"
                + "\"value.name == \\\"web\\\"\",\"bindType\":\"service\",\"bindName\":\"${value.name}\"}"));
        String id = rule.path("id").asText();
        UUID.fromString(id);
        assertEquals("service", rule.path("bindType").asText());
        assertEquals(List.of(id), names(ok(send("GET", "/v1/acl/binding-rules?authmethod=workloads", null)), "id"));
        assertEquals("role", ok(send("PUT", "/v1/acl/binding-rule/" + id, "{\"authMethod\":\"workloads\","
                + "\"bindType\":\"role\",\"bindName\":\"web-role\"}")).path("bindType").asText());

        assertEquals("true", send("DELETE", "/v1/acl/auth-method/workloads", null).body());
        refused(send("GET", "/v1/acl/auth-method/workloads", null), 404, "auth_method_not_found");
        refused(send("GET", "/v1/acl/binding-rule/" + id, null), 404, "binding_rule_not_found");
    }

    /**
     * Code defects list, item 11: the list read its filter only as the query's first parameter and ignored any other,
     * so {@code ?stale&authmethod=x} listed every rule; as the other ACL lists, it takes its filter anywhere and
     * refuses what it does not take.
     */
    @Test
    void theRuleListTakesItsFilterAnywhereInTheQueryAndRefusesAnythingElse() throws Exception {
        startWriting();
        String key = publicKeyPem();
        ok(send("PUT", "/v1/acl/auth-method", methodBody("workloads", key)));
        ok(send("PUT", "/v1/acl/auth-method", methodBody("others", key)));
        String rule = "{\"authMethod\":\"%s\",\"bindType\":\"service\",\"bindName\":\"x\"}";
        String id = ok(send("PUT", "/v1/acl/binding-rule", rule.formatted("workloads"))).path("id").asText();
        ok(send("PUT", "/v1/acl/binding-rule", rule.formatted("others")));

        assertEquals(List.of(id), names(ok(send("GET", "/v1/acl/binding-rules?authmethod=workloads", null)), "id"));
        refused(send("GET", "/v1/acl/binding-rules?stale&authmethod=workloads", null), 400, "invalid_query");
        refused(send("GET", "/v1/acl/binding-rules?limit=5", null), 400, "invalid_query");
        assertEquals(2, ok(send("GET", "/v1/acl/binding-rules", null)).size());
    }

    @Test
    void whatCannotBeWrittenIsRefused() throws Exception {
        startWriting();
        String key = publicKeyPem();
        ok(send("PUT", "/v1/acl/auth-method", methodBody("workloads", key)));

        refused(send("PUT", "/v1/acl/auth-method", methodBody("workloads", key)), 409, "auth_method_exists");
        refused(send("PUT", "/v1/acl/auth-method", methodBody("bad-key", "-----BEGIN PUBLIC KEY-----\nAAAA\n"
                + "-----END PUBLIC KEY-----")), 400, "invalid_auth_method");
        refused(send("PUT", "/v1/acl/auth-method", "{\"name\":\"k8s\",\"type\":\"kubernetes\",\"config\":{}}"), 400,
                "invalid_auth_method");
        refused(send("PUT", "/v1/acl/binding-rule", "{\"authMethod\":\"workloads\",\"selector\":\"value.a != \\\"b\\\"\","
                + "\"bindType\":\"service\",\"bindName\":\"x\"}"), 400, "invalid_binding_rule");
        refused(send("PUT", "/v1/acl/binding-rule", "{\"authMethod\":\"absent\",\"bindType\":\"service\","
                + "\"bindName\":\"x\"}"), 404, "auth_method_not_found");
        refused(send("PUT", "/v1/acl/binding-rule", "{\"authMethod\":\"workloads\",\"bindType\":\"group\","
                + "\"bindName\":\"x\"}"), 400, "invalid_binding_rule");
        refused(send("DELETE", "/v1/acl/auth-method/absent", null), 404, "auth_method_not_found");
    }

    /**
     * Code defects list, item 4: with ACLs disabled every other ACL route answers 401 {@code acl_disabled}, but these
     * answered, and a login minted a token on a cluster that enforces none.
     */
    @Test
    void withAclsDisabledEveryAuthMethodBindingRuleLoginAndLogoutRouteAnswersAclDisabled() throws Exception {
        start(false);
        String key = publicKeyPem();

        refused(send("PUT", "/v1/acl/auth-method", methodBody("workloads", key)), 401, "acl_disabled");
        refused(send("GET", "/v1/acl/auth-methods", null), 401, "acl_disabled");
        refused(send("GET", "/v1/acl/auth-method/workloads", null), 401, "acl_disabled");
        refused(send("DELETE", "/v1/acl/auth-method/workloads", null), 401, "acl_disabled");
        refused(send("PUT", "/v1/acl/binding-rule", "{\"authMethod\":\"workloads\",\"bindType\":\"service\","
                + "\"bindName\":\"x\"}"), 401, "acl_disabled");
        refused(send("GET", "/v1/acl/binding-rules", null), 401, "acl_disabled");
        refused(send("POST", "/v1/acl/login", "{\"authMethod\":\"workloads\",\"bearerToken\":\"jwt\"}"), 401,
                "acl_disabled");
        refused(send("POST", "/v1/acl/logout", null, "X-Qraft-Token", "secret"), 401, "acl_disabled");
    }

    @Test
    void aclsNeedAclWriteToChangeAndAclReadToRead() throws Exception {
        start(true);
        String writer = token("{\"acl\":\"write\"}");
        String reader = token("{\"acl\":\"read\"}");
        String key = publicKeyPem();

        refused(send("PUT", "/v1/acl/auth-method", methodBody("workloads", key), "X-Qraft-Token", reader), 403,
                "permission_denied");
        ok(send("PUT", "/v1/acl/auth-method", methodBody("workloads", key), "X-Qraft-Token", writer));
        assertFalse(names(ok(send("GET", "/v1/acl/auth-methods", null, "X-Qraft-Token", reader)), "name").isEmpty());
        refused(send("GET", "/v1/acl/auth-methods", null), 403, "permission_denied");
    }

    private static List<String> names(JsonNode list, String field) {
        List<String> names = new java.util.ArrayList<>();
        list.forEach(item -> names.add(item.path(field).asText()));
        return names;
    }

    private void submit(RaftCommand command) throws Exception {
        assertEquals(RaftCommandResult.Success.class, node.submitCommand(command).get(10, TimeUnit.SECONDS).getClass());
    }

    private String token(String rules) throws Exception {
        String policy = UUID.randomUUID().toString();
        submit(AclCommand.createPolicy(new AclPolicy(policy, "p-" + policy.substring(0, 8), "",
                AclRulesJson.parse(rules))));
        String secret = UUID.randomUUID().toString();
        submit(AclCommand.createToken(new AclToken(UUID.randomUUID().toString(), AclSecrets.hash(secret), "",
                List.of(policy), List.of(), List.of(), List.of(), Instant.now(), null, false)));
        return secret;
    }
}
