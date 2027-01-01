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

package dev.mars.qraft.raft;

import dev.mars.qraft.common.async.RaftExecutorsFixture;
import dev.mars.qraft.raft.grpc.VoteRequest;
import dev.mars.qraft.state.QraftStateStore;
import io.grpc.ConnectivityState;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;

import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests the keepalive of {@link GrpcRaftTransport}'s connections against a live {@link GrpcRaftServer}: a connection
 * that stops answering without a reset is closed and the peer is reached on a new one, as Consul's Raft transport
 * drops a connection whose call failed, and the server accepts the transport's pings on an idle connection instead
 * of refusing them as too many. Keepalive runs on real time, at least ten seconds a ping, so these tests are slow.
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2026-10-28
 * @version 1.0
 */
@Tag("slow")
@Execution(ExecutionMode.SAME_THREAD)
class GrpcRaftKeepaliveTest {

    private RaftExecutorsFixture runtime;
    private ManualRaftClusterFixture cluster;
    private GrpcRaftServer targetServer;
    private int targetPort;
    private GrpcRaftTransport transport;

    @BeforeEach
    void setUp() throws Exception {
        runtime = RaftExecutorsFixture.create();
        cluster = new ManualRaftClusterFixture(runtime);
        // On manual timers the target stays a follower until a request changes that, so it grants every vote below.
        RaftNode target = cluster.add(cluster.builder("target", Set.of("target"),
                new InMemoryTransportSimulatorFixture("target"), new QraftStateStore(), RaftNodeMode.volatileMode()));
        ManualRaftClusterFixture.await(target.start());
        targetServer = new GrpcRaftServer(runtime.blockingTasks(), 0, target);
        targetServer.start().get(10, TimeUnit.SECONDS);
        targetPort = targetServer.port();
    }

    @AfterEach
    void tearDown() throws Exception {
        try {
            if (transport != null) transport.stop();
        } finally {
            try {
                if (targetServer != null) targetServer.stop().get(10, TimeUnit.SECONDS);
            } finally {
                try {
                    if (cluster != null) cluster.close();
                } finally {
                    if (runtime != null) runtime.close().get(10, TimeUnit.SECONDS);
                }
            }
        }
    }

    @Test
    void aConnectionThatStopsAnsweringIsClosedAndThePeerIsReachedOnANewOne() throws Exception {
        try (GrpcLinkFixture relay = new GrpcLinkFixture(targetPort)) {
            transport = new GrpcRaftTransport(runtime.stateLoop(), "client",
                    Map.of("target", "127.0.0.1:" + relay.port()), 10, 1000, Duration.ofSeconds(1), Duration.ofSeconds(1));
            assertTrue(answered(), "the peer answers through the relay");

            relay.silenceOpenConnections();

            // Each call on the silent connection ends at its deadline. A ping finds no answer either, so the connection
            // is closed, and a later call dials the peer again: ten seconds before the ping, one for its answer.
            await().atMost(Duration.ofSeconds(40)).pollInterval(Duration.ofMillis(200)).until(this::answered);
            assertEquals(2, relay.connectionsAccepted(), "the peer was reached on a second connection");
        }
    }

    @Test
    void theServerAcceptsTheTransportsKeepalivePingsOnAnIdleConnection() throws Exception {
        transport = new GrpcRaftTransport(runtime.stateLoop(), "client", Map.of("target", "127.0.0.1:" + targetPort));
        assertTrue(answered());

        // A server that refused the pings would close the connection with too_many_pings after the third, at about
        // thirty seconds, and the channel would go idle.
        await().during(Duration.ofSeconds(35)).atMost(Duration.ofSeconds(45))
                .until(() -> transport.connectionState("target") == ConnectivityState.READY);
    }

    /** Whether a vote request is answered within five seconds; a failed one is not. */
    private boolean answered() throws Exception {
        VoteRequest vote = VoteRequest.newBuilder()
                .setTerm(1).setCandidateId("client").setLastLogIndex(1).setLastLogTerm(0).build();
        try {
            return transport.sendVoteRequest("target", vote).get(5, TimeUnit.SECONDS).getVoteGranted();
        } catch (ExecutionException failed) {
            return false;
        }
    }
}
