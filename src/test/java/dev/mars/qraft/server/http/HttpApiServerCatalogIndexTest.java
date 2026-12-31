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
import dev.mars.qraft.common.async.RaftExecutorsFixture;
import dev.mars.qraft.raft.PeerlessTransportFixture;
import dev.mars.qraft.raft.RaftNode;
import dev.mars.qraft.raft.RaftNodeMode;
import dev.mars.qraft.server.ui.AdminUiConfig;
import dev.mars.qraft.state.ProtobufRaftCommandCodec;
import dev.mars.qraft.state.QraftStateStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests the indexes on the server's reads (catalog indexes list, Phase 1, decisions 2 and 4): a catalog read, a node's
 * services and a health read answer each instance's {@code createIndex} and {@code modifyIndex}, the latter moving when
 * the registration changes. A reviewed service write must still match its instance at application time.
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2026-11-08
 * @version 1.1
 */
class HttpApiServerCatalogIndexTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private RaftExecutorsFixture runtime;
    private RaftNode node;
    private QraftStateStore store;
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

    private HttpResponse<String> send(String method, String path, String body, String... headers) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .timeout(Duration.ofSeconds(10))
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(body));
        for (int i = 0; i < headers.length; i += 2) request.header(headers[i], headers[i + 1]);
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static String registration(int port) {
        return "{\"service\":{\"serviceId\":\"web-1\",\"serviceName\":\"web\",\"address\":\"127.0.0.1\",\"port\":"
                + port + "}}";
    }

    @BeforeEach
    void start() throws Exception {
        runtime = RaftExecutorsFixture.create();
        store = new QraftStateStore();
        node = RaftNode.builder().stateLoop(runtime.stateLoop()).blockingTasks(runtime.blockingTasks())
                .nodeId("index-node").clusterNodes(Set.of("index-node")).transport(new PeerlessTransportFixture())
                .stateMachine(store).commandCodec(new ProtobufRaftCommandCodec()).mode(RaftNodeMode.volatileMode())
                .electionTimeout(25).heartbeatInterval(10_000).build();
        node.start().get(10, TimeUnit.SECONDS);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!node.isLeader() && System.nanoTime() < deadline) Thread.sleep(10);
        assertTrue(node.isLeader());
        server = new HttpApiServer(0, node, store, Clock.systemUTC(), AdminUiConfig.disabled(), null);
        server.start().get(10, TimeUnit.SECONDS);
    }

    private HttpResponse<String> write(String route, String body) throws Exception {
        return send("PUT", "/v1/catalog/" + route, body, "X-Qraft-Node", "host-a");
    }

    private JsonNode instances() throws Exception {
        HttpResponse<String> response = send("GET", "/v1/catalog/service/web", null);
        assertEquals(200, response.statusCode(), response.body());
        return JSON.readTree(response.body());
    }

    private JsonNode publish(int port) throws Exception {
        HttpResponse<String> response = write("register", registration(port));
        assertEquals(200, response.statusCode(), response.body());
        JsonNode instance = instances().required(0);
        assertEquals(port, instance.required("port").asInt());
        return instance;
    }

    private static String atIndex(String body, long index) throws Exception {
        return JSON.readValue(body, ObjectNode.class).put("expectedModifyIndex", index).toString();
    }

    private static void conflict(HttpResponse<String> response) throws Exception {
        assertEquals(409, response.statusCode(), response.body());
        JsonNode refusal = JSON.readTree(response.body());
        assertEquals("service_conflict", refusal.required("code").asText());
        assertFalse(refusal.required("retryable").asBoolean());
    }

    @Test
    void twoEditsOfTheSameVersionCannotBothReplaceIt() throws Exception {
        long first = publish(8080).required("modifyIndex").asLong();
        HttpResponse<String> saved = write("register", atIndex(registration(9090), first));
        assertEquals(200, saved.statusCode(), saved.body());
        JsonNode current = instances().required(0);
        assertEquals(9090, current.required("port").asInt());
        assertTrue(current.required("modifyIndex").asLong() > first);
        conflict(write("register", atIndex(registration(8082), first)));
        assertEquals(current, instances().required(0));
    }

    @Test
    void aReviewSurvivesUnrelatedWritesAndAnIdenticalRegistration() throws Exception {
        long expected = publish(8080).required("modifyIndex").asLong();
        HttpResponse<String> other = send("PUT", "/v1/catalog/register", registration(9090), "X-Qraft-Node", "host-b");
        assertEquals(200, other.statusCode(), other.body());
        assertEquals(200, write("register", registration(8080)).statusCode());
        HttpResponse<String> updated = write("register", atIndex(registration(8082), expected));
        assertEquals(200, updated.statusCode(), updated.body());
        JsonNode held = instances();
        assertEquals(2, held.size());
        for (JsonNode instance : held) {
            assertEquals(instance.required("nodeId").asText().equals("host-a") ? 8082 : 9090,
                    instance.required("port").asInt());
        }
    }

    @Test
    void createOnlyDoesNotReplaceAnotherWritersRegistration() throws Exception {
        HttpResponse<String> created = write("register", atIndex(registration(8080), 0));
        assertEquals(200, created.statusCode(), created.body());
        JsonNode initial = instances().required(0);
        conflict(write("register", atIndex(registration(9090), 0)));
        assertEquals(initial, instances().required(0));
    }

    @Test
    void aStaleSaveCannotResurrectADeletedInstanceOrRemoveItsReplacement() throws Exception {
        long original = publish(8080).required("modifyIndex").asLong();
        String remove = atIndex("{\"serviceId\":\"web-1\"}", original);
        HttpResponse<String> deleted = write("deregister", remove);
        assertEquals(200, deleted.statusCode(), deleted.body());
        assertTrue(JSON.readTree(deleted.body()).required("deregistered").asBoolean());
        conflict(write("register", atIndex(registration(8082), original)));
        assertTrue(instances().isEmpty());
        JsonNode replacement = publish(8080);
        assertTrue(replacement.required("createIndex").asLong() > original);
        conflict(write("deregister", remove));
        assertEquals(replacement, instances().required(0));
    }

    @Test
    void aGuardedWriteCannotChangeTheNodeOrSilentlyDropAnInvalidCondition() throws Exception {
        JsonNode initial = publish(8080);
        for (String invalid : new String[]{"null", "-1", "1.5", "\"0\"", "true", "9223372036854775808"}) {
            String body = "{\"expectedModifyIndex\":" + invalid + "," + registration(8082).substring(1);
            assertEquals(400, write("register", body).statusCode(), invalid);
            assertEquals(400, write("deregister", "{\"serviceId\":\"web-1\",\"expectedModifyIndex\":"
                    + invalid + "}").statusCode(), invalid);
        }
        String combined = "{\"node\":{\"address\":\"10.0.0.5\"}," + registration(8082).substring(1);
        assertEquals(400, write("register", atIndex(combined, 0)).statusCode());
        long current = initial.required("modifyIndex").longValue();
        assertTrue(current > 0);
        assertEquals(400, write("deregister", atIndex("{}", current)).statusCode());
        assertEquals(400, write("deregister", atIndex("{\"serviceId\":\"web-1\",\"node\":\"host-a\"}",
                current)).statusCode());
        assertEquals(400, write("deregister", "{\"expectedModifyIndex\":0}").statusCode());
        assertEquals(400, write("deregister", "{\"serviceId\":\"web-1\",\"expectedModifyIndex\":0}").statusCode());
        assertEquals(initial, instances().required(0));
        assertTrue(store.findNode("host-a").isEmpty());
    }

    @Test
    void readsAnswerEachInstancesIndexesAndTheStatusItsAppliedIndex() throws Exception {

        assertEquals(200, send("PUT", "/v1/catalog/register", registration(8080), "X-Qraft-Node", "host-a").statusCode());
        JsonNode first = JSON.readTree(send("GET", "/v1/catalog/service/web", null).body()).get(0);
        long created = first.path("createIndex").asLong();
        assertTrue(created > 0, first.toString());
        assertEquals(created, first.path("modifyIndex").asLong());

        assertEquals(200, send("PUT", "/v1/catalog/register", registration(9090), "X-Qraft-Node", "host-a").statusCode());
        JsonNode changed = JSON.readTree(send("GET", "/v1/catalog/service/web", null).body()).get(0);
        assertEquals(created, changed.path("createIndex").asLong());
        assertTrue(changed.path("modifyIndex").asLong() > created);
        assertEquals(9090, changed.path("port").asInt(), "the instance's own fields are answered as before");

        JsonNode health = JSON.readTree(send("GET", "/v1/health/service/web", null).body()).get(0);
        assertEquals(changed.path("modifyIndex").asLong(), health.path("service").path("modifyIndex").asLong());
        JsonNode nodeServices = JSON.readTree(send("GET", "/v1/catalog/node-services/host-a", null).body());
        assertTrue(nodeServices.toString().contains("\"createIndex\":" + created), nodeServices.toString());

        HttpResponse<String> status = send("GET", "/raft/status", null);
        assertEquals(Long.toString(store.getLastAppliedIndex()), status.headers().firstValue("X-Qraft-Index")
                .orElseThrow(), "the status read answers its applied index");
    }
}
