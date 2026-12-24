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

import com.fasterxml.jackson.databind.JsonNode;
import dev.mars.qraft.testing.fault.ExpectedDockerErrorsHelper;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.testcontainers.containers.ComposeContainer;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static dev.mars.qraft.raft.AdminUiBrowserFixture.MANAGEMENT;
import static dev.mars.qraft.raft.AdminUiBrowserFixture.WAIT;
import static dev.mars.qraft.raft.AdminUiBrowserFixture.name;
import static dev.mars.qraft.raft.AdminUiBrowserFixture.status;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The administrative interface through a leader change: served by a follower, it shows the leader; the leader's
 * container is stopped; the interface shows the leader the others elect, and a key created through it commits; then
 * the stopped server is removed through Raft Members. A partition between the surviving voters prevents a policy
 * creation until the operator submits it again after the partition heals. Finally the leader removes itself and
 * the page on that server reports the removal. Stopping and isolating servers leaves
 * their peers unable to reach them, the errors this class declares. The journeys of
 * {@link DockerAdminUiBrowserTest} leave their cluster whole, so this one has a cluster of its own (interface browser
 * journeys task list, decision 2).
 *
 * <p>Requires Docker. Excluded from the default build; run with
 * {@code mvn test -Dgroups=docker -Dtest.excludedGroups=}. Add {@code -Dqraft.browser=headed} to watch it in a Chrome
 * window on this machine.
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2026-12-13
 * @version 1.3
 */
@Tag("docker")
@Timeout(value = 10, unit = TimeUnit.MINUTES)
@ExpectedDockerErrorsHelper({
        // A stopped or partitioned server is unreachable and its name no longer resolves.
        dev.mars.qraft.testing.fault.IntentionalErrorFixture.RAFT_PEER_UNREACHABLE,
        dev.mars.qraft.testing.fault.IntentionalErrorFixture.RAFT_PEER_NAME_UNRESOLVED,
        // The new leader compacts its log past the stopped server's next entry and sends it a snapshot, until the
        // journey removes it: the first chunk waits out its deadline on the connection the stopped container left
        // silent, and each retry finds the connection gone or the name unresolved. A run on 2026-12-14 removed the
        // server 2 s before the first chunk's deadline, so whether these appear depends on how soon the removal comes.
        dev.mars.qraft.testing.fault.IntentionalErrorFixture.RAFT_SNAPSHOT_CHUNK_UNANSWERED,
        dev.mars.qraft.testing.fault.IntentionalErrorFixture.RAFT_SNAPSHOT_TRANSFER_INTERRUPTED
})
class DockerAdminUiFailoverBrowserTest {
    private static final List<String> SERVERS = List.of("server1", "server2", "server3");

    private static ComposeContainer cluster;
    private static AdminUiBrowserFixture browser;

    /**
     * Its own cluster with access control on, and a browser. Starting three servers, waiting for the
     * management token and starting a Chromium container takes longer than the 15 s junit-platform.properties gives a
     * lifecycle method: a run on 2026-12-13 was cut off at 15 s while the browser container started.
     */
    @BeforeAll
    @Timeout(value = 3, unit = TimeUnit.MINUTES)
    static void start() {
        cluster = SharedDockerClusterFixture.startIsolatedThreeNodeAclCluster();
        browser = new AdminUiBrowserFixture(cluster);
    }

    /** Stopping the browser and the cluster, and capturing their logs, as long as starting them may take. */
    @AfterAll
    @Timeout(value = 3, unit = TimeUnit.MINUTES)
    static void stop() {
        try {
            if (browser != null) browser.close();
        } finally {
            if (cluster != null) SharedDockerClusterFixture.stopAndCapture(cluster);
        }
    }

    /**
     * The leader change, then the stopped leader removed through Raft Members, as an operator removes a server that is
     * gone: the new leader's interface names it unreachable, the removal's review gives the voters and the quorum before
     * and after, a review cancelled changes nothing, and the removal committed leaves the leader's configuration without
     * it (interface browser coverage task list, step 3).
     */
    @Test
    void theInterfaceFollowsALeaderChangeWritesThroughTheNewLeaderAndRemovesTheOldOne() throws Exception {
        String leader = browser.leader();
        String follower = SERVERS.stream().filter(server -> !server.equals(leader)).findFirst().orElseThrow();
        String ui = browser.ui(follower);
        String key = name();
        // The new cluster holds no key: the Key/Value page's read of its top level is answered 404, as Consul's is.
        browser.journey("leader-change", List.of(AdminUiBrowserFixture.refused(ui, "/v1/kv/", 404, "Not Found")), () -> {
            browser.signIn(ui, MANAGEMENT);
            browser.shown("//*[normalize-space()='Leader: " + leader + "']");

            SharedDockerClusterFixture.stopContainer(cluster, leader);
            await().atMost(Duration.ofSeconds(60)).pollInterval(Duration.ofMillis(500)).until(() ->
                    browser.present("//*[starts-with(normalize-space(), 'Leader: server') and normalize-space() != "
                            + "'Leader: " + leader + "']"));

            browser.page.get(ui + "kv");
            browser.button("Create a key");
            browser.type("input[aria-label='Name']", key);
            browser.type("textarea[aria-label='New value']", "after the leader changed");
            browser.button("Review");
            browser.commit("Create");
            assertEquals("after the leader changed", browser.raw(key));
        });

        String elected = leaderOtherThan(leader);
        String leaderUi = browser.ui(elected);
        browser.journey("server-removal", () -> {
            browser.signIn(leaderUi, MANAGEMENT);
            browser.shown("//*[@aria-label='Servers unreachable']//*[normalize-space()='" + leader
                    + " has not answered the leader within an election timeout.']");
            browser.shown("//*[normalize-space()='Quorum: 2 of 3 voters reachable']");

            browser.click("//nav[@aria-label='Primary']//a[normalize-space()='Raft Members']");
            browser.shown("//tr[td[normalize-space()='" + leader + "']]//*[normalize-space()='Unreachable']");
            browser.button("Remove " + leader);
            String review = "//section[@aria-label='Remove " + leader + "']";
            for (String line : List.of("Voters: 3 → 2", "Quorum: 2 of 3 → 2 of 2", "Failure tolerance after: 0",
                    "The server is unreachable.")) {
                browser.shown(review + "//p[normalize-space()='" + line + "']");
            }
            browser.button("Cancel");
            browser.gone(review);
            assertEquals(3, configuration().size(), "a removal cancelled removes nothing");

            browser.button("Remove " + leader);
            browser.commit("Remove");
            await().atMost(WAIT).pollInterval(Duration.ofMillis(500)).until(() ->
                    configuration().equals(SERVERS.stream().filter(server -> !server.equals(leader)).toList()));
            browser.closeOutcome();
            browser.shown("//*[normalize-space()='Quorum: 2 of 2 voters reachable']");
            browser.gone("//tr[td[normalize-space()='" + leader + "']]");
            browser.gone("//*[@aria-label='Servers unreachable']");
        });

        String remaining = SERVERS.stream().filter(server -> !server.equals(leader) && !server.equals(elected))
                .findFirst().orElseThrow();
        retryAfterPartition(elected, remaining);
        removedStatus(leaderOtherThan(leader));
    }

    /** Only the leader that removes itself knows its removal committed. This is the cluster's last change. */
    private static void removedStatus(String leader) throws Exception {
        String ui = browser.ui(leader);
        browser.journey("removed-status", List.of(AdminUiBrowserFixture.refused(ui, "/health/ready",
                503, "Service Unavailable")), () -> {
            browser.signIn(ui, MANAGEMENT);
            browser.shown("//span[.='Quorum: 2 of 2 voters reachable']");
            browser.click("//nav[@aria-label='Primary']//a[.='Raft Members']");
            browser.button("Remove " + leader);
            browser.shown("//*[.='This server is the leader: removing it starts an election.']");
            browser.commit("Remove");
            await().atMost(WAIT).until(() -> browser.readFrom(leader, "/raft/status").required("removed").asBoolean());
            assertEquals(503, status(browser.getFrom(leader, MANAGEMENT, "/health/ready")));
            browser.shown("//*[@aria-label='Removed from the cluster']//*[contains(., 'has been removed')]");
            browser.shown("//*[@aria-label='Not ready']//*[contains(., 'The server does not meet: removed')]");
            browser.shown("//span[.='Readiness: Not ready']");
        });
    }

    /**
     * Once there are two voters, neither alone has a quorum. Pause polling until the reviewed write is refused,
     * then resume to check both alerts during the outage. The follower must first forget its silent leader:
     * a write sent to a leader that disappears in flight could have an unknown outcome instead.
     */
    private static void retryAfterPartition(String leader, String follower) throws Exception {
        String ui = browser.ui(follower);
        String policy = name();
        browser.journey("retry-change", List.of(
                AdminUiBrowserFixture.refused(ui, "/v1/acl/policy", 503, "Service Unavailable"),
                AdminUiBrowserFixture.refused(ui, "/health/ready", 503, "Service Unavailable")), () -> {
            await().atMost(WAIT).until(() -> browser.readFrom(follower, "/v1/operator/raft/configuration")
                    .path("servers").size() == 2);
            browser.signIn(ui, MANAGEMENT);
            browser.page.get(ui + "access/policies");
            browser.shown("//table[@aria-label='Policies']//a[.='global-management']");
            browser.shown("//*[normalize-space()='Leader: " + leader + "']");
            browser.button("Pause live updates");
            browser.shown("//button[normalize-space()='Resume live updates']");
            browser.button("Create policy");
            browser.type("input[aria-label='Name']", policy);
            browser.replace("textarea[aria-label='Rules (JSON)']", "{\"operator\":\"read\"}");
            browser.button("Review");
            browser.shown("//section[@aria-label='Create policy']");

            SharedDockerClusterFixture.partitionContainer(cluster, leader);
            try {
                await().atMost(WAIT).until(() -> browser.readFrom(follower, "/raft/status")
                        .required("leaderId").asText("").isBlank());
                assertEquals("Not applied: Not the leader. Current state: FOLLOWER. Retrying may succeed.",
                        browser.submit("Create"));
                browser.shown("//section[@aria-label='Outcome']//button[normalize-space()='Submit again']");
                assertEquals(List.of(), policyAccess(follower, policy));
                assertEquals(503, status(browser.getFrom(follower, MANAGEMENT, "/health/ready")));
                browser.button("Resume live updates");
                browser.shown("//*[@aria-label='Not ready']//*[contains(., 'The server does not meet: no_leader')]");
                browser.shown("//*[@aria-label='No leader']//*[contains(., 'writes cannot be committed')]");
                browser.shown("//span[.='Leader: none known']");
                browser.shown("//span[.='Readiness: Not ready']");
            } finally {
                SharedDockerClusterFixture.restoreContainerNetwork(cluster, leader);
            }

            await().atMost(Duration.ofSeconds(60)).until(() -> {
                if (status(browser.getFrom(leader, MANAGEMENT, "/health/ready")) != 200
                        || status(browser.getFrom(follower, MANAGEMENT, "/health/ready")) != 200) return false;
                String elected = browser.readFrom(follower, "/raft/status").path("leaderId").asText("");
                return (leader.equals(elected) || follower.equals(elected))
                        && browser.readFrom(elected, "/v1/operator/raft/members")
                                .path("quorum").path("reachableVoters").asInt() == 2;
            });
            assertEquals(List.of(), policyAccess(follower, policy));
            browser.shown("//span[.='Readiness: Ready']");
            browser.gone("//*[@aria-label='Not ready' or @aria-label='No leader']");
            browser.button("Submit again");
            browser.shown("//section[@aria-label='Outcome']//*[starts-with(., 'Committed and applied')]");
            browser.gone("//button[normalize-space()='Submit again']");
            for (String server : List.of(leader, follower)) {
                await().atMost(WAIT).untilAsserted(() -> assertEquals(List.of("read"), policyAccess(server, policy)));
            }
        });
    }

    private static List<String> policyAccess(String server, String policy) {
        List<String> grants = new ArrayList<>();
        for (JsonNode entry : browser.readFrom(server, "/v1/acl/policies")) {
            if (policy.equals(entry.path("name").asText())) grants.add(entry.path("rules").path("operator").asText());
        }
        return grants;
    }

    /** The names of the servers in the Raft configuration the answering server holds, in order. */
    private static List<String> configuration() {
        List<String> names = new ArrayList<>();
        browser.json("GET", "/v1/operator/raft/configuration", null).path("servers")
                .forEach(server -> names.add(server.path("name").asText()));
        return names.stream().sorted().toList();
    }

    /** The leader the running servers elect once `stopped` is gone. */
    private static String leaderOtherThan(String stopped) {
        AtomicReference<String> leader = new AtomicReference<>();
        await().atMost(Duration.ofSeconds(60)).pollInterval(Duration.ofMillis(500)).until(() -> {
            String known = browser.json("GET", "/raft/status", null).path("leaderId").asText("");
            leader.set(known);
            return SERVERS.contains(known) && !known.equals(stopped);
        });
        return leader.get();
    }
}
