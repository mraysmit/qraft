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

import dev.mars.qraft.common.NodeStatus;

import dev.mars.qraft.common.Node;


import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;
import dev.mars.qraft.state.catalog.ServiceHealth;
import dev.mars.qraft.state.catalog.HealthObservation;
import dev.mars.qraft.state.catalog.ServiceCheckId;
import dev.mars.qraft.state.catalog.ServiceInstance;
import dev.mars.qraft.state.catalog.ServiceInstanceId;
import dev.mars.qraft.raft.ConfigurationCommand;
import dev.mars.qraft.raft.RaftCommand;
import dev.mars.qraft.raft.grpc.CatalogCommandProto;
import dev.mars.qraft.raft.grpc.CatalogCommandType;
import dev.mars.qraft.raft.grpc.HealthExpiryCommandProto;
import dev.mars.qraft.raft.grpc.HealthObservationCommandProto;
import dev.mars.qraft.raft.RaftConfigurationCodec;
import dev.mars.qraft.raft.grpc.RaftCommandMessage;
import dev.mars.qraft.raft.grpc.PreciseLockTimeProto;
import dev.mars.qraft.state.kv.KvCommand;
import dev.mars.qraft.state.kv.KvCodec;
import dev.mars.qraft.state.session.SessionCommand;
import dev.mars.qraft.state.session.SessionCodec;
import dev.mars.qraft.raft.grpc.ServiceInstanceProto;
import dev.mars.qraft.raft.grpc.SystemMetadataCommandProto;
import dev.mars.qraft.raft.grpc.SystemMetadataCommandType;

import java.time.Instant;

/**
 * Facade for converting between Java command objects and Protobuf-encoded bytes.
 * Replaces Java serialization (ObjectOutputStream/ObjectInputStream) with
 * version-safe Protobuf encoding for Raft log entry command payloads.
 *
 * <p>Delegates to domain-specific codecs for supported {@link RaftCommand} subtypes:
 * <ul>
 *   <li>{@link NodeCodec} — {@link NodeCommand}, Node, NodeStatus</li>
 *   <li>{@link AclCodec} — {@link AclCommand}, with tokens, policies and roles</li>
 *   <li>Inline mapping — {@link RetiredMetadataCommand}, a stored write to the retired metadata map, via the
 *       SystemMetadata protobuf envelope it was stored in</li>
 * </ul>
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2025-02-15
 * @version 1.0
 */
public final class ProtobufCommandCodec {

    private ProtobufCommandCodec() {
        // Utility class — not instantiable
    }

    /**
     * Serialize a state machine command to Protobuf-encoded bytes.
     *
    * @param command the command object (one of the supported command types, or null for no-op)
     * @return Protobuf-encoded bytes as ByteString
     */
    public static ByteString serialize(RaftCommand command) {
        if (command == null) {
            // No-op entry: encode as empty RaftCommandMessage (no oneof field set)
            return RaftCommandMessage.getDefaultInstance().toByteString();
        }
        RaftCommandMessage raftMessage = switch (command) {
            case dev.mars.qraft.state.acl.AuthCommand cmd -> RaftCommandMessage.newBuilder()
                    .setAuthCommand(AuthCodec.toProto(cmd)).build();
            case dev.mars.qraft.state.tenancy.ScopedWrite cmd -> RaftCommandMessage.newBuilder()
                    .setScopedWrite(dev.mars.qraft.raft.grpc.ScopedWriteProto.newBuilder().setTenant(cmd.tenant())
                            .setNamespace(cmd.namespace()).setCommand(serialize(cmd.command()))).build();
            case NodeCommand cmd -> RaftCommandMessage.newBuilder()
                    .setNodeCommand(NodeCodec.toProto(cmd)).build();
            case RetiredMetadataCommand cmd -> RaftCommandMessage.newBuilder()
                    .setSystemMetadataCommand(toSystemMetadataProto(cmd)).build();
            case CatalogCommand cmd -> RaftCommandMessage.newBuilder()
                    .setCatalogCommand(toCatalogProto(cmd)).build();
            case ConfigurationCommand cmd -> RaftCommandMessage.newBuilder()
                    .setConfiguration(RaftConfigurationCodec.toProto(cmd.configuration())).build();
            case AclCommand cmd -> RaftCommandMessage.newBuilder().setAclCommand(AclCodec.toProto(cmd)).build();
            case dev.mars.qraft.state.tenancy.TenancyCommand cmd -> RaftCommandMessage.newBuilder()
                    .setTenancyCommand(dev.mars.qraft.state.tenancy.TenancyCodec.toProto(cmd)).build();
            case dev.mars.qraft.state.session.SessionCommand cmd -> RaftCommandMessage.newBuilder()
                    .setSessionCommand(dev.mars.qraft.state.session.SessionCodec.toProto(cmd)).build();
            case dev.mars.qraft.state.kv.KvCommand cmd -> RaftCommandMessage.newBuilder()
                    .setKvCommand(dev.mars.qraft.state.kv.KvCodec.toProto(cmd)).build();
                default -> throw new IllegalArgumentException(
                    "Unsupported RaftCommand type for protobuf codec: " + command.getClass().getName());
        };
        Instant at = switch (command) {
            case NodeCommand node -> node.invalidationTime();
            case SessionCommand.Destroy destroy -> destroy.at();
            case KvCommand.Lock lock -> lock.at();
            default -> null;
        };
        int remainder = at == null ? 0 : at.getNano() % 1_000_000;
        if (remainder == 0) return raftMessage.toByteString();
        PreciseLockTimeProto.Builder precise = PreciseLockTimeProto.newBuilder().setRemainderNs(remainder);
        switch (raftMessage.getCommandCase()) {
            case NODE_COMMAND -> precise.setNode(raftMessage.getNodeCommand());
            case SESSION_COMMAND -> precise.setDestroy(raftMessage.getSessionCommand().getDestroy());
            case KV_COMMAND -> precise.setAcquire(raftMessage.getKvCommand());
            default -> throw new IllegalStateException("No lock time on " + raftMessage.getCommandCase());
        }
        return RaftCommandMessage.newBuilder().setPreciseLockTime(precise).build().toByteString();
    }

    private static RaftCommand readPreciseTime(PreciseLockTimeProto precise) {
        int remainder = precise.getRemainderNs();
        if (remainder <= 0 || remainder >= 1_000_000) {
            throw new IllegalArgumentException("Invalid lock time remainder in nanoseconds: " + remainder);
        }
        return switch (precise.getOperationCase()) {
            case NODE -> NodeCodec.fromProto(precise.getNode(), remainder);
            case DESTROY -> SessionCodec.destroy(precise.getDestroy(), remainder);
            case ACQUIRE -> KvCodec.lock(precise.getAcquire(), remainder);
            case OPERATION_NOT_SET -> throw new IllegalArgumentException("Missing operation for precise lock time");
        };
    }

    /**
     * Deserialize Protobuf-encoded bytes back to a state machine command object.
     *
     * @param data Protobuf-encoded bytes
     * @return the deserialized command object, or null for no-op entries
     * @throws RuntimeException if the data cannot be parsed
     */
    public static RaftCommand deserialize(ByteString data) {
        try {
            RaftCommandMessage raftMessage = RaftCommandMessage.parseFrom(data);
            return switch (raftMessage.getCommandCase()) {
                case NODE_COMMAND -> NodeCodec.fromProto(raftMessage.getNodeCommand());
                case PRECISE_LOCK_TIME -> readPreciseTime(raftMessage.getPreciseLockTime());
                case AUTH_COMMAND -> AuthCodec.fromProto(raftMessage.getAuthCommand());
                case SCOPED_WRITE -> new dev.mars.qraft.state.tenancy.ScopedWrite(
                        raftMessage.getScopedWrite().getTenant(), raftMessage.getScopedWrite().getNamespace(),
                        deserialize(raftMessage.getScopedWrite().getCommand()));
                case SYSTEM_METADATA_COMMAND -> fromSystemMetadataProto(raftMessage.getSystemMetadataCommand());
                case CATALOG_COMMAND -> fromCatalogProto(raftMessage.getCatalogCommand());
                case CONFIGURATION -> new ConfigurationCommand(RaftConfigurationCodec.fromProto(raftMessage.getConfiguration()));
                case ACL_COMMAND -> AclCodec.fromProto(raftMessage.getAclCommand());
                case KV_COMMAND -> dev.mars.qraft.state.kv.KvCodec.fromProto(raftMessage.getKvCommand());
                case SESSION_COMMAND -> dev.mars.qraft.state.session.SessionCodec.fromProto(
                        raftMessage.getSessionCommand());
                case TENANCY_COMMAND -> dev.mars.qraft.state.tenancy.TenancyCodec.fromProto(
                        raftMessage.getTenancyCommand());
                case COMMAND_NOT_SET -> noOpOrRefused(raftMessage);
                default -> throw new IllegalArgumentException(
                        "Unsupported protobuf command case: " + raftMessage.getCommandCase());
            };
        } catch (InvalidProtocolBufferException e) {
            throw new RuntimeException("Failed to deserialize Protobuf command", e);
        }
    }

    /**
     * {@code null} for a no-op entry, which holds nothing. An entry that holds a field this server does not know holds
     * a command a newer server wrote, and is refused: reading it as a no-op would leave this server without a change
     * that every newer replica applied. A follower then refuses the append, and a recovering server stops, until it
     * is upgraded. Unknown fields inside a known command are still read past, as section 14.8 of the design allows.
     */
    private static RaftCommand noOpOrRefused(RaftCommandMessage message) {
        if (message.getUnknownFields().asMap().isEmpty()) return null;
        throw new IllegalArgumentException("Log entry holds a command this server does not know, in field "
                + message.getUnknownFields().asMap().keySet().iterator().next() + " of RaftCommandMessage: a newer"
                + " server wrote it, so upgrade this server before it applies the entry");
    }

    /** A stored write to the retired metadata map, encoded as it was stored. */
    private static SystemMetadataCommandProto toSystemMetadataProto(RetiredMetadataCommand cmd) {
        var builder = SystemMetadataCommandProto.newBuilder().setKey(cmd.key());
        return cmd.delete() ? builder.setType(SystemMetadataCommandType.SYSTEM_METADATA_CMD_DELETE).build()
                : builder.setType(SystemMetadataCommandType.SYSTEM_METADATA_CMD_SET).setValue(cmd.value()).build();
    }

    private static RetiredMetadataCommand fromSystemMetadataProto(SystemMetadataCommandProto proto) {
        return switch (proto.getType()) {
            case SYSTEM_METADATA_CMD_SET -> new RetiredMetadataCommand(false, proto.getKey(), proto.getValue());
            case SYSTEM_METADATA_CMD_DELETE -> new RetiredMetadataCommand(true, proto.getKey(), "");
            default -> throw new IllegalArgumentException("Unknown SystemMetadataCommandType: " + proto.getType());
        };
    }

    private static CatalogCommandProto toCatalogProto(CatalogCommand command) {
        var builder = CatalogCommandProto.newBuilder();
        return switch (command) {
            case CatalogCommand.Register register -> catalogEntry(builder
                    .setType(register.expectedModifyIndex() == null ? CatalogCommandType.CATALOG_CMD_REGISTER
                            : CatalogCommandType.CATALOG_CMD_REGISTER_CAS)
                    .setServiceId(register.instance().serviceId())
                    .setInstance(toServiceInstanceProto(register.instance()))
                    .setChecksDeclared(register.declaresChecks())
                    .addAllDeclaredCheckIds(register.declaresChecks() ? register.declaredCheckIds() : java.util.List.of()),
                    register.nodeUuid(), register.expectedModifyIndex());
            case CatalogCommand.Deregister deregister -> catalogEntry(builder
                    .setType(deregister.expectedModifyIndex() == null ? CatalogCommandType.CATALOG_CMD_DEREGISTER
                            : CatalogCommandType.CATALOG_CMD_DEREGISTER_CAS)
                    .setServiceId(deregister.serviceId())
                    .setNodeId(deregister.nodeId())
                    .setTenantId(deregister.tenantId())
                    .setNamespace(deregister.namespace()), deregister.nodeUuid(), deregister.expectedModifyIndex());
            case CatalogCommand.ObserveHealth observe -> catalogEntry(builder
                    .setType(CatalogCommandType.CATALOG_CMD_OBSERVE_HEALTH)
                    .setHealthObservation(toHealthObservationProto(observe)), observe.nodeUuid(), null);
            case CatalogCommand.ExpireHealth expire -> builder
                    .setType(CatalogCommandType.CATALOG_CMD_EXPIRE_HEALTH)
                    .setHealthExpiry(toHealthExpiryProto(expire))
                    .build();
        };
    }

    /** Preserve presence, including zero for a create-only registration. */
    private static CatalogCommandProto catalogEntry(CatalogCommandProto.Builder builder, String nodeUuid, Long expected) {
        if (nodeUuid != null) builder.setNodeUuid(nodeUuid);
        if (expected != null) builder.setExpectedModifyIndex(expected);
        return builder.build();
    }

    private static CatalogCommand fromCatalogProto(CatalogCommandProto proto) {
        String nodeUuid = proto.hasNodeUuid() ? proto.getNodeUuid() : null;
        boolean guarded = proto.getType() == CatalogCommandType.CATALOG_CMD_REGISTER_CAS
                || proto.getType() == CatalogCommandType.CATALOG_CMD_DEREGISTER_CAS;
        if (guarded != proto.hasExpectedModifyIndex()
                || (proto.getType() == CatalogCommandType.CATALOG_CMD_DEREGISTER_CAS && proto.getNodeId().isBlank())) {
            throw new IllegalArgumentException("Invalid catalog write condition");
        }
        Long expected = guarded ? proto.getExpectedModifyIndex() : null;
        return switch (proto.getType()) {
            case CATALOG_CMD_REGISTER, CATALOG_CMD_REGISTER_CAS -> CatalogCommand.register(
                    fromServiceInstanceProto(proto.getInstance()),
                    proto.getChecksDeclared() ? proto.getDeclaredCheckIdsList() : null, nodeUuid, expected);
            case CATALOG_CMD_DEREGISTER, CATALOG_CMD_DEREGISTER_CAS -> proto.getNodeId().isBlank()
                    ? CatalogCommand.deregister(proto.getServiceId())
                    : CatalogCommand.deregister(new dev.mars.qraft.state.catalog.ServiceInstanceId(
                            scopeOrDefault(proto.getTenantId()), scopeOrDefault(proto.getNamespace()),
                            proto.getNodeId(), proto.getServiceId()), nodeUuid, expected);
            case CATALOG_CMD_OBSERVE_HEALTH -> fromHealthObservationProto(proto.getHealthObservation(), nodeUuid);
            case CATALOG_CMD_EXPIRE_HEALTH -> fromHealthExpiryProto(proto.getHealthExpiry());
            default -> throw new IllegalArgumentException("Unknown CatalogCommandType: " + proto.getType());
        };
    }

    private static HealthObservationCommandProto toHealthObservationProto(
            CatalogCommand.ObserveHealth command) {
        HealthObservation observation = command.observation();
        ServiceCheckId check = observation.checkId();
        ServiceInstanceId service = check.serviceInstanceId();
        return HealthObservationCommandProto.newBuilder()
                .setTenantId(service.tenantId())
                .setNamespace(service.namespace())
                .setNodeId(service.nodeId())
                .setServiceId(service.serviceId())
                .setCheckId(check.checkId())
                .setStatus(observation.status().name())
                .setSequenceNumber(observation.sequenceNumber())
                .setObservedAtEpochMs(observation.observedAt().toEpochMilli())
                .setTtlMs(observation.ttlMillis())
                .setRequired(observation.required())
                .setOutput(observation.output())
                .setDeregisterAfterMs(observation.deregisterAfterMillis())
                .setAcceptedAtEpochMs(command.acceptedAt().toEpochMilli())
                .build();
    }

    private static CatalogCommand fromHealthObservationProto(HealthObservationCommandProto proto, String nodeUuid) {
        ServiceCheckId check = checkId(proto.getTenantId(), proto.getNamespace(),
                proto.getNodeId(), proto.getServiceId(), proto.getCheckId());
        HealthObservation observation = new HealthObservation(check,
                ServiceHealth.valueOf(proto.getStatus()), proto.getSequenceNumber(),
                Instant.ofEpochMilli(proto.getObservedAtEpochMs()), proto.getTtlMs(),
                proto.getRequired(), proto.getOutput(), proto.getDeregisterAfterMs());
        return CatalogCommand.observe(observation, Instant.ofEpochMilli(proto.getAcceptedAtEpochMs()), nodeUuid);
    }

    private static HealthExpiryCommandProto toHealthExpiryProto(CatalogCommand.ExpireHealth command) {
        ServiceCheckId check = command.checkId();
        ServiceInstanceId service = check.serviceInstanceId();
        return HealthExpiryCommandProto.newBuilder()
                .setTenantId(service.tenantId())
                .setNamespace(service.namespace())
                .setNodeId(service.nodeId())
                .setServiceId(service.serviceId())
                .setCheckId(check.checkId())
                .setExpectedSequenceNumber(command.expectedSequenceNumber())
                .setExpectedDeadlineEpochMs(command.expectedDeadline().toEpochMilli())
                .setDeregisterService(command.deregisterService())
                .build();
    }

    private static CatalogCommand fromHealthExpiryProto(HealthExpiryCommandProto proto) {
        return CatalogCommand.expire(checkId(proto.getTenantId(), proto.getNamespace(),
                        proto.getNodeId(), proto.getServiceId(), proto.getCheckId()),
                proto.getExpectedSequenceNumber(),
                Instant.ofEpochMilli(proto.getExpectedDeadlineEpochMs()),
                proto.getDeregisterService());
    }

    private static ServiceCheckId checkId(String tenantId, String namespace,
                                          String nodeId, String serviceId, String checkId) {
        return new ServiceCheckId(new ServiceInstanceId(scopeOrDefault(tenantId),
                scopeOrDefault(namespace), nodeId, serviceId), checkId);
    }

    private static ServiceInstanceProto toServiceInstanceProto(ServiceInstance instance) {
        return ServiceInstanceProto.newBuilder()
                .setServiceId(instance.serviceId())
                .setServiceName(instance.serviceName())
                .setNodeId(instance.nodeId())
                .setAddress(instance.address())
                .setPort(instance.port())
                .addAllTags(instance.tags())
                .putAllMetadata(instance.metadata())
                .setHealth(instance.health().name())
                .setTenantId(instance.tenantId())
                .setNamespace(instance.namespace())
                .setDatacenter(instance.datacenter())
                .setRegion(instance.region())
                .setEnabled(instance.enabled())
                .build();
    }

    private static ServiceInstance fromServiceInstanceProto(ServiceInstanceProto proto) {
        return new ServiceInstance(proto.getServiceId(), proto.getServiceName(), proto.getNodeId(),
                proto.getAddress(), proto.getPort(), proto.getTagsList(), proto.getMetadataMap(),
                ServiceHealth.valueOf(proto.getHealth()),
                scopeOrDefault(proto.getTenantId()), scopeOrDefault(proto.getNamespace()),
                proto.getDatacenter(), proto.getRegion(),
                !proto.hasEnabled() || proto.getEnabled());
    }

    private static String scopeOrDefault(String value) {
        return value == null || value.isBlank() ? ServiceInstance.DEFAULT_SCOPE : value;
    }
}
