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
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.openqa.selenium.By;
import org.testcontainers.containers.ComposeContainer;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.StreamSupport;

import static dev.mars.qraft.raft.AdminUiBrowserFixture.WAIT;
import static dev.mars.qraft.raft.AdminUiBrowserFixture.status;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The administrative interface on a development cluster without access control. The browser checks its warnings,
 * the registered client and its checks, and the operator token required for a single server removal.
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2026-12-24
 * @version 1.0
 */
@Tag("docker")
@Timeout(value = 10, unit = TimeUnit.MINUTES)
@ResourceLock("shared-docker-clusters")
class DockerAdminUiOpenBrowserTest {
    private static final String OPERATOR_TOKEN = "acceptance-operator-token";
    private static final String WARNING = "No access control: anyone who can reach this API can change the cluster.";
    private static final String CONFIGURATION = "/v1/operator/raft/configuration";

    @Test
    void theOpenClusterWarnsOfUnrestrictedChangesAndAsksForTheRemovalTokenOnce() throws Exception {
        ComposeContainer cluster = SharedDockerClusterFixture.startIsolatedThreeNodeClusterWithClient();
        try (AdminUiBrowserFixture browser = AdminUiBrowserFixture.withoutAccessControl(cluster)) {
            List<String> endpoints = SharedDockerClusterFixture.getNodeEndpoints(cluster, 3);
            await().atMost(Duration.ofSeconds(60)).until(() ->
                    endpoints.stream().allMatch(DockerHealthApiHelper::passingWithBothChecks));
            String leader = browser.leader();
            browser.journey("open-cluster", () -> {
                openAccess(browser, leader);
                clientRegistration(browser, leader);
                removeFollower(browser, leader);
            });
        } finally {
            SharedDockerClusterFixture.stopAndCapture(cluster);
        }
    }

    /** Even a bookmarked Access page must explain why there are no policies or tokens. */
    private static void openAccess(AdminUiBrowserFixture browser, String leader) {
        String ui = browser.ui(leader);
        assertEquals(401, status(browser.getFrom(leader, null, "/v1/internal/ui/acl/status")));
        browser.page.get(ui);
        browser.shown("//h2[.='Services']");
        browser.shown("//*[@aria-label='No access control']//*[.='This development server has no access control: "
                + "anyone who can reach this server can read and change it.']");
        assertEquals("No access control", browser.text("//*[@aria-label='Token in use']"));
        browser.shown("//section[@aria-label='Cluster status']//span[.='Access control: off']");
        browser.gone("//input[@aria-label='Token secret']");
        browser.click("//nav[@aria-label='Primary']//a[.='Access']");
        browser.shown("//section[@aria-label='Security status']//*[.='" + WARNING + "']");
        for (String path : List.of("tokens", "policies", "explain")) {
            browser.page.get(ui + "access/" + path);
            browser.shown("//span[.='This server has no access control, so it has no tokens or policies to show.']");
            browser.reads("//nav[@aria-label='Access pages']//a", () -> List.of("Status"));
            browser.shown("//*[@aria-label='No access control']");
        }
    }

    /** The test client registers web with HTTP and TCP checks. Cancel the review so its service keeps running. */
    private static void clientRegistration(AdminUiBrowserFixture browser, String leader) {
        JsonNode nodes = browser.readFrom(leader, "/v1/catalog/nodes");
        assertEquals(1, nodes.size());
        JsonNode client = nodes.get(0);
        assertEquals(DockerHealthApiHelper.CLIENT_ID, client.required("name").asText());
        String version = client.required("metadata").required("qraft.version").asText();
        assertFalse(version.isBlank());
        browser.click("//nav[@aria-label='Primary']//a[.='Nodes and Clients']");
        String row = "//tr[td[1]='docker-client']";
        browser.reads(row + "/td[position()=6 or position()=9 or position()=10]",
                () -> List.of(version, "1 service", "None failing"));

        browser.click("//nav[@aria-label='Primary']//a[.='Health Checks']");
        JsonNode checks = browser.readFrom(leader, "/v1/health/service/web?passing").get(0).required("checks");
        assertEquals(2, checks.size());
        for (JsonNode check : checks) {
            browser.shown("//tr[td[2]='web' and td[3]//span[.='docker-client'] and td[4]='"
                    + check.required("checkId").asText() + "']/td[5][contains(., 'Passing')]");
        }
        browser.click("//tr[td[2]='web']/td[1]//a[.='web']");
        browser.click("//div[@role='tab' and normalize-space()='Changes']");
        browser.button("Disable web");
        String review = "//section[@aria-label='Disable web']";
        browser.shown(review + "/p[.='If a client registered this instance, it registers it again at its next "
                + "reconciliation, and this change does not last.']");
        browser.shown(review + "//*[.='" + WARNING + "']");
        browser.button("Cancel");
        browser.gone(review);
        assertTrue(browser.readFrom(leader, "/v1/health/service/web").get(0).path("service").required("enabled").asBoolean());
    }

    /** Cancelling and reopening clears the field. Only the submitted review removes a member. */
    private static void removeFollower(AdminUiBrowserFixture browser, String leader) {
        List<String> before = voters(browser, leader);
        assertEquals(3, before.size());
        String follower = before.stream().filter(name -> !leader.equals(name)).findFirst().orElseThrow();
        browser.click("//nav[@aria-label='Primary']//a[.='Raft Members']");
        browser.shown("//span[.='Quorum: 3 of 3 voters reachable']");
        String field = "input[aria-label='Operator token']";
        browser.button("Remove " + follower);
        browser.shown("//input[@aria-label='Operator token' and @type='password' and @autocomplete='off']");
        browser.type(field, OPERATOR_TOKEN);
        browser.button("Cancel");
        browser.gone("//input[@aria-label='Operator token']");
        assertEquals(before, voters(browser, leader));
        browser.button("Remove " + follower);
        browser.shown("//span[normalize-space()='for this removal only; it is not kept']");
        assertTrue(browser.page.findElement(By.cssSelector(field)).getDomProperty("value").isEmpty());
        browser.type(field, OPERATOR_TOKEN);
        browser.commit("Remove");
        List<String> retained = before.stream().filter(name -> !name.equals(follower)).toList();
        await().atMost(WAIT).untilAsserted(() -> assertEquals(retained, voters(browser, leader)));
        browser.closeOutcome();
        browser.gone("//input[@aria-label='Operator token']");
        browser.gone("//button[.='Remove " + follower + "']");
        browser.shown("//span[.='Quorum: 2 of 2 voters reachable']");
    }

    private static List<String> voters(AdminUiBrowserFixture browser, String leader) {
        JsonNode servers = browser.readFrom(leader, CONFIGURATION).required("servers");
        return StreamSupport.stream(servers.spliterator(), false)
                .filter(server -> server.required("voter").asBoolean())
                .map(server -> server.required("name").asText()).sorted().toList();
    }
}
