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

import dev.mars.qraft.raft.grpc.CatalogCommandProto;
import dev.mars.qraft.raft.grpc.RaftCommandMessage;
import dev.mars.qraft.raft.grpc.ServiceInstanceProto;
import dev.mars.qraft.state.catalog.HealthObservation;
import dev.mars.qraft.state.catalog.ServiceCheckId;
import dev.mars.qraft.state.catalog.ServiceHealth;
import dev.mars.qraft.state.catalog.ServiceInstance;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static dev.mars.qraft.raft.grpc.CatalogCommandType.CATALOG_CMD_DEREGISTER;
import static dev.mars.qraft.raft.grpc.CatalogCommandType.CATALOG_CMD_DEREGISTER_CAS;
import static dev.mars.qraft.raft.grpc.CatalogCommandType.CATALOG_CMD_REGISTER;
import static dev.mars.qraft.raft.grpc.CatalogCommandType.CATALOG_CMD_REGISTER_CAS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Tests catalog command encoding round trips, legacy entry decoding, and rejection of corrupt payloads
 * and inconsistent write conditions before replay can change the catalog.
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2026-09-12
 * @version 1.0
 */
class CatalogCommandCodecTest {
    @Test
    void malformedChecksAndLegacyRemovalIdentitiesCannotSelectAnotherInstance() {
        ServiceInstance instance = new ServiceInstance("search-1", "search", "node-1", "10.0.0.4",
                9090, List.of(), Map.of(), ServiceHealth.PASSING);
        for (String invalid : new String[] {null, " "}) {
            assertThrows(IllegalArgumentException.class, () -> new CatalogCommand.Register(instance,
                    java.util.Collections.singletonList(invalid), null));
            assertThrows(IllegalArgumentException.class, () -> new CatalogCommand.Deregister(
                    invalid, "node-1", "tenant", "namespace", null));
            CatalogCommand.Deregister legacy = new CatalogCommand.Deregister("search-1", invalid,
                    "tenant", "namespace", null);
            assertThrows(IllegalStateException.class, legacy::identity);
        }
        ServiceCheckId check = new ServiceCheckId(instance.identity(), "http");
        assertThrows(IllegalArgumentException.class,
                () -> new CatalogCommand.ExpireHealth(check, 0, EXPIRY_DEADLINE, false));
    }

    // Fixed protocol timestamps make the serialized values deterministic. The deadline is
    // 45 seconds after acceptance, matching the observation's configured TTL.
    private static final Instant OBSERVED_AT = Instant.parse("2026-09-25T09:59:59Z");
    private static final Instant ACCEPTED_AT = Instant.parse("2026-09-25T10:00:00Z");
    private static final Instant EXPIRY_DEADLINE = Instant.parse("2026-09-25T10:00:45Z");

    private final ProtobufRaftCommandCodec codec = new ProtobufRaftCommandCodec();

    // Build old log entries independently of the current encoder. Neither type carried a condition.
    private static CatalogCommandProto.Builder registration() {
        return CatalogCommandProto.newBuilder().setType(CATALOG_CMD_REGISTER).setServiceId("search-1")
                .setInstance(ServiceInstanceProto.newBuilder().setServiceId("search-1").setServiceName("search")
                        .setNodeId("node-1").setAddress("10.0.0.4").setPort(9090).setHealth("PASSING"));
    }

    private static CatalogCommandProto.Builder deregistration() {
        return CatalogCommandProto.newBuilder().setType(CATALOG_CMD_DEREGISTER)
                .setServiceId("search-1").setNodeId("node-1");
    }

    private static CatalogCommandProto.Builder guardedRegistration() {
        return registration().setType(CATALOG_CMD_REGISTER_CAS).setExpectedModifyIndex(17);
    }

    private static CatalogCommandProto.Builder guardedRemoval() {
        return deregistration().setType(CATALOG_CMD_DEREGISTER_CAS).setExpectedModifyIndex(17);
    }

    private static byte[] entry(CatalogCommandProto.Builder command) {
        return RaftCommandMessage.newBuilder().setCatalogCommand(command).build().toByteArray();
    }

    @Test
    void replayDistinguishesAnAbsentConditionFromCreateOnlyZero() {
        ServiceInstance instance = new ServiceInstance("search-1", "search", "node-1", "10.0.0.4",
                9090, List.of(), Map.of(), ServiceHealth.PASSING);
        assertEquals(CatalogCommand.register(instance), codec.deserialize(entry(registration())));
        assertEquals(CatalogCommand.deregister(instance.identity()), codec.deserialize(entry(deregistration())));
        assertEquals(CatalogCommand.deregister("search-1"), codec.deserialize(entry(deregistration().clearNodeId())));
        assertEquals(CatalogCommand.register(instance, null, null, 0L),
                codec.deserialize(entry(guardedRegistration().setExpectedModifyIndex(0))));
        assertEquals(CatalogCommand.deregister(instance.identity(), null, 17L),
                codec.deserialize(entry(guardedRemoval())));
    }

    private static Stream<Arguments> invalidWriteConditions() {
        String inconsistent = "Invalid catalog write condition";
        String invalidRemoval = "A guarded deregistration needs a node and a positive index";
        return Stream.of(
                Arguments.of("guarded registration without index",
                        entry(guardedRegistration().clearExpectedModifyIndex()), inconsistent),
                Arguments.of("guarded removal without index",
                        entry(guardedRemoval().clearExpectedModifyIndex()), inconsistent),
                Arguments.of("legacy registration with zero index",
                        entry(registration().setExpectedModifyIndex(0)), inconsistent),
                Arguments.of("legacy removal with index", entry(deregistration().setExpectedModifyIndex(17)),
                        inconsistent),
                Arguments.of("guarded removal without node", entry(guardedRemoval().clearNodeId()), inconsistent),
                Arguments.of("guarded removal with blank node", entry(guardedRemoval().setNodeId(" ")), inconsistent),
                Arguments.of("negative registration index", entry(guardedRegistration().setExpectedModifyIndex(-1)),
                        "expectedModifyIndex must be non-negative"),
                Arguments.of("zero removal index", entry(guardedRemoval().setExpectedModifyIndex(0)), invalidRemoval),
                Arguments.of("negative removal index", entry(guardedRemoval().setExpectedModifyIndex(-1)),
                        invalidRemoval));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("invalidWriteConditions")
    void rejectsAnInconsistentWriteBeforeReplay(String scenario, byte[] bytes, String reason) {
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> codec.deserialize(bytes));
        assertEquals(reason, failure.getMessage(), scenario);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = " ")
    void aGuardedRemovalAlsoRequiresANodeWhenConstructedDirectly(String nodeId) {
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> new CatalogCommand.Deregister("search-1", nodeId, "default", "default", null, 17L));
        assertEquals("A guarded deregistration needs a node and a positive index", failure.getMessage());
    }

    @Test
    void roundTripsRegistrationAndDeregistration() {
        ServiceInstance instance = new ServiceInstance("search-1", "search", "node-1", "10.0.0.4",
                9090, List.of("primary"), Map.of("zone", "a"), ServiceHealth.WARNING,
                "tenant-a", "production", "dc-1", "eu-west", false);

        assertEquals(CatalogCommand.register(instance),
                codec.deserialize(codec.serialize(CatalogCommand.register(instance))));
        var identity = instance.identity();
        assertEquals(CatalogCommand.deregister(identity),
                codec.deserialize(codec.serialize(CatalogCommand.deregister(identity))));
        for (CatalogCommand guarded : List.of(CatalogCommand.register(instance, null, null, 0L),
                CatalogCommand.register(instance, List.of("http"), "node-uuid", 17L),
                CatalogCommand.deregister(identity, "node-uuid", 17L))) {
            assertEquals(guarded, codec.deserialize(codec.serialize(guarded)));
        }
    }

    @Test
    void aClientsRegistrationDeregistrationAndObservationCarryItsNodeId() {
        String nodeUuid = "1b4e28ba-2fa1-4d2a-883f-0016d3cca427";
        ServiceInstance instance = new ServiceInstance("search-1", "search", "node-1", "10.0.0.4",
                9090, List.of(), Map.of(), ServiceHealth.UNKNOWN, "tenant-a", "production", "dc-1", "eu-west", true);
        var observation = new HealthObservation(new ServiceCheckId(instance.identity(), "http"),
                ServiceHealth.PASSING, 1, OBSERVED_AT, 30_000, true, "ok");

        for (CatalogCommand command : List.of(
                CatalogCommand.register(instance, List.of("http"), nodeUuid),
                CatalogCommand.register(instance, null, nodeUuid),
                CatalogCommand.deregister(instance.identity(), nodeUuid),
                CatalogCommand.observe(observation, ACCEPTED_AT, nodeUuid))) {
            assertEquals(command, codec.deserialize(codec.serialize(command)), command.toString());
        }
    }

    @Test
    void roundTripsHealthObservationAndExpiryWithoutRenumberingCatalogCommands() {
        var checkId = new ServiceCheckId(
                new dev.mars.qraft.state.catalog.ServiceInstanceId(
                        "tenant-a", "production", "node-1", "search-1"), "http");
        var observation = new HealthObservation(checkId, ServiceHealth.WARNING, 9,
                OBSERVED_AT, 45_000, true, "slow response");
        var observe = CatalogCommand.observe(observation, ACCEPTED_AT);
        var expire = CatalogCommand.expire(checkId, 9, EXPIRY_DEADLINE, true);

        assertEquals(observe, codec.deserialize(codec.serialize(observe)));
        assertEquals(expire, codec.deserialize(codec.serialize(expire)));

        // Protobuf enum numbers are part of the persisted Raft wire format. Renumbering
        // these command types would make previously written log entries decode incorrectly.
        assertEquals(3, dev.mars.qraft.raft.grpc.CatalogCommandType.CATALOG_CMD_OBSERVE_HEALTH_VALUE);
        assertEquals(4, dev.mars.qraft.raft.grpc.CatalogCommandType.CATALOG_CMD_EXPIRE_HEALTH_VALUE);
    }

    @Test
    void roundTripsTheDeregistrationDelayAndDecodesOlderObservationsAsNever() throws Exception {
        var checkId = new ServiceCheckId(
                new dev.mars.qraft.state.catalog.ServiceInstanceId(
                        "tenant-a", "production", "node-1", "search-1"), "ttl");
        var observe = CatalogCommand.observe(new HealthObservation(checkId, ServiceHealth.PASSING, 3,
                OBSERVED_AT, 45_000, true, "", 120_000), ACCEPTED_AT);

        assertEquals(observe, codec.deserialize(codec.serialize(observe)));

        // An entry written before the field existed carries no deregistration delay.
        var olderEntry = RaftCommandMessage.parseFrom(codec.serialize(observe))
                .toBuilder();
        olderEntry.getCatalogCommandBuilder().getHealthObservationBuilder().clearDeregisterAfterMs();
        var decoded = (CatalogCommand.ObserveHealth) codec.deserialize(olderEntry.build().toByteArray());
        assertEquals(0, decoded.observation().deregisterAfterMillis());
    }

    @Test
    void distinguishesDeclaredEmptyCheckListsFromUndeclaredRegistrations() {
        ServiceInstance instance = new ServiceInstance("search-1", "search", "node-1", "10.0.0.4",
                9090, List.of(), Map.of(), ServiceHealth.UNKNOWN,
                "tenant-a", "production", "dc-1", "eu-west", true);

        var declared = CatalogCommand.register(instance, List.of("tcp", "http", "tcp"));
        var declaredNone = CatalogCommand.register(instance, List.of());
        var undeclared = CatalogCommand.register(instance);

        assertEquals(List.of("http", "tcp"), ((CatalogCommand.Register) declared).declaredCheckIds(),
                "declared identifiers are sorted and distinct so replicas encode them identically");
        assertEquals(declared, codec.deserialize(codec.serialize(declared)));
        assertEquals(declaredNone, codec.deserialize(codec.serialize(declaredNone)));
        assertEquals(undeclared, codec.deserialize(codec.serialize(undeclared)));
        assertEquals(null, ((CatalogCommand.Register) undeclared).declaredCheckIds());
    }

    @Test
    void readsLegacyJsonDistributedStateEntries() {
        byte[] legacy = "{\"type\":\"PUT\",\"key\":\"key\",\"value\":\"value\"}"
                .getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] removal = "{\"type\":\"DELETE\",\"key\":\"key\",\"value\":null}"
                .getBytes(java.nio.charset.StandardCharsets.UTF_8);

        // The metadata map is retired, so its stored writes decode to a no-op (defects before release, item 5).
        assertEquals(new RetiredMetadataCommand(false, "key", "value"), codec.deserialize(legacy));
        assertEquals(new RetiredMetadataCommand(true, "key", ""), codec.deserialize(removal));
    }

    @Test
    void rejectsCorruptAndIncompleteCatalogPayloads() {
        RuntimeException corrupt = assertThrows(RuntimeException.class,
                () -> codec.deserialize(new byte[]{99, 111, 114, 114, 117, 112, 116}));
        assertEquals("Failed to deserialize Protobuf command", corrupt.getMessage());
        assertInstanceOf(com.google.protobuf.InvalidProtocolBufferException.class, corrupt.getCause());

        var incomplete = entry(CatalogCommandProto.newBuilder().setType(CATALOG_CMD_REGISTER));
        assertThrows(IllegalArgumentException.class, () -> codec.deserialize(incomplete));
    }
}
