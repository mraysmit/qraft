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

import dev.mars.qraft.raft.RaftCommand;
import dev.mars.qraft.state.catalog.HealthObservation;
import dev.mars.qraft.state.catalog.ServiceCheckId;
import dev.mars.qraft.state.catalog.ServiceInstance;
import dev.mars.qraft.state.catalog.ServiceInstanceId;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.TreeSet;

/**
 * Mutations applied to the replicated service catalog.
 *
 * <p>A registration, a deregistration and an observation that a client sends carry the client's node ID, or
 * {@code null} from a client without one. The servers refuse such a command when the node it names is
 * registered with another ID (client list decision 8), so a node that lost its name cannot change what the
 * node now holding it registered.
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2026-09-12
 * @version 1.0
 */
public sealed interface CatalogCommand extends RaftCommand
        permits CatalogCommand.Register, CatalogCommand.Deregister,
                CatalogCommand.ObserveHealth, CatalogCommand.ExpireHealth {

    /**
     * Registers or replaces an instance. {@code declaredCheckIds} lists the checks the registering
     * client will publish, sorted and distinct; replicated checks outside the list are pruned and later
     * observations for them are rejected. {@code null} means the registration declares nothing, as
     * older clients and log entries do, and existing checks are kept. An absent expected index allows an
     * unconditional write, zero requires absence and a positive index requires that exact registration.
     */
    record Register(ServiceInstance instance, List<String> declaredCheckIds, String nodeUuid, Long expectedModifyIndex)
            implements CatalogCommand {
        public Register(ServiceInstance instance, List<String> declaredCheckIds, String nodeUuid) {
            this(instance, declaredCheckIds, nodeUuid, null);
        }

        public Register {
            Objects.requireNonNull(instance, "instance");
            if (expectedModifyIndex != null && expectedModifyIndex < 0) {
                throw new IllegalArgumentException("expectedModifyIndex must be non-negative");
            }
            if (declaredCheckIds != null) {
                TreeSet<String> canonical = new TreeSet<>();
                for (String checkId : declaredCheckIds) {
                    if (checkId == null || checkId.isBlank()) {
                        throw new IllegalArgumentException("declared check identifiers must not be blank");
                    }
                    canonical.add(checkId);
                }
                declaredCheckIds = List.copyOf(canonical);
            }
        }

        public boolean declaresChecks() {
            return declaredCheckIds != null;
        }
    }

    record Deregister(String serviceId, String nodeId, String tenantId, String namespace, String nodeUuid,
                      Long expectedModifyIndex)
            implements CatalogCommand {
        public Deregister(String serviceId, String nodeId, String tenantId, String namespace, String nodeUuid) {
            this(serviceId, nodeId, tenantId, namespace, nodeUuid, null);
        }

        public Deregister {
            if (expectedModifyIndex != null && (expectedModifyIndex <= 0 || nodeId == null || nodeId.isBlank())) {
                throw new IllegalArgumentException("A guarded deregistration needs a node and a positive index");
            }
            if (serviceId == null || serviceId.isBlank()) {
                throw new IllegalArgumentException("serviceId must not be blank");
            }
        }

        public boolean isLegacy() {
            return nodeId == null || nodeId.isBlank();
        }

        public ServiceInstanceId identity() {
            if (isLegacy()) throw new IllegalStateException("Legacy deregistration has no composite identity");
            return new ServiceInstanceId(tenantId, namespace, nodeId, serviceId);
        }
    }

    record ObserveHealth(HealthObservation observation, Instant acceptedAt, String nodeUuid)
            implements CatalogCommand {
        public ObserveHealth {
            Objects.requireNonNull(observation, "observation");
            Objects.requireNonNull(acceptedAt, "acceptedAt");
            acceptedAt = Instant.ofEpochMilli(acceptedAt.toEpochMilli());
        }
    }

    record ExpireHealth(ServiceCheckId checkId, long expectedSequenceNumber,
                        Instant expectedDeadline, boolean deregisterService) implements CatalogCommand {
        public ExpireHealth {
            Objects.requireNonNull(checkId, "checkId");
            Objects.requireNonNull(expectedDeadline, "expectedDeadline");
            expectedDeadline = Instant.ofEpochMilli(expectedDeadline.toEpochMilli());
            if (expectedSequenceNumber < 1) {
                throw new IllegalArgumentException("expectedSequenceNumber must be positive");
            }
        }
    }

    static CatalogCommand register(ServiceInstance instance) {
        return register(instance, null, null);
    }

    static CatalogCommand register(ServiceInstance instance, Collection<String> declaredCheckIds) {
        return register(instance, Objects.requireNonNull(declaredCheckIds, "declaredCheckIds"), null);
    }

    /** A registration from the node with {@code nodeUuid}; {@code null} {@code declaredCheckIds} declares none. */
    static CatalogCommand register(ServiceInstance instance, Collection<String> declaredCheckIds, String nodeUuid) {
        return register(instance, declaredCheckIds, nodeUuid, null);
    }

    static CatalogCommand register(ServiceInstance instance, Collection<String> declaredCheckIds, String nodeUuid,
                                   Long expectedModifyIndex) {
        return new Register(instance, declaredCheckIds == null ? null : List.copyOf(declaredCheckIds), nodeUuid,
                expectedModifyIndex);
    }

    static CatalogCommand deregister(String serviceId) {
        return new Deregister(serviceId, "", "", "", null, null);
    }

    static CatalogCommand deregister(ServiceInstanceId identity) {
        return deregister(identity, null);
    }

    /** A deregistration from the node with {@code nodeUuid}. */
    static CatalogCommand deregister(ServiceInstanceId identity, String nodeUuid) {
        return deregister(identity, nodeUuid, null);
    }

    static CatalogCommand deregister(ServiceInstanceId identity, String nodeUuid, Long expectedModifyIndex) {
        Objects.requireNonNull(identity, "identity");
        return new Deregister(identity.serviceId(), identity.nodeId(),
                identity.tenantId(), identity.namespace(), nodeUuid, expectedModifyIndex);
    }

    static CatalogCommand observe(HealthObservation observation, Instant acceptedAt) {
        return observe(observation, acceptedAt, null);
    }

    /** An observation from the node with {@code nodeUuid}. */
    static CatalogCommand observe(HealthObservation observation, Instant acceptedAt, String nodeUuid) {
        return new ObserveHealth(observation, acceptedAt, nodeUuid);
    }

    static CatalogCommand expire(ServiceCheckId checkId, long expectedSequenceNumber,
                                 Instant expectedDeadline, boolean deregisterService) {
        return new ExpireHealth(checkId, expectedSequenceNumber, expectedDeadline, deregisterService);
    }
}
