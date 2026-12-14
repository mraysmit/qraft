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
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.MissingNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.openqa.selenium.By;
import org.openqa.selenium.WebElement;
import org.testcontainers.containers.ComposeContainer;

import java.net.URLEncoder;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.stream.StreamSupport;

import static dev.mars.qraft.raft.AdminUiBrowserFixture.MANAGEMENT;
import static dev.mars.qraft.raft.AdminUiBrowserFixture.NODE;
import static dev.mars.qraft.raft.AdminUiBrowserFixture.WAIT;
import static dev.mars.qraft.raft.AdminUiBrowserFixture.name;
import static dev.mars.qraft.raft.AdminUiBrowserFixture.refused;
import static dev.mars.qraft.raft.AdminUiBrowserFixture.status;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The administrative interface in a real browser: a Chromium container on the cluster's network loads the page a
 * server container serves from the jar it was built from, under that server's content security policy, and an
 * operator uses it. Each change the interface makes is made here once, but a server's removal, which
 * {@link DockerAdminUiFailoverBrowserTest} makes, and the API, asked directly, must show what it did (interface browser
 * journeys task list, decision 3). Which of the interface's other items a journey uses is the inventory of the
 * interface browser coverage task list. Each journey fails on any warning or error in the browser's
 * console it did not declare: a script that failed to load, an uncaught exception, a request refused, or anything the
 * content security policy blocked, which jsdom, where the Vitest tests run, neither loads nor enforces. A failing
 * journey leaves the page as the browser showed it in {@code target/browser-screenshots/}. Each journey signs in for
 * itself, so none depends on another's order; none leaves the cluster less than whole.
 *
 * <p>Requires Docker. Excluded from the default build; run with
 * {@code mvn test -Dgroups=docker -Dtest.excludedGroups=}. Add {@code -Dqraft.browser=headed} to watch the journeys
 * in a Chrome window on this machine.
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2026-12-12
 * @version 2.1
 */
@Tag("docker")
@Timeout(value = 15, unit = TimeUnit.MINUTES)
class DockerAdminUiBrowserTest {
    /** The accessor ID of the built-in global-management policy every server installs. */
    private static final String GLOBAL_MANAGEMENT_POLICY = "00000000-0000-0000-0000-000000000001";
    private static final ObjectMapper JSON = new ObjectMapper();

    private static ComposeContainer cluster;
    private static AdminUiBrowserFixture browser;

    /**
     * One cluster with access control on, and one browser for every journey. Starting three servers, waiting for the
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

    @Test
    void anOperatorSeesAServiceArriveFollowsItsEventAndOpensItsPage() throws Exception {
        String ui = browser.ui();
        browser.journey("arriving-service", () -> {
            browser.signIn(ui, MANAGEMENT);
            browser.shown("//h2[normalize-space()='Services']");
            String first = name();
            browser.register(first);
            browser.shown("//a[normalize-space()='" + first + "']");

            browser.click("//nav[@aria-label='Primary']//a[normalize-space()='Events']");
            browser.shown("//*[starts-with(normalize-space(), 'Following from cursor')]");
            String second = name();
            browser.register(second);
            browser.shown("//td[contains(., 'serviceName=" + second + "')]");

            browser.page.get(ui + "services/" + first);
            browser.shown("//h2[normalize-space()='Service: " + first + "']");
        });
    }

    /**
     * Every page the navigation links to, and a page of each thing one names, opens with its heading and with no read
     * that failed: each read the page makes is answered by a real server, in the fields the interface reads.
     */
    @Test
    void everyViewOpensAndReadsWhatItShows() throws Exception {
        String ui = browser.ui();
        browser.journey("every-view", () -> {
            String service = name();
            browser.register(service);
            String key = name();
            browser.put(key, "a value");
            browser.signIn(ui, MANAGEMENT);
            browser.shown("//h2[normalize-space()='Services']");

            Set<String> addresses = new LinkedHashSet<>();
            for (WebElement link : browser.page.findElements(By.xpath("//nav[@aria-label='Primary']//a"))) {
                addresses.add(link.getDomProperty("href"));
            }
            assertTrue(addresses.size() >= 15, "the navigation of a management token: " + addresses);
            addresses.addAll(List.of(ui + "services/" + service,
                    ui + "kv?path=" + URLEncoder.encode(key, StandardCharsets.UTF_8),
                    ui + "access/policies/" + GLOBAL_MANAGEMENT_POLICY,
                    ui + "tenants/default",
                    ui + "namespaces/default/default"));

            for (String address : addresses) {
                browser.page.get(address);
                browser.shown("//h2");
                // A read that fails shows a panel named for it; none must, for as long as the page settles.
                await().during(Duration.ofSeconds(1)).atMost(Duration.ofSeconds(10)).until(() ->
                        !browser.present("//*[@role='alert' and contains(@aria-label, 'could not be')]"));
                assertFalse(browser.page.getPageSource().contains("No such view"), address);
            }
        });
    }

    /**
     * A key created, changed and deleted through the interface: each a compare-and-set the real server applies. Once
     * the key is deleted, the page's blocking read of it is answered 404 {@code key_not_found}, as Consul's API
     * answers a missing key, and the interface reads that as "no key"; Chromium logs each such answer as a resource
     * that failed to load, and those, for this key alone, are expected.
     */
    @Test
    void aKeyIsCreatedChangedAndDeletedThroughTheInterface() throws Exception {
        String ui = browser.ui();
        String key = name();
        browser.journey("key-changes", List.of(refused(ui, "/v1/kv/" + key, 404, "Not Found")), () -> {
            browser.signIn(ui, MANAGEMENT);
            browser.page.get(ui + "kv");
            browser.button("Create a key");
            browser.type("input[aria-label='Name']", key);
            browser.type("textarea[aria-label='New value']", "first");
            browser.button("Review");
            browser.commit("Create");
            assertEquals("first", browser.raw(key));

            browser.click("//a[normalize-space()='Open " + key + "']");
            browser.button("Edit");
            browser.replace("textarea[aria-label='New value']", "second");
            browser.button("Review");
            browser.commit("Save");
            assertEquals("second", browser.raw(key));

            browser.page.get(ui + "kv?path=" + URLEncoder.encode(key, StandardCharsets.UTF_8));
            browser.button("Delete");
            browser.commit("Delete");
            await().atMost(WAIT).until(() -> browser.raw(key) == null);
        });
    }

    /**
     * A key another writer changes while its editor is open: the page says the entry moved on, the save is refused as a
     * stale compare-and-set with the difference from the value now held, and the other writer's value stays.
     */
    @Test
    void aChangeToAKeyAnotherWriterChangedIsRefusedAsStale() throws Exception {
        String ui = browser.ui();
        String key = name();
        browser.journey("stale-change", () -> {
            browser.put(key, "first");
            browser.signIn(ui, MANAGEMENT);
            browser.page.get(ui + "kv?path=" + URLEncoder.encode(key, StandardCharsets.UTF_8));
            browser.button("Edit");
            browser.replace("textarea[aria-label='New value']", "mine");
            browser.put(key, "theirs");
            browser.shown("//*[starts-with(normalize-space(), 'This entry changed at index')]");
            browser.button("Review");

            String outcome = browser.submit("Save");
            assertTrue(outcome.startsWith("Rejected: it conflicts with the current state (stale)"), outcome);
            String difference = browser.text("//pre[@aria-label='Difference']");
            assertTrue(difference.contains("- theirs") && difference.contains("+ mine"), difference);
            assertEquals("theirs", browser.raw(key));
        });
    }

    /** A folder deleted with every key under it, after a review that counts them. */
    @Test
    void aFolderIsDeletedWithEveryKeyUnderIt() throws Exception {
        String ui = browser.ui();
        String folder = name() + "/";
        // Once the folder is gone, its page's blocking read of the keys under it is answered 404, as Consul answers it.
        browser.journey("folder-deletion", List.of(refused(ui, "/v1/kv/" + folder, 404, "Not Found")), () -> {
            browser.put(folder + "a", "1");
            browser.put(folder + "b", "2");
            browser.put(folder + "c/d", "3");
            browser.signIn(ui, MANAGEMENT);
            browser.page.get(ui + "kv?path=" + URLEncoder.encode(folder, StandardCharsets.UTF_8));
            browser.button("Delete this folder");
            browser.shown("//p[normalize-space()='3 keys under " + folder + " are deleted, and any key written under it "
                    + "before the deletion is applied.']");
            browser.commit("Delete");
            assertNull(browser.raw(folder + "a"));
            assertNull(browser.raw(folder + "b"));
            assertNull(browser.raw(folder + "c/d"));
        });
    }

    /**
     * A policy and a token made, changed and ended through the Access pages: the policy created and its description
     * changed; a token created with it and an expiry, whose secret, shown once, the server accepts; the token's
     * description changed and a decision about it explained; the token replaced by a clone and deleted; the policy
     * deleted.
     */
    @Test
    void aPolicyAndATokenAreCreatedChangedReplacedAndDeletedThroughTheInterface() throws Exception {
        String ui = browser.ui();
        String policy = name();
        String token = name();
        // Once the token and the policy are deleted, their pages' next reads are answered 404 acl_not_found, and the
        // page says they are gone; each is declared once its ID is known.
        List<Pattern> deleted = new ArrayList<>();
        browser.journey("tokens-and-policies", deleted, () -> {
            browser.signIn(ui, MANAGEMENT);
            browser.page.get(ui + "access/policies");
            browser.button("Create policy");
            browser.type("input[aria-label='Name']", policy);
            browser.type("input[aria-label='Description']", "reads its keys");
            browser.replace("textarea[aria-label='Rules (JSON)']",
                    "{\"key_prefix\":{\"" + policy + "/\":{\"policy\":\"read\"}}}");
            browser.button("Review");
            browser.commit("Create");
            JsonNode created = policyNamed(policy);
            assertEquals("reads its keys", created.path("description").asText());
            assertEquals("read", created.path("rules").path("key_prefix").path(policy + "/").path("policy").asText());
            String policyId = created.path("id").asText();
            deleted.add(refused(ui, "/v1/acl/policy/" + policyId, 404, "Not Found"));

            browser.click("//a[normalize-space()='Open the policy']");
            browser.shown("//h2[normalize-space()='Policy " + policy + "']");
            browser.button("Edit");
            browser.replace("input[aria-label='Description']", "reads its keys, changed");
            browser.button("Review");
            browser.commit("Save");
            assertEquals("reads its keys, changed", policyNamed(policy).path("description").asText());
            browser.closeOutcome();

            browser.page.get(ui + "access/tokens");
            browser.button("Create token");
            browser.type("input[aria-label='Description']", token);
            browser.click("//input[@aria-label='Policy " + policy + "']");
            browser.type("input[aria-label='Time to live']", "1h");
            browser.button("Review");
            browser.commit("Create");
            String secret = browser.text("//section[@aria-label='New secret']//code");
            JsonNode self = asJson(secret, "/v1/acl/token/self");
            assertEquals(token, self.path("description").asText());
            assertEquals(policyId, self.path("policies").path(0).path("id").asText());
            assertFalse(self.path("expirationTime").isNull(), self.toString());
            String accessor = self.path("accessorId").asText();
            deleted.add(refused(ui, "/v1/acl/token/" + accessor, 404, "Not Found"));
            browser.closeOutcome();
            browser.gone("//section[@aria-label='New secret']");

            browser.page.get(ui + "access/tokens/" + accessor);
            browser.shown("//h2[normalize-space()='Token " + token + "']");
            browser.button("Edit");
            browser.replace("input[aria-label='Description']", token + " changed");
            browser.button("Review");
            browser.commit("Save");
            assertEquals(token + " changed", asJson(secret, "/v1/acl/token/self").path("description").asText());
            browser.closeOutcome();
            // The token's read is not a blocking one: the page shows the change at its next read, as a person sees.
            browser.shown("//h2[normalize-space()='Token " + token + " changed']");

            String explain = "//section[@aria-label='Explain what this token may do']";
            String panel = "section[aria-label='Explain what this token may do'] ";
            browser.choose(panel + "select[aria-label='Resource']", "key");
            browser.replace(panel + "input[aria-label='Resource name']", policy + "/x");
            browser.click(explain + "//button[normalize-space()='Explain']");
            String explanation = browser.text(explain + "//*[contains(concat(' ', @class, ' '), ' ant-alert-message ')]");
            assertTrue(explanation.startsWith("Allowed: decided by the rule") && explanation.contains("of policy " + policy),
                    explanation);

            browser.button("Replace");
            browser.commit("Clone");
            String cloneSecret = browser.text("//section[@aria-label='New secret']//code");
            JsonNode clone = asJson(cloneSecret, "/v1/acl/token/self");
            assertEquals("Replacement of " + token + " changed", clone.path("description").asText());
            assertEquals(policyId, clone.path("policies").path(0).path("id").asText());
            browser.button("Delete this token, once its users have the clone's secret");
            browser.commit("Delete");
            await().atMost(WAIT).until(() -> status(browser.as(secret, "GET", "/v1/acl/token/self", null)) == 403);
            browser.closeOutcome();
            browser.shown("//h2[normalize-space()='Tokens']");

            browser.page.get(ui + "access/policies/" + policyId);
            browser.shown("//h2[normalize-space()='Policy " + policy + "']");
            browser.button("Delete");
            browser.commit("Delete");
            await().atMost(WAIT).until(() -> policyNamedOrNull(policy) == null);
            browser.shown("//*[normalize-space()='No policy " + policyId + " exists: it was deleted, or never existed.']");
            assertTrue(browser.text("//section[@aria-label='Outcome']").contains("Committed and applied"));
            browser.api("DELETE", "/v1/acl/token/" + clone.path("accessorId").asText(), null);
        });
    }

    /**
     * An operator whose token may read one key prefix: the navigation offers what the token may read, a page it may not
     * read names the permission it lacks, a key it may read offers no change, and a key outside its prefix is refused.
     * Signed out, an unknown secret is refused; signed in again, a token revoked meanwhile ends the session with the
     * reason. Each refusal is a request Chromium logs as failed, declared here by its path.
     */
    @Test
    void anOperatorWithAScopedTokenSeesOnlyWhatItMayUse() throws Exception {
        String ui = browser.ui();
        String prefix = name();
        String outside = name();
        List<Pattern> refusals = List.of(
                refused(ui, "/v1/kv/" + outside, 403, "Forbidden"),
                refused(ui, "/v1/acl/token/self", 403, "Forbidden"),
                // The two requests the Key/Value page makes once the token is revoked, live updates paused.
                refused(ui, "/v1/kv/", 403, "Forbidden"),
                refused(ui, "/v1/internal/acl/authorize", 403, "Forbidden"));
        browser.journey("restricted-operator", refusals, () -> {
            String policyId = browser.json("PUT", "/v1/acl/policy", "{\"name\":\"" + prefix + "\",\"rules\":"
                    + "{\"key_prefix\":{\"" + prefix + "/\":{\"policy\":\"read\"}}}}").path("id").asText();
            JsonNode token = browser.json("PUT", "/v1/acl/token",
                    "{\"description\":\"" + prefix + "\",\"policies\":[{\"id\":\"" + policyId + "\"}]}");
            String secret = token.path("secretId").asText();
            browser.put(prefix + "/readable", "you may read this");
            browser.put(outside, "not yours");

            browser.signIn(ui, secret);
            assertEquals(List.of("Discover", "Coordinate"), browser.page
                    .findElements(By.xpath("//nav[@aria-label='Primary']//span[@data-nav-group]")).stream()
                    .map(group -> group.getDomAttribute("data-nav-group")).toList());
            assertEquals("Token: " + prefix, browser.text("//button[@aria-label='Token in use']"));

            browser.page.get(ui + "cluster");
            browser.shown("//*[normalize-space()='Your token may not read Cluster Overview: it needs operator:read.']");

            browser.page.get(ui + "kv?path=" + URLEncoder.encode(prefix + "/readable", StandardCharsets.UTF_8));
            assertEquals("you may read this", browser.text("//pre[@aria-label='Value']"));
            browser.shown("//*[normalize-space()='Your token may not change this key: it needs key:write.']");
            assertFalse(browser.present("//button[normalize-space()='Edit']"));

            browser.page.get(ui + "kv?path=" + URLEncoder.encode(outside, StandardCharsets.UTF_8));
            browser.shown("//*[@role='alert' and @aria-label='The key could not be read']");

            browser.signOut();
            browser.type("input[aria-label='Token secret']", UUID.randomUUID().toString());
            browser.click("//button[@type='submit']");
            browser.shown("//*[normalize-space()='The server does not know this token: it is unknown, has expired, or "
                    + "was revoked.']");

            browser.signIn(ui, secret);
            // Paused, the page reads nothing until the next page opens, so the requests refused are those it makes.
            browser.button("Pause live updates");
            browser.shown("//*[normalize-space()='Live updates paused']");
            browser.api("DELETE", "/v1/acl/token/" + token.path("accessorId").asText(), null);
            await().atMost(WAIT).until(() -> status(browser.as(secret, "GET", "/v1/acl/token/self", null)) == 403);
            browser.click("//nav[@aria-label='Primary']//a[normalize-space()='Key/Value']");
            browser.shown("//*[starts-with(normalize-space(), 'Your session ended: the server no longer knows the "
                    + "token you signed in with.')]");
            browser.api("DELETE", "/v1/acl/policy/" + policyId, null);
        });
    }

    /**
     * On a service's Changes tab an instance is registered on a node the catalog has, with tags and metadata, its port
     * changed, disabled, and deregistered; each as the catalog then holds it.
     */
    @Test
    void aServiceInstanceIsRegisteredChangedDisabledAndDeregisteredThroughTheInterface() throws Exception {
        String ui = browser.ui();
        String service = name();
        String instance = service + "-2";
        browser.journey("service-changes", () -> {
            browser.register(service);
            browser.signIn(ui, MANAGEMENT);
            browser.page.get(ui + "services/" + service);
            browser.click("//div[@role='tab' and normalize-space()='Changes']");

            browser.button("Register an instance");
            browser.choose("select[aria-label='Node']", NODE);
            browser.type("input[aria-label='Instance ID']", instance);
            browser.type("input[aria-label='Address']", "10.0.0.10");
            browser.type("input[aria-label='Port']", "9090");
            browser.type("input[aria-label='Tags']", "blue, green");
            browser.type("input[aria-label='Metadata']", "team=ops");
            browser.button("Review");
            browser.commit("Register");
            JsonNode registered = instanceOf(service, instance);
            assertEquals(9090, registered.path("port").asInt());
            assertEquals("10.0.0.10", registered.path("address").asText());
            assertEquals(List.of("blue", "green"), StreamSupport.stream(registered.path("tags").spliterator(), false)
                    .map(JsonNode::asText).toList());
            assertEquals("ops", registered.path("metadata").path("team").asText());
            assertTrue(registered.path("enabled").asBoolean());
            browser.closeOutcome();

            browser.button("Update " + instance);
            browser.replace("input[aria-label='Port']", "9091");
            browser.button("Review");
            browser.commit("Save");
            assertEquals(9091, instanceOf(service, instance).path("port").asInt());
            browser.closeOutcome();

            browser.button("Disable " + instance);
            browser.commit("Disable");
            assertFalse(instanceOf(service, instance).path("enabled").asBoolean());
            browser.closeOutcome();

            browser.button("Deregister " + instance);
            browser.commit("Deregister");
            assertEquals(List.of(service + "-1"), instanceIds(service));
        });
    }

    /**
     * A session created on a node with a TTL and renewed; a key acquired with it, released and acquired again; the
     * session destroyed after a review that names the key it holds, and the key released with its value kept.
     */
    @Test
    void aSessionIsCreatedHoldsAKeyAndIsDestroyedThroughTheInterface() throws Exception {
        String ui = browser.ui();
        String session = name();
        String key = name();
        browser.journey("sessions-and-locks", () -> {
            browser.register(name());
            browser.put(key, "held");
            browser.signIn(ui, MANAGEMENT);
            browser.page.get(ui + "sessions");
            browser.button("Create a session");
            browser.choose("select[aria-label='Bound to node']", NODE);
            browser.type("input[aria-label='Name']", session);
            browser.type("input[aria-label='TTL']", "60s");
            // Review is offered once the server has said the token may write sessions on the node.
            await().atMost(WAIT).pollInterval(Duration.ofMillis(500)).until(() -> {
                if (browser.present("//button[normalize-space()='Review']")) browser.button("Review");
                return browser.present("//div[contains(concat(' ', @class, ' '), ' ant-card ')]");
            });
            browser.commit("Create");
            browser.click("//a[normalize-space()='Open the session']");
            browser.shown("//h2[normalize-space()='Session " + session + "']");
            String id = browser.text("//dd[@data-field='ID']");
            assertTrue(sessionIds().contains(id), id);

            browser.button("Renew");
            browser.commit("Renew");
            browser.closeOutcome();

            String entry = ui + "kv?path=" + URLEncoder.encode(key, StandardCharsets.UTF_8);
            browser.page.get(entry);
            acquire(id);
            assertEquals(id, holderOf(key));
            browser.button("Release");
            browser.commit("Release");
            assertNull(holderOf(key));
            browser.closeOutcome();
            acquire(id);
            assertEquals(id, holderOf(key));

            browser.page.get(ui + "sessions/" + id);
            browser.button("Destroy");
            browser.shown("//p[normalize-space()='It holds 1 key: " + key + " in default/default.']");
            browser.commit("Destroy");
            assertFalse(sessionIds().contains(id));
            assertNull(holderOf(key));
            assertEquals("held", browser.raw(key));
        });
    }

    /**
     * A tenant created through the Govern pages and its description changed, a namespace created in it and its
     * description changed, the namespace deleted, and the tenant deleted; each as the server then holds it.
     */
    @Test
    void aTenantAndANamespaceAreCreatedChangedAndDeletedThroughTheInterface() throws Exception {
        String ui = browser.ui();
        String tenant = name();
        String namespace = name();
        browser.journey("tenancy-changes", () -> {
            browser.signIn(ui, MANAGEMENT);
            browser.page.get(ui + "tenants");
            browser.button("Create a tenant");
            browser.type("input[aria-label='Name']", tenant);
            browser.type("input[aria-label='Description']", "a tenant");
            browser.button("Review");
            browser.commit("Create");
            assertEquals("a tenant", namedIn(browser.json("GET", "/v1/tenants", null), tenant)
                    .path("Description").asText());

            browser.click("//a[normalize-space()='Open tenant " + tenant + "']");
            browser.shown("//h2[normalize-space()='Tenant " + tenant + "']");
            browser.button("Edit the description");
            browser.replace("input[aria-label='Description']", "a tenant, changed");
            browser.button("Review");
            browser.shown("//section[@aria-label='Update tenant " + tenant
                    + "']//p[normalize-space()='Description: a tenant → a tenant, changed']");
            browser.commit("Save");
            assertEquals("a tenant, changed", namedIn(browser.json("GET", "/v1/tenants", null), tenant)
                    .path("Description").asText());
            browser.closeOutcome();

            browser.button("Create a namespace");
            browser.type("input[aria-label='Name']", namespace);
            browser.button("Review");
            browser.commit("Create");
            assertTrue(namespacesOf(tenant).has(namespace));

            browser.click("//a[normalize-space()='Open namespace " + tenant + "/" + namespace + "']");
            browser.shown("//h2[normalize-space()='Namespace " + tenant + "/" + namespace + "']");
            browser.button("Edit the description");
            browser.replace("input[aria-label='Description']", "a namespace");
            browser.button("Review");
            browser.commit("Save");
            assertEquals("a namespace", namespacesOf(tenant).path(namespace).path("Description").asText());
            browser.closeOutcome();

            browser.button("Delete this namespace");
            browser.commit("Delete");
            assertFalse(namespacesOf(tenant).has(namespace));

            browser.page.get(ui + "tenants/" + tenant);
            browser.button("Delete this tenant");
            browser.commit("Delete");
            assertTrue(namedIn(browser.json("GET", "/v1/tenants", null), tenant).isMissingNode());
        });
    }

    /**
     * A tenant and namespace chosen in the header's selector: the services listed are that scope's, the address keeps
     * it from page to page, and a key created there is in that scope and not the default.
     */
    @Test
    void anOperatorChoosesATenantAndNamespaceAndWorksInThem() throws Exception {
        String ui = browser.ui();
        String tenant = name();
        String namespace = name();
        String service = name();
        String key = name();
        String[] scope = {"X-Qraft-Tenant", tenant, "X-Qraft-Namespace", namespace};
        // The new namespace holds no key: the Key/Value page's read of its top level is answered 404, as Consul's is.
        browser.journey("scope", List.of(refused(ui, "/v1/kv/", 404, "Not Found")), () -> {
            browser.json("PUT", "/v1/tenant", "{\"Name\":\"" + tenant + "\",\"Description\":\"\"}");
            browser.json("PUT", "/v1/namespace", "{\"Name\":\"" + namespace + "\",\"Tenant\":\"" + tenant
                    + "\",\"Description\":\"\"}");
            browser.register(service, scope);
            browser.signIn(ui, MANAGEMENT);
            browser.shown("//h2[normalize-space()='Services']");
            assertFalse(browser.present("//a[normalize-space()='" + service + "']"));

            browser.chooseIn("Tenant", tenant);
            browser.chooseIn("Namespace", namespace);
            browser.shown("//a[normalize-space()='" + service + "']");
            assertTrue(browser.page.getCurrentUrl().endsWith("?tenant=" + tenant + "&namespace=" + namespace),
                    browser.page.getCurrentUrl());

            browser.click("//nav[@aria-label='Primary']//a[normalize-space()='Key/Value']");
            browser.shown("//*[normalize-space()='Keys in tenant " + tenant + ", namespace " + namespace + ".']");
            browser.button("Create a key");
            browser.type("input[aria-label='Name']", key);
            browser.type("textarea[aria-label='New value']", "scoped");
            browser.button("Review");
            browser.commit("Create");
            assertEquals("scoped", browser.raw(key, scope));
            assertNull(browser.raw(key));
            browser.api("DELETE", "/v1/tenant/" + tenant, null);
        });
    }

    /** Selects the session to acquire the open key with, and acquires it. */
    private static void acquire(String session) {
        browser.button("Acquire");
        browser.choose("select[aria-label='Acquire with session']", session);
        browser.button("Review");
        browser.commit("Acquire");
        browser.closeOutcome();
    }

    /** The policy of `name` as the server lists it. */
    private static JsonNode policyNamed(String name) {
        JsonNode found = policyNamedOrNull(name);
        assertTrue(found != null, "no policy " + name);
        return found;
    }

    private static JsonNode policyNamedOrNull(String name) {
        for (JsonNode policy : browser.json("GET", "/v1/acl/policies", null)) {
            if (name.equals(policy.path("name").asText())) return policy;
        }
        return null;
    }

    /** `self` as the token of `secret` reads it. */
    private static JsonNode asJson(String secret, String path) throws Exception {
        HttpResponse<String> answer = browser.as(secret, "GET", path, null);
        assertEquals(200, status(answer), path);
        return JSON.readTree(answer.body());
    }

    /** The instance `id` of `service` as the catalog's health read holds it. */
    private static JsonNode instanceOf(String service, String id) {
        for (JsonNode entry : browser.json("GET", "/v1/health/service/" + service, null)) {
            if (id.equals(entry.path("service").path("serviceId").asText())) return entry.path("service");
        }
        throw new AssertionError("no instance " + id + " of " + service);
    }

    private static List<String> instanceIds(String service) {
        return StreamSupport.stream(browser.json("GET", "/v1/health/service/" + service, null).spliterator(), false)
                .map(entry -> entry.path("service").path("serviceId").asText()).toList();
    }

    private static List<String> sessionIds() {
        return StreamSupport.stream(browser.json("GET", "/v1/internal/ui/sessions", null).path("Sessions")
                .spliterator(), false).map(session -> session.path("ID").asText()).toList();
    }

    /** The session that holds `key`, or null when none does. */
    private static String holderOf(String key) {
        JsonNode session = browser.json("GET", "/v1/kv/" + key, null).path(0).path("Session");
        return session.isMissingNode() || session.isNull() ? null : session.asText();
    }

    /** The entry named `name` in a list of tenants or namespaces, or a missing node. */
    private static JsonNode namedIn(JsonNode list, String name) {
        for (JsonNode item : list) {
            if (name.equals(item.path("Name").asText())) return item;
        }
        return MissingNode.getInstance();
    }

    /** The namespaces of `tenant`, by name. */
    private static JsonNode namespacesOf(String tenant) {
        ObjectNode byName = JSON.createObjectNode();
        for (JsonNode namespace : browser.json("GET", "/v1/namespaces", null, "X-Qraft-Tenant", tenant)) {
            byName.set(namespace.path("Name").asText(), namespace);
        }
        return byName;
    }
}
