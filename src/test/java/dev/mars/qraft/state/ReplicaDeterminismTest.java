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

package dev.mars.qraft.state;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.mars.qraft.common.acl.AclAccess;
import dev.mars.qraft.common.acl.AclResource;
import dev.mars.qraft.common.acl.AclRule;
import dev.mars.qraft.common.acl.AclRules;
import dev.mars.qraft.raft.RaftCommandResult;
import dev.mars.qraft.state.acl.AclBuiltins;
import dev.mars.qraft.state.acl.AclPolicy;
import dev.mars.qraft.state.acl.AclRole;
import dev.mars.qraft.state.acl.AclSecrets;
import dev.mars.qraft.state.acl.AclToken;
import dev.mars.qraft.state.catalog.ServiceKey;
import dev.mars.qraft.common.Node;
import dev.mars.qraft.common.NodeStatus;
import dev.mars.qraft.state.catalog.HealthObservation;
import dev.mars.qraft.state.catalog.ServiceCheckId;
import dev.mars.qraft.state.catalog.ServiceHealth;
import dev.mars.qraft.state.catalog.ServiceInstance;
import dev.mars.qraft.raft.RaftCommand;
import dev.mars.qraft.raft.grpc.NodeCommandProto;
import dev.mars.qraft.raft.grpc.NodeCommandType;
import dev.mars.qraft.testing.RaftTestCommandsHelper;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Tests that replicated state depends only on the committed log: a command decoded from the log, or
 * re-encoded for a lagging follower, reproduces the state of the original; decoding does not read the
 * clock; snapshots are byte-for-byte reproducible; readers and command objects cannot alias replicated
 * state; and a registration cannot claim server-owned lifecycle state or times.
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2026-09-26
 * @version 1.0
 */
class ReplicaDeterminismTest {
    private static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules();
    private static final Instant NANOS = Instant.parse("2026-09-26T12:00:00.123456789Z");

    private final ProtobufRaftCommandCodec codec = new ProtobufRaftCommandCodec();

    @Test
    void anEntryReEncodedForALaggingFollowerDecodesToTheSameState() throws Exception {
        QraftStateStore decoded = new QraftStateStore();
        QraftStateStore reEncoded = new QraftStateStore();

        for (RaftCommand command : edgeCaseLog()) {
            RaftCommand fromLog = codec.deserialize(codec.serialize(command));
            decoded.apply(fromLog);
            reEncoded.apply(codec.deserialize(codec.serialize(fromLog)));
        }

        assertEquals(snapshotText(decoded), snapshotText(reEncoded));
    }

    @Test
    void registrationDataSurvivesTheLogWithoutCorruption() throws Exception {
        Node original = nodeFromRequest();
        Node bare = Node.of("client-2", "", null, null, null);

        Node decoded = ((NodeCommand.Register) codec.deserialize(
                codec.serialize(NodeCommand.register(original, NANOS)))).node();
        Node decodedBare = ((NodeCommand.Register) codec.deserialize(
                codec.serialize(NodeCommand.register(bare, NANOS)))).node();

        assertEquals(original, decoded);
        assertEquals("", decoded.metadata().get("empty"), "an empty string stays empty");
        assertNull(decoded.region(), "an absent string stays absent");
        assertEquals(bare, decodedBare);
        assertEquals("", decodedBare.address());
        assertNull(decodedBare.datacenter());
        assertNull(decodedBare.registrationTime(), "decoding must not invent a time from the local clock");
    }

    @Test
    void decodingAnEntryDoesNotDependOnWhenItIsDecoded() throws Exception {
        byte[] withoutTimestamp = dev.mars.qraft.raft.grpc.RaftCommandMessage.newBuilder()
                .setNodeCommand(NodeCommandProto.newBuilder().setType(NodeCommandType.NODE_CMD_DEREGISTER)
                        .setName("client-1"))
                .build().toByteArray();

        NodeCommand first = (NodeCommand) codec.deserialize(withoutTimestamp);
        Thread.sleep(5);
        NodeCommand second = (NodeCommand) codec.deserialize(withoutTimestamp);

        assertEquals(first, second, "replaying an entry must not read the replaying node's clock");
        assertEquals(Instant.EPOCH, first.timestamp());
    }

    @Test
    void anUnreadableCheckDeclarationCannotPartiallyReplaceTheLiveReplica() {
        QraftStateStore store = new QraftStateStore();
        store.apply(NodeCommand.register(Node.of("kept", "10.0.0.1", null, null, Map.of()), NANOS));
        store.setLastAppliedIndex(17);
        byte[] before = store.takeSnapshot();
        byte[] invalid = """
                {"nodes":{},"heartbeatSequences":{},"services":[],"declaredChecks":[null],"lastAppliedIndex":24}
                """.getBytes(StandardCharsets.UTF_8);

        assertAll(
                () -> assertThrows(IllegalStateException.class, () -> store.restoreSnapshot(invalid)),
                () -> assertEquals(17, store.getLastAppliedIndex()),
                () -> assertArrayEquals(before, store.takeSnapshot(), "the rejected restore must leave all tables intact"));
    }

    @Test
    void snapshotsAreByteForByteReproducibleAndRoundTripExactly() throws Exception {
        QraftStateStore store = new QraftStateStore();
        List<RaftCommand> log = new ArrayList<>(edgeCaseLog());
        // Twenty nodes in reverse order: the store holds them in a map whose iteration order is randomised per
        // JVM, so only an explicitly ordered writer produces sorted keys.
        for (char suffix = 't'; suffix >= 'a'; suffix--) {
            log.add(NodeCommand.register(Node.of("order-" + suffix, "10.0.0.2", null, null, null), NANOS));
        }
        log.forEach(command -> store.apply(codec.deserialize(codec.serialize(command))));

        byte[] snapshot = store.takeSnapshot();
        QraftStateStore restored = new QraftStateStore();
        restored.restoreSnapshot(snapshot);

        assertEquals(new String(snapshot, StandardCharsets.UTF_8), snapshotText(restored));
        for (String map : List.of("nodes")) {
            JsonNode entries = JSON.readTree(snapshot).get(map);
            List<String> order = new ArrayList<>();
            entries.fieldNames().forEachRemaining(order::add);
            assertEquals(true, order.size() >= 20, map + " holds the ordering fixture");
            assertEquals(order.stream().sorted().toList(), order, map + " entries are written in key order");
        }
    }

    @Test
    void readersCannotChangeReplicatedState() throws Exception {
        QraftStateStore store = new QraftStateStore();
        store.apply(NodeCommand.register(nodeFromRequest(), NANOS));
        String before = snapshotText(store);

        Node found = store.findNode("client-1").orElseThrow();
        assertThrows(UnsupportedOperationException.class, () -> found.metadata().put("injected", "yes"));
        assertThrows(UnsupportedOperationException.class, () -> store.getNodes().put("injected", found));
        assertThrows(UnsupportedOperationException.class, () -> store.getNodes().remove("client-1"));
        // A changed node is another value: the one the store holds stays as it was.
        assertEquals(NodeStatus.UNREACHABLE, found.withStatus(NodeStatus.UNREACHABLE).status());
        assertEquals("yes", found.withMetadata("injected", "yes").metadata().get("injected"));

        assertEquals(before, snapshotText(store));
        assertEquals(found, store.findNode("client-1").orElseThrow());
    }

    @Test
    void theCatalogIsExposedOnlyThroughAReadOnlyView() throws Exception {
        QraftStateStore store = new QraftStateStore();
        store.apply(CatalogCommand.register(new ServiceInstance("web", "web", "client-1", "127.0.0.1", 8080,
                List.of(), Map.of(), ServiceHealth.UNKNOWN)));
        Object view = store.getServiceCatalog();

        assertEquals(false, view instanceof dev.mars.qraft.state.catalog.ServiceCatalog,
                "callers cannot reach the mutable catalog, even by casting");
        Set<String> mutators = Set.of("register", "deregister", "deregisterLegacy", "setHealth", "replaceAll", "clear");
        for (java.lang.reflect.Method method : view.getClass().getMethods()) {
            assertEquals(false, mutators.contains(method.getName()), "the view exposes " + method.getName());
        }
        assertEquals(1, store.getServiceCatalog().instances(ServiceKey.inDefaultScope("web")).size());
    }

    @Test
    void commandObjectsAreNotAliasedIntoReplicatedState() throws Exception {
        QraftStateStore store = new QraftStateStore();
        Map<String, String> metadata = new HashMap<>(Map.of("rack", "r7"));
        store.apply(NodeCommand.register(Node.of("client-1", "10.0.0.1", "dc-1", null, metadata), NANOS));
        String before = snapshotText(store);

        metadata.put("mutated", "yes");

        assertEquals(before, snapshotText(store), "a retained command object must not share state with the store");
    }

    @Test
    void registrationCannotClaimServerOwnedLifecycleStateOrTimes() throws Exception {
        QraftStateStore store = new QraftStateStore();

        store.apply(NodeCommand.register(nodeFromRequest(), NANOS));

        Node stored = store.findNode("client-1").orElseThrow();
        assertEquals(NodeStatus.REGISTERING, stored.status(), "the client claimed UNREACHABLE");
        assertEquals(Instant.parse("2026-09-26T12:00:00.123Z"), stored.registrationTime());
        assertNull(stored.lastHeartbeat(), "the client claimed a heartbeat time");
    }

    @Test
    void aBlankRegistrationIdMeansNoRegistrationCheckOnEveryReplica() {
        NodeCommand.Heartbeat heartbeat = (NodeCommand.Heartbeat) NodeCommand.heartbeat(
                "client-1", null, NANOS, 1, " ");

        assertNull(heartbeat.registrationId());
    }

    /** Commands with the edge values that reach the log from real requests. */
    private List<RaftCommand> edgeCaseLog() throws Exception {
        List<RaftCommand> log = new ArrayList<>();
        log.add(NodeCommand.register(nodeFromRequest(), NANOS));
        log.add(NodeCommand.heartbeat("client-1", null, NANOS.plusSeconds(1), 1, ""));
        log.add(NodeCommand.heartbeat("client-1", NodeStatus.UNREACHABLE, NANOS.plusSeconds(2), 2, null));
        log.add(NodeCommand.register(Node.of("client-2", null, null, null, null), NANOS));
        ServiceInstance web = new ServiceInstance("web", "web", "client-1", "127.0.0.1", 8080,
                List.of("b", "a"), Map.of("zone", "a", "tier", ""), ServiceHealth.UNKNOWN,
                "tenant-a", "default", "", "eu-west", false);
        log.add(CatalogCommand.register(web, List.of("ttl", "http")));
        log.add(CatalogCommand.observe(new HealthObservation(new ServiceCheckId(web.identity(), "ttl"),
                ServiceHealth.WARNING, 3, NANOS, 30_000, false, "", 60_000), NANOS));
        log.add(CatalogCommand.expire(new ServiceCheckId(web.identity(), "ttl"), 3,
                Instant.parse("2026-09-26T12:00:30.123Z"), false));
        log.add(NodeCommand.expire("client-2", NANOS, false, NANOS));
        log.add(RaftTestCommandsHelper.put("key", ""));
        log.add(RaftTestCommandsHelper.put("other", "value"));
        log.add(RaftTestCommandsHelper.delete("other"));
        return log;
    }

    /** A node as the HTTP API reads it from a registration, claiming a status and times it does not own. */
    private static Node nodeFromRequest() throws Exception {
        return JSON.readValue("""
                {"name":"client-1","address":"10.0.0.1","region":null,"datacenter":"dc-1",
                 "status":"unreachable","registrationTime":"2000-01-01T00:00:00Z",
                 "lastHeartbeat":"2000-01-01T00:00:01Z",
                 "metadata":{"qraft.registrationId":"reg-1","qraft.version":"1.0.0","empty":""}}
                """, Node.class);
    }

    @Test
    void takeoverRenameAndClaimDecideTheSameOnEveryReplicaAndAfterASnapshot() {
        List<RaftCommand> log = nodeIdentityLog();

        QraftStateStore replica = new QraftStateStore();
        List<String> decisions = new ArrayList<>();
        log.forEach(command -> decisions.add(outcome(replica.apply(codec.deserialize(codec.serialize(command))))));

        // A follower that installs a snapshot halfway, as a lagging one does, and applies the rest from the log.
        QraftStateStore leader = new QraftStateStore();
        QraftStateStore follower = new QraftStateStore();
        List<String> followerDecisions = new ArrayList<>();
        int half = log.size() / 2;
        for (RaftCommand command : log.subList(0, half)) {
            followerDecisions.add(outcome(leader.apply(codec.deserialize(codec.serialize(command)))));
        }
        follower.restoreSnapshot(leader.takeSnapshot());
        for (RaftCommand command : log.subList(half, log.size())) {
            followerDecisions.add(outcome(follower.apply(codec.deserialize(codec.serialize(command)))));
        }

        assertEquals(decisions, followerDecisions, "every replica decides each registration the same");
        assertEquals(snapshotText(replica), snapshotText(follower), "and ends with the same nodes, services and checks");
        assertEquals(List.of("CasMismatch", "CasMismatch", "Success", "CasMismatch"),
                List.of(decisions.get(3), decisions.get(8), decisions.get(10), decisions.get(11)),
                "the log refuses another ID and its write, takes over, and refuses the old ID");
        assertEquals(Set.of("web-1", "web-4", "api"), replica.getNodes().keySet());
    }

    /**
     * A log of node registrations under the node-identity rules: a refusal, a takeover of an unreachable holder, the
     * old ID refused, a claim of a node without an ID, a rename, a name refused regardless of case, and two
     * spellings of an ID-less node's name.
     */
    private static List<RaftCommand> nodeIdentityLog() {
        String a = "1b4e28ba-2fa1-4d2a-883f-0016d3cca427";
        String b = "9c5b94b1-35ad-49bb-b118-8e8fc24abf80";
        String c = "3f2504e0-4f89-41d3-9a0c-0305e82c3301";
        Instant registered = Instant.parse("2026-10-29T09:00:00Z");
        ServiceInstance onWeb1 = new ServiceInstance("api", "api", "web-1", "10.0.0.1", 8080, List.of(), Map.of(),
                ServiceHealth.UNKNOWN, "platform", "payments", "dc-1", "eu-west", true);
        ServiceInstance onWeb3 = new ServiceInstance("api", "api", "web-3", "10.0.0.3", 8080, List.of(), Map.of(),
                ServiceHealth.UNKNOWN, "platform", "payments", "dc-1", "eu-west", true);
        return List.of(
                NodeCommand.register(identified("web-1", a), registered),
                CatalogCommand.register(onWeb1, List.of("http"), a),
                CatalogCommand.observe(new HealthObservation(new ServiceCheckId(onWeb1.identity(), "http"),
                        ServiceHealth.PASSING, 1, registered, 30_000, true, "ok"), registered, a),
                NodeCommand.register(identified("web-1", b), registered),
                NodeCommand.register(identified("web-3", null), registered),
                CatalogCommand.register(onWeb3, List.of(), null),
                NodeCommand.register(identified("Api", null), registered),
                NodeCommand.register(identified("api", null), registered),
                CatalogCommand.register(onWeb1, List.of("http"), b),
                NodeCommand.expire("web-1", registered, false, registered.plusSeconds(30)),
                NodeCommand.register(identified("web-1", b), registered.plusSeconds(31)),
                NodeCommand.register(identified("web-1", a), registered.plusSeconds(32)),
                NodeCommand.register(identified("web-3", c), registered.plusSeconds(33)),
                NodeCommand.register(identified("web-4", c), registered.plusSeconds(34)),
                NodeCommand.register(identified("WEB-4", a), registered.plusSeconds(35)),
                CatalogCommand.register(onWeb1, List.of("http"), a));
    }

    @Test
    void aclCommandsDecideTheSameOnEveryReplicaAndAfterASnapshot() {
        List<RaftCommand> log = aclLog();

        QraftStateStore replica = new QraftStateStore();
        List<String> decisions = new ArrayList<>();
        log.forEach(command -> decisions.add(outcome(replica.apply(codec.deserialize(codec.serialize(command))))));

        QraftStateStore leader = new QraftStateStore();
        QraftStateStore follower = new QraftStateStore();
        List<String> followerDecisions = new ArrayList<>();
        int half = log.size() / 2;
        for (RaftCommand command : log.subList(0, half)) {
            followerDecisions.add(outcome(leader.apply(codec.deserialize(codec.serialize(command)))));
        }
        follower.restoreSnapshot(leader.takeSnapshot());
        for (RaftCommand command : log.subList(half, log.size())) {
            followerDecisions.add(outcome(follower.apply(codec.deserialize(codec.serialize(command)))));
        }

        assertEquals(decisions, followerDecisions, "every replica decides each ACL command the same");
        assertEquals(snapshotText(replica), snapshotText(follower), "and ends with the same ACL state");
        assertEquals(List.of("Success", "Success", "Success", "Success", "Refused", "Success", "Success", "Refused",
                "Success", "Success"), decisions);
    }

    @Test
    void twoCommandsInFlightCannotTogetherRemoveTheLastTokenHoldingAclWrite() {
        // Each deletion alone leaves the other token holding acl:write, so a leader that checked each against the
        // state it proposed from would accept both. The state machine checks each as it applies it.
        List<RaftCommand> log = new ArrayList<>(aclLog().subList(0, 3));
        log.add(AclCommand.deleteToken(ACL_ALICE));
        log.add(AclCommand.deleteToken(ACL_BOB));

        for (int restoreAt = 0; restoreAt <= log.size(); restoreAt++) {
            QraftStateStore before = new QraftStateStore();
            List<RaftCommandResult<?>> results = new ArrayList<>();
            for (RaftCommand command : log.subList(0, restoreAt)) {
                results.add(before.apply(codec.deserialize(codec.serialize(command))));
            }
            QraftStateStore replica = new QraftStateStore();
            replica.restoreSnapshot(before.takeSnapshot());
            for (RaftCommand command : log.subList(restoreAt, log.size())) {
                results.add(replica.apply(codec.deserialize(codec.serialize(command))));
            }

            assertEquals("Success", outcome(results.get(3)), "restored at " + restoreAt);
            assertEquals(new RaftCommandResult.Refused<>("acl_lockout",
                            "No token would hold acl:write without an expiry after this change, so it is refused"),
                    results.get(4), "restored at " + restoreAt);
            assertEquals(List.of(AclBuiltins.ANONYMOUS_TOKEN_ID, ACL_BOB),
                    replica.getAcl().tokens().stream().map(AclToken::accessorId).toList());
        }
    }

    @Test
    void aclStateIsWrittenToASnapshotInIdOrder() throws Exception {
        QraftStateStore store = new QraftStateStore();
        for (char suffix = 'f'; suffix >= 'a'; suffix--) {
            String id = "6ba7b81" + suffix + "-9dad-41d1-80b4-00c04fd430c8";
            store.apply(codec.deserialize(codec.serialize(AclCommand.createToken(new AclToken(id,
                    AclSecrets.hash("3f2504e" + suffix + "-4f89-41d3-9a0c-0305e82c3301"), "", List.of(), List.of(),
                    List.of(), List.of(), NANOS, null, false)))));
            store.apply(codec.deserialize(codec.serialize(AclCommand.createPolicy(
                    new AclPolicy(id, "policy-" + suffix, "", AclRules.EMPTY)))));
            store.apply(codec.deserialize(codec.serialize(AclCommand.createRole(
                    new AclRole(id, "role-" + suffix, "", List.of(id), List.of(), List.of())))));
        }

        byte[] snapshot = store.takeSnapshot();
        QraftStateStore restored = new QraftStateStore();
        restored.restoreSnapshot(snapshot);

        assertEquals(new String(snapshot, StandardCharsets.UTF_8), snapshotText(restored));
        for (String list : List.of("tokens", "policies", "roles")) {
            List<String> order = new ArrayList<>();
            JSON.readTree(snapshot).get("acl").get(list).forEach(entry ->
                    order.add(entry.has("accessorId") ? entry.get("accessorId").asText() : entry.get("id").asText()));
            assertEquals(true, order.size() >= 6, list + " holds the ordering fixture");
            assertEquals(order.stream().sorted().toList(), order, list + " are written in ID order");
        }
    }

    private static final String ACL_ALICE = "6ba7b810-9dad-41d1-80b4-00c04fd430c8";
    private static final String ACL_BOB = "6ba7b811-9dad-41d1-80b4-00c04fd430c8";

    /**
     * A log of ACL commands: a policy granting acl:write, two tokens holding it, a role, a refused bootstrap reset,
     * a policy deleted while linked, a lock-out refused, and expired tokens deleted.
     */
    private static List<RaftCommand> aclLog() {
        String writers = "1b4e28ba-2fa1-4d2a-883f-0016d3cca427";
        String team = "9c5b94b1-35ad-49bb-b118-8e8fc24abf80";
        String expiring = "6ba7b812-9dad-41d1-80b4-00c04fd430c8";
        Instant created = Instant.parse("2026-11-04T09:00:00Z");
        AclRules aclWrite = new AclRules(List.of(AclRule.single(AclResource.ACL, AclAccess.WRITE)));
        return List.of(
                AclCommand.createPolicy(new AclPolicy(writers, "acl-writers", "", aclWrite)),
                AclCommand.bootstrap(aclToken(ACL_ALICE, "3f2504e0-4f89-41d3-9a0c-0305e82c3301", created, null,
                        AclBuiltins.GLOBAL_MANAGEMENT_ID), 0),
                AclCommand.createToken(aclToken(ACL_BOB, "3f2504e1-4f89-41d3-9a0c-0305e82c3301", created, null, writers)),
                AclCommand.createRole(new AclRole(team, "team", "", List.of(writers), List.of(), List.of())),
                AclCommand.bootstrap(aclToken(expiring, "3f2504e2-4f89-41d3-9a0c-0305e82c3301", created, null), 5),
                AclCommand.createToken(aclToken(expiring, "3f2504e2-4f89-41d3-9a0c-0305e82c3301", created,
                        created.plus(java.time.Duration.ofHours(1)), AclBuiltins.GLOBAL_MANAGEMENT_ID)),
                AclCommand.deleteToken(ACL_ALICE),
                AclCommand.deletePolicy(writers),
                AclCommand.updatePolicy(new AclPolicy(writers, "Acl-Writers", "renamed", aclWrite)),
                AclCommand.deleteExpiredTokens(created.plus(java.time.Duration.ofHours(1)), List.of(expiring, ACL_BOB)));
    }

    private static AclToken aclToken(String accessor, String secret, Instant created, Instant expires,
                                     String... policies) {
        return new AclToken(accessor, AclSecrets.hash(secret), "", List.of(policies), List.of(), List.of(), List.of(),
                created, expires, false);
    }

    private static Node identified(String name, String id) {
        return Node.of(name, "10.0.0.1", "dc-1", "eu-west", Map.of()).withId(id);
    }

    private static String outcome(dev.mars.qraft.raft.RaftCommandResult<?> result) {
        return result.getClass().getSimpleName();
    }

    private static String snapshotText(QraftStateStore store) {
        return new String(store.takeSnapshot(), StandardCharsets.UTF_8);
    }
}
