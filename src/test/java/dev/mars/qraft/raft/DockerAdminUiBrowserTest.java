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
import org.openqa.selenium.Keys;
import org.openqa.selenium.WebElement;
import org.testcontainers.containers.ComposeContainer;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URLEncoder;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

import static dev.mars.qraft.raft.AdminUiBrowserFixture.MANAGEMENT;
import static dev.mars.qraft.raft.AdminUiBrowserFixture.NODE;
import static dev.mars.qraft.raft.AdminUiBrowserFixture.OPEN_TAB;
import static dev.mars.qraft.raft.AdminUiBrowserFixture.WAIT;
import static dev.mars.qraft.raft.AdminUiBrowserFixture.name;
import static dev.mars.qraft.raft.AdminUiBrowserFixture.refused;
import static dev.mars.qraft.raft.AdminUiBrowserFixture.status;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertAll;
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
 * @version 2.8
 */
@Tag("docker")
@Timeout(value = 15, unit = TimeUnit.MINUTES)
class DockerAdminUiBrowserTest {
    /** The accessor ID of the built-in global-management policy every server installs. */
    private static final String GLOBAL_MANAGEMENT_POLICY = "00000000-0000-0000-0000-000000000001";
    private static final String GLOBAL_READ_ONLY_POLICY = "00000000-0000-0000-0000-000000000002";
    private static final String ANONYMOUS_ACCESSOR = "00000000-0000-0000-0000-000000000002";
    private static final String ACL_STATUS = "/v1/internal/ui/acl/status";
    private static final String POLICIES = "/v1/acl/policies";
    private static final String TOKENS = "/v1/acl/tokens";
    private static final String TOKEN = "/v1/acl/token/";
    private static final String POLICY = "/v1/acl/policy/";
    private static final String STRIP = "//section[@aria-label='Cluster status']";
    private static final String MANAGEMENT_BANNER = "//*[@aria-label='Management token in use']";
    private static final ObjectMapper JSON = new ObjectMapper();
    /** Every health, what needs attention first, as the interface orders them. */
    private static final List<String> HEALTHS =
            List.of("CRITICAL", "WARNING", "MAINTENANCE", "UNKNOWN", "PASSING");
    /** The panel that explains what a token may do, on any page but a token's own, as a CSS selector's start. */
    private static final String EXPLAIN = "section[aria-label='Explain a decision'] ";
    private static final String WATCH_ROWS = "//table[@aria-label='Watch log']/tbody/tr";
    private static final String WATCH_TARGET = "select[aria-label='Watch']";
    private static final String WATCH_NAME = "input[aria-label='Watched name']";
    private static final String WATCH_SCOPE = " in the default tenant and namespace, at default consistency.";
    private static final String ROWS = "//tr[@data-row-key]/td";
    private static final String MEMBERS = "/v1/operator/raft/members";
    private static final String STORAGE = "/v1/operator/raft/storage";
    private static final String EVENTS = "/v1/operator/events";
    private static final String AUDIT = "/v1/internal/ui/audit?limit=100";
    private static final DateTimeFormatter UTC =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss 'UTC'").withZone(ZoneOffset.UTC);
    /** A time left as the interface counts it down, `9 s` or `1 min 5 s`, alone or after the time it runs out. */
    private static final Pattern TIME_LEFT = Pattern.compile("(?:(\\d+) min )?(\\d+) s\\b");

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
            List<String> pages = List.of("Services", "Nodes and Clients", "Health Checks", "Key/Value", "Sessions",
                    "Locks", "Watches", "Cluster Overview", "Raft Members", "Storage & Snapshots", "Events",
                    "Configuration", "Tenants", "Namespaces", "Audit", "Access");
            List<String> paths = List.of("", "nodes", "checks", "kv", "sessions", "locks", "watches", "cluster",
                    "members", "storage", "events", "configuration", "tenants", "namespaces", "audit", "access");
            browser.reads("//nav[@aria-label='Primary']//a", () -> pages);
            assertEquals(paths.stream().map(path -> ui + path).toList(), List.copyOf(addresses));
            // Start at Access so even the link back to the landing page must change the view.
            for (int i = pages.size() - 1; i >= 0; i--) {
                String title = pages.get(i);
                browser.click("//nav[@aria-label='Primary']//a[normalize-space()='" + title + "']");
                browser.shown("//h2[normalize-space()='" + (title.equals("Access") ? "Access control" : title) + "']");
                assertEquals(ui + paths.get(i), browser.page.getCurrentUrl());
                browser.shown(MANAGEMENT_BANNER);
            }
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
            browser.page.get(ui + name());
            browser.shown("//h2[.='No such view']");
            browser.shown("//span[.='This address does not name a view of the interface.']");
            followLink("Services", "Services");
            assertEquals(ui, browser.page.getCurrentUrl());
            browser.shown("//a[.='" + service + "']");
        });
    }

    /** Change from management to a scoped token. Lose one real permission answer, then recheck the same token. */
    @Test
    void changingTokenChecksItsGrantsAndShowsItsIdentitiesAndExpiry() throws Exception {
        browser.journey("change-token", () -> {
            String description = name();
            String roleName = name();
            String service = name();
            JsonNode role = browser.json("PUT", "/v1/acl/role", """
                    {"name":"%s","policies":[{"id":"%s"}]}
                    """.formatted(roleName, GLOBAL_READ_ONLY_POLICY));
            try {
                JsonNode token = browser.json("PUT", "/v1/acl/token", """
                        {"description":"%s","expirationTtl":"30m","policies":[{"id":"%s"}],"roles":[{"name":"%s"}],
                         "nodeIdentities":[{"nodeName":"%s"}],"serviceIdentities":[{"serviceName":"%s",
                         "tenant":"default","namespace":"default"}]}
                        """.formatted(description, GLOBAL_READ_ONLY_POLICY, roleName, NODE, service));
                try {
                    changeToken(token, roleName, service);
                } finally {
                    browser.json("DELETE", TOKEN + token.required("accessorId").asText(), null);
                }
            } finally {
                browser.json("DELETE", "/v1/acl/role/" + role.required("id").asText(), null);
            }
        });
    }

    private static void changeToken(JsonNode token, String roleName, String service) throws Exception {
        String secret = token.required("secretId").asText();
        HttpResponse<String> answer = browser.getFrom("server1", secret, TOKEN + "self");
        assertEquals(200, status(answer));
        JsonNode self = JSON.readTree(answer.body());
        assertEquals(roleName, self.required("roles").get(0).required("name").asText());
        assertEquals(service, self.required("serviceIdentities").get(0).required("serviceName").asText());
        browser.signIn(browser.ui(), MANAGEMENT);
        browser.shown(MANAGEMENT_BANNER + "//*[.='Signed in with the management token: unrestricted access. "
                + "Use a scoped token for routine work.']");
        browser.click("//button[@aria-label='Token in use']");
        String menu = "//div[@aria-label='Token details']";
        browser.shown(menu + "/div[.='Does not expire']");
        browser.click(menu + "//button[.='Change token']");
        browser.shown("//input[@aria-label='Token secret']");
        assertEquals("", held("input[aria-label='Token secret']"));
        browser.gone(MANAGEMENT_BANNER);

        loseNextAnswer("/v1/internal/acl/authorize");
        browser.type("input[aria-label='Token secret']", secret);
        browser.click("//button[@type='submit']");
        browser.shown("//*[.='The token could not be checked']");
        assertAnswerLost("/v1/internal/acl/authorize");
        browser.gone("//nav[@aria-label='Primary']");
        browser.button("Try again");
        String description = self.required("description").asText();
        assertEquals("Token: " + description, browser.text("//button[@aria-label='Token in use']"));
        browser.gone(MANAGEMENT_BANNER);
        browser.click("//button[@aria-label='Token in use']");
        browser.reads(menu + "/div[not(*)]", () -> List.of("Accessor ID " + self.required("accessorId").asText(),
                "Description " + description, "Policies: " + self.required("policies").get(0).required("name").asText(),
                "Roles: " + roleName, "Node identity " + NODE,
                "Service identity " + serviceIdentity(self.path("serviceIdentities").get(0)), expiry(self)));
        browser.shown(menu + "//*[starts-with(., 'Expires in ') and contains(., ' minutes: sign in with another "
                + "token before then.')]");
        browser.click(menu + "//button[.='Sign out']");
        browser.shown("//input[@aria-label='Token secret']");
    }

    /**
     * Cancel one successful response stream after its headers arrive, before the interface reads its body.
     * The request reaches the real cluster. No answer is substituted. Restore the reader before the next read.
     */
    private static void loseNextAnswer(String path) {
        browser.page.executeScript("""
                const path = arguments[0], text = Response.prototype.text;
                window.discardedAnswer = null;
                Response.prototype.text = async function () {
                    if (this.ok && new URL(this.url).pathname === path) {
                        Response.prototype.text = text;
                        await this.body.cancel();
                        if (this.bodyUsed) window.discardedAnswer = path;
                    }
                    return text.call(this);
                };
                """, path);
    }

    private static void assertAnswerLost(String path) {
        assertEquals(path, browser.page.executeScript("return window.discardedAnswer"));
    }

    /** A lost answer to a conditional create permits another attempt only after a read. It cannot overwrite the key. */
    @Test
    void aLostKeyAnswerOffersAReadThenAnotherConditionalCreate() throws Exception {
        browser.journey("unknown-key", () -> {
            String key = name();
            String path = "/v1/kv/" + key;
            // Listing an empty folder answers 404. This journey needs only the create's response to fail.
            browser.put(name(), "another key");
            browser.signIn(browser.ui(), MANAGEMENT);
            openPage("Key/Value");
            browser.button("Create a key");
            browser.type("input[aria-label='Name']", key);
            browser.type("textarea[aria-label='New value']", "first");
            createWithoutAnswer(path);
            assertEquals("first", browser.raw(key));
            JsonNode created = entryOf(key);
            long index = created.required("ModifyIndex").asLong();
            browser.button("Read the current state");
            browser.shown("//section[@aria-label='Outcome']/p[.='The entry is at index " + index
                    + " now, its value 5 bytes.']");
            browser.button("Submit again");
            browser.shown("//section[@aria-label='Outcome']//*[.='Rejected: it conflicts with the current state "
                    + "(exists): a key of this name already exists']");
            browser.gone("//button[normalize-space()='Submit again']");
            assertEquals(created, entryOf(key));
        });
    }

    /** A token create cannot safely be repeated. The page locates the token whose secret was lost. */
    @Test
    void aLostTokenAnswerOffersOnlyAReadAndTheLinkToTheOneTokenCreated() throws Exception {
        browser.journey("unknown-token", () -> {
            String description = name();
            browser.signIn(browser.ui(), MANAGEMENT);
            browser.page.get(browser.ui() + "access/tokens");
            browser.button("Create token");
            browser.type("input[aria-label='Description']", description);
            createWithoutAnswer("/v1/acl/token");
            browser.gone("//section[@aria-label='New secret']");
            List<String> tokens = accessorsNamed(description);
            assertEquals(1, tokens.size());
            String accessor = tokens.getFirst();
            try {
                browser.button("Read the current state");
                String outcome = "//section[@aria-label='Outcome']";
                browser.shown(outcome + "/p[starts-with(., '1 token has the description " + description
                        + ":') and contains(., 'Delete it before creating again')]/a[.='" + accessor + "']");
                browser.reads(outcome + "//button", () -> List.of("Read the current state", "Close"));
                assertEquals(tokens, accessorsNamed(description));
                browser.click(outcome + "//a[.='" + accessor + "']");
                browser.shown("//h2[.='Token " + description + "']");
                browser.shown("//dd[.='" + accessor + "']");
                browser.page.get(browser.ui());
            } finally {
                browser.json("DELETE", TOKEN + accessor, null);
            }
        });
    }

    private static List<String> accessorsNamed(String description) {
        return StreamSupport.stream(browser.readFrom("server1", TOKENS).spliterator(), false)
                .filter(token -> description.equals(token.path("description").asText()))
                .map(token -> token.required("accessorId").asText()).toList();
    }

    private static void createWithoutAnswer(String path) {
        browser.button("Review");
        loseNextAnswer(path);
        assertEquals("Outcome unknown: the request was sent and no answer came. The change may or may not have been applied.",
                browser.submit("Create"));
        assertAnswerLost(path);
        browser.reads("//section[@aria-label='Outcome']//button", () -> List.of("Read the current state", "Close"));
    }

    /** Each selector change must read the same key again even while following the key is paused. */
    @Test
    void aPausedKeyReadsInEachConsistencyAndFollowsChangesAgainOnResume() throws Exception {
        browser.journey("read-consistency", () -> {
            String key = name();
            // Consistent reads need a quorum confirmation. A follower does not forward them.
            String leader = browser.leader();
            String ui = browser.ui(leader);
            browser.put(key, "original");
            browser.signIn(ui, MANAGEMENT);
            browser.page.get(ui + keyValue(key));
            browser.reads("//pre[@aria-label='Value']", () -> List.of("original"));
            browser.button("Pause live updates");
            browser.shown("//span[contains(., 'Applied index ') and contains(., 'live updates paused')]");
            String previous = "original";
            for (String mode : List.of("Consistent", "Stale", "Default")) {
                String value = name();
                browser.put(key, value);
                String option = mode.toLowerCase(Locale.ROOT);
                HttpResponse<String> read = browser.getFrom(leader, MANAGEMENT,
                        "/v1/kv/" + key + "?raw" + (mode.equals("Default") ? "" : "&" + option));
                assertEquals(200, status(read));
                assertEquals(option, read.headers().firstValue("X-Qraft-Consistency").orElseThrow());
                assertEquals(value, read.body());
                assertEquals(previous, browser.text("//pre[@aria-label='Value']"));
                browser.chooseIn("Consistency", mode);
                String query = mode.equals("Default") ? "" : "consistency=" + option + "&";
                String detail = switch (mode) {
                    case "Consistent" -> "Consistent read: confirmed by the leader";
                    case "Stale" -> "Stale read: this server's applied state";
                    default -> "Default consistency: this server's applied state";
                };
                browser.reads("//pre[@aria-label='Value']", () -> List.of(value));
                assertEquals(ui + "kv?" + query + "path=" + key, browser.page.getCurrentUrl());
                browser.shown("//span[contains(., \"" + detail + "\") and contains(., 'live updates paused')]");
                previous = value;
            }
            browser.put(key, "while paused");
            assertEquals(previous, browser.text("//pre[@aria-label='Value']"));
            browser.button("Resume live updates");
            browser.shown("//span[.='Live updates on']");
            browser.reads("//pre[@aria-label='Value']", () -> List.of("while paused"));
            browser.put(key, "while following");
            browser.reads("//pre[@aria-label='Value']", () -> List.of("while following"));
            assertEquals("while following", browser.getFrom(leader, MANAGEMENT, "/v1/kv/" + key + "?raw").body());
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
            browser.put(name(), "another key");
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
     * The Key/Value pages walked by their links and breadcrumbs, each folder read against the keys the API holds, and a
     * key another writer adds arriving in the folder that is open; then a key's page against its entry: its value, its
     * size in bytes, its flags, indexes and events, and the session that acquires it. When its flags alone are changed,
     * the value and the lock stay. A value that is JSON is laid out, and its size is that of what is stored.
     */
    @Test
    void theKeyValuePagesShowTheFoldersAndWhatAKeyHolds() throws Exception {
        String ui = browser.ui();
        String folder = name() + "/";
        String middle = folder + "middle/";
        String key = folder + "a-key";
        browser.journey("key-navigation", () -> {
            // In the order of keys, middle/ comes between the two keys beside it; the page lists folders first.
            browser.put(key + "?flags=42", "grüße");
            browser.put(folder + "z-key", "{\"b\":[1,2],\"a\":\"x\"}");
            browser.put(middle + "leaf", "a leaf");
            browser.put(middle + "deep/leaf", "a deeper leaf");
            browser.register(name());
            String session = sessionWithLockDelay("0s");
            browser.signIn(ui, MANAGEMENT);

            browser.click("//nav[@aria-label='Primary']//a[normalize-space()='Key/Value']");
            browser.shown("//*[normalize-space()='Keys in the default tenant and namespace.']");
            folderShown(ui, "");
            openInFolder(folder);
            folderShown(ui, folder);
            openInFolder("middle/");
            folderShown(ui, middle);
            openInFolder("deep/");
            folderShown(ui, middle + "deep/");
            openInFolder("leaf");
            browser.shown("//h2[normalize-space()='" + middle + "deep/leaf']");
            addressAndBreadcrumbsShown(ui, middle + "deep/leaf");
            browser.reads("//pre[@aria-label='Value']", () -> List.of("a deeper leaf"));

            openBreadcrumb("middle/");
            folderShown(ui, middle);
            openBreadcrumb(folder);
            folderShown(ui, folder);
            openBreadcrumb("Key/Value");
            folderShown(ui, "");
            openInFolder(folder);
            folderShown(ui, folder);
            browser.put(folder + "another-writer", "arrives");
            folderShown(ui, folder);

            openInFolder("a-key");
            browser.shown("//h2[normalize-space()='" + key + "']");
            addressAndBreadcrumbsShown(ui, key);
            browser.reads("//pre[@aria-label='Value']", () -> List.of("grüße"));
            entryShown(key, "7 bytes", "42", "None holds it");
            assertAcquires(key + "?flags=42", session, "grüße");
            entryShown(key, "7 bytes", "42", "Held by " + session);

            browser.button("Edit");
            assertEquals("grüße", held("textarea[aria-label='New value']"));
            assertEquals("42", held("input[aria-label='Flags']"));
            browser.replace("input[aria-label='Flags']", "7");
            browser.button("Review");
            browser.shown("//p[normalize-space()='Value: 7 bytes → 7 bytes']");
            browser.shown("//p[normalize-space()='Flags: 42 → 7']");
            browser.shown("//p[normalize-space()='It is held by session " + session + ": saving keeps the lock.']");
            browser.commit("Save");
            assertEquals(7, entryOf(key).path("Flags").asLong());
            assertEquals("grüße", browser.raw(key));
            assertEquals(session, holderOf(key));
            browser.closeOutcome();
            entryShown(key, "7 bytes", "7", "Held by " + session);
            browser.reads(tableUnder("Recent events") + "/tbody/tr/td",
                    () -> eventRows("key=" + URLEncoder.encode(key, StandardCharsets.UTF_8)));

            browser.page.get(ui + keyValue(folder + "z-key"));
            browser.shown("//*[normalize-space()='Laid out as JSON; stored as written.']");
            browser.reads("//pre[@aria-label='Value']", () -> List.of("""
                    {
                      "b": [
                        1,
                        2
                      ],
                      "a": "x"
                    }"""));
            entryShown(folder + "z-key", "19 bytes", "0", "None holds it");

            browser.json("PUT", "/v1/session/destroy/" + session, null);
        });
    }

    /**
     * A folder's create form says what is wrong with a key's name and flags and, cancelled, writes nothing; a key of a
     * name already taken is refused as existing, with the difference from the value it holds, which stays.
     */
    @Test
    void aKeyIsNotCreatedUnderAWrongNameOrOverAnother() throws Exception {
        String ui = browser.ui();
        String folder = name() + "/";
        String taken = folder + "taken";
        String wrongName = "A key name is not empty and does not end in /.";
        String wrongFlags = "Flags are a whole number from 0 to 9007199254740991.";
        browser.journey("key-refusals", () -> {
            browser.put(taken, "theirs");
            browser.signIn(ui, MANAGEMENT);
            browser.page.get(ui + keyValue(folder));

            browser.button("Create a key");
            browser.shown("//h3[normalize-space()='Create a key under " + folder + "']");
            browser.button("Review");
            problemsShown(wrongName);
            browser.type("input[aria-label='Name']", "a-folder/");
            browser.type("textarea[aria-label='New value']", "mine");
            browser.replace("input[aria-label='Flags']", "many");
            browser.button("Review");
            problemsShown(wrongName, wrongFlags);
            browser.replace("input[aria-label='Name']", "a-key");
            browser.button("Review");
            problemsShown(wrongFlags);
            browser.replace("input[aria-label='Flags']", "7");
            browser.button("Cancel");
            browser.gone("//input[@aria-label='Name']");
            assertEquals(List.of("taken"), namesIn(folder));

            long index = entryOf(taken).path("ModifyIndex").asLong();
            browser.button("Create a key");
            assertEquals("", held("input[aria-label='Name']"));
            browser.type("input[aria-label='Name']", "taken");
            browser.type("textarea[aria-label='New value']", "mine");
            browser.button("Review");
            browser.shown("//p[normalize-space()='Created only if no key of this name exists.']");
            assertEquals("Rejected: it conflicts with the current state (exists): a key of this name already exists",
                    browser.submit("Create"));
            browser.shown("//p[normalize-space()='Expected no key; one exists, at index " + index + ".']");
            browser.reads("//pre[@aria-label='Difference']", () -> List.of("- theirs\n+ mine"));
            assertFalse(browser.present("//a[normalize-space()='Open " + taken + "']"));
            assertEquals("theirs", browser.raw(taken));
            assertEquals(index, entryOf(taken).path("ModifyIndex").asLong());
        });
    }

    /**
     * A key's page leads to the sessions when there is none to acquire it with; an acquisition another session made
     * first is refused, naming that session; and once that session has ended, one within its lock delay is refused,
     * naming when the delay ends. Neither changes the key.
     */
    @Test
    void anAcquisitionIsRefusedForAnotherHolderAndForItsLockDelay() throws Exception {
        String ui = browser.ui();
        String key = name();
        String refusal = "Rejected: it conflicts with the current state (not_acquired): another session holds the key, "
                + "or its lock delay has not ended";
        String why = "//section[@aria-label='Outcome']/p[not(.//a)]";
        browser.journey("lock-refusals", () -> {
            browser.register(name());
            // The longest delay the server gives, so that it still runs when the second acquisition is refused.
            String holder = sessionWithLockDelay("60s");
            String other = sessionWithLockDelay("0s");
            browser.put(key, "held");
            browser.signIn(ui, MANAGEMENT);
            browser.page.get(ui + keyValue(key));
            browser.button("Acquire");
            browser.click("//a[normalize-space()='Create a session first']");
            browser.shown("//h2[normalize-space()='Sessions']");
            browser.shown("//button[normalize-space()='Create a session']");
            assertEquals(ui + "sessions", browser.page.getCurrentUrl());

            browser.page.get(ui + keyValue(key));
            reviewAcquisition(other);
            assertAcquires(key, holder, "held");
            // The refusal is explained by one read of the key, which must find the other session's acquisition.
            browser.reached(entryOf(key).path("ModifyIndex").asLong());
            assertEquals(refusal, browser.submit("Acquire"));
            browser.reads(why, () -> List.of("Session " + holder + " holds it."));
            assertEquals(holder, holderOf(key));
            browser.closeOutcome();

            browser.shown("//button[normalize-space()='Release']");
            browser.json("PUT", "/v1/session/destroy/" + holder, null);
            reviewAcquisition(other);
            assertEquals(refusal, browser.submit("Acquire"));
            browser.reads(why, () -> List.of("Its lock delay runs until " + utc(lockDelayOf(key)) + "."));
            assertNull(holderOf(key));
            assertEquals("held", browser.raw(key));

            browser.json("PUT", "/v1/session/destroy/" + other, null);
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
            browser.shown("//span[.='The scopes are listed with operator:read.']");
            browser.reads(STRIP + "//span[contains(concat(' ', @class, ' '), ' ant-typography ')]",
                    () -> List.of("The cluster's status needs operator:read.", "Security profile: development",
                            "Access control: on"));
            browser.gone(MANAGEMENT_BANNER);

            browser.page.get(ui + "cluster");
            browser.shown("//*[normalize-space()='Your token may not read Cluster Overview: it needs operator:read.']");

            browser.page.get(ui + "kv?path=" + URLEncoder.encode(prefix + "/readable", StandardCharsets.UTF_8));
            assertEquals("you may read this", browser.text("//pre[@aria-label='Value']"));
            browser.shown("//*[normalize-space()='Your token may not change this key: it needs key:write.']");
            assertFalse(browser.present("//button[normalize-space()='Edit']"));

            browser.page.get(ui + "kv?path=" + URLEncoder.encode(outside, StandardCharsets.UTF_8));
            String failure = "//*[@role='alert' and @aria-label='The key could not be read']";
            browser.shown(failure);
            // Stop the automatic retry. Only Read again can replace this refusal with the newly permitted value.
            browser.button("Pause live updates");
            browser.shown("//span[.='Live updates paused']");
            assertEquals(403, status(browser.as(secret, "GET", "/v1/kv/" + outside, null)));
            browser.json("PUT", POLICY + policyId, """
                    {"name":"%s","rules":{"key_prefix":{"%s/":{"policy":"read"}},"key":{"%s":{"policy":"read"}}}}
                    """.formatted(prefix, prefix, outside));
            await().atMost(WAIT).until(() -> status(browser.as(secret, "GET", "/v1/kv/" + outside, null)) == 200);
            browser.click(failure + "//button[normalize-space()='Read again']");
            browser.reads("//pre[@aria-label='Value']", () -> List.of(browser.raw(outside)));
            browser.gone(failure);

            browser.signOut();
            browser.click("//button[@type='submit']");
            browser.shown("//*[@role='alert' and normalize-space()='Enter the secret of your token.']");
            browser.gone("//nav[@aria-label='Primary']");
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
     * On a service's Changes tab the form says what is wrong with each field and, cancelled, changes nothing; then an
     * instance is registered disabled on a node the catalog has, with tags and metadata, enabled, its port changed,
     * disabled, and deregistered; each as the catalog then holds it. Each change sends the whole instance as the page
     * last read it, so the next one waits until the page has read what the one before it did.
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
            browser.button("Review");
            browser.shown("//*[normalize-space()='Choose the node the instance runs on.']");
            browser.choose("select[aria-label='Node']", NODE);
            browser.button("Review");
            browser.shown("//*[normalize-space()='Give the instance an ID.']");
            browser.type("input[aria-label='Instance ID']", instance);
            browser.type("input[aria-label='Port']", "99999");
            browser.button("Review");
            browser.shown("//*[normalize-space()='The port is a number from 1 to 65535.']");
            browser.replace("input[aria-label='Port']", "9090");
            browser.type("input[aria-label='Metadata']", "badmeta");
            browser.button("Review");
            browser.shown("//*[normalize-space()='Metadata is key=value, separated by commas.']");
            browser.button("Cancel");
            browser.gone("//section[@aria-label='Instance form']");
            assertEquals(List.of(service + "-1"), instanceIds(service));

            browser.button("Register an instance");
            browser.choose("select[aria-label='Node']", NODE);
            browser.type("input[aria-label='Instance ID']", instance);
            browser.type("input[aria-label='Address']", "10.0.0.10");
            browser.type("input[aria-label='Port']", "9090");
            browser.type("input[aria-label='Tags']", "blue, green");
            browser.type("input[aria-label='Metadata']", "team=ops");
            browser.click("//input[@aria-label='Enabled']");
            browser.button("Review");
            browser.shown("//p[normalize-space()='Enabled: no']");
            browser.commit("Register");
            JsonNode registered = instanceOf(service, instance);
            assertEquals(9090, registered.path("port").asInt());
            assertEquals("10.0.0.10", registered.path("address").asText());
            assertEquals(List.of("blue", "green"), StreamSupport.stream(registered.path("tags").spliterator(), false)
                    .map(JsonNode::asText).toList());
            assertEquals("ops", registered.path("metadata").path("team").asText());
            assertFalse(registered.path("enabled").asBoolean());
            browser.closeOutcome();

            browser.button("Enable " + instance);
            browser.shown("//p[normalize-space()='Enabled: no → yes']");
            browser.commit("Enable");
            assertTrue(instanceOf(service, instance).path("enabled").asBoolean());
            browser.closeOutcome();
            browser.reached(instanceOf(service, instance).path("modifyIndex").asLong());

            browser.button("Update " + instance);
            browser.replace("input[aria-label='Port']", "9091");
            browser.button("Review");
            browser.commit("Save");
            assertEquals(9091, instanceOf(service, instance).path("port").asInt());
            assertTrue(instanceOf(service, instance).path("enabled").asBoolean());
            browser.closeOutcome();
            browser.reached(instanceOf(service, instance).path("modifyIndex").asLong());

            browser.button("Disable " + instance);
            browser.commit("Disable");
            assertFalse(instanceOf(service, instance).path("enabled").asBoolean());
            assertEquals(9091, instanceOf(service, instance).path("port").asInt());
            browser.closeOutcome();
            browser.reached(instanceOf(service, instance).required("modifyIndex").asLong());

            browser.button("Deregister " + instance);
            browser.commit("Deregister");
            assertEquals(List.of(service + "-1"), instanceIds(service));
        });
    }

    @Test
    void aPortEditAndTogglePreserveTheInstancesLocation() throws Exception {
        browser.journey("service-location", () -> {
            String service = name();
            String id = openServiceChanges(service);
            reviewPort(id);
            browser.commit("Save");
            JsonNode saved = instanceOf(service, id);
            assertEquals(8082, saved.required("port").asInt());
            assertEquals("dc1", saved.required("datacenter").asText());
            assertEquals("eu-west", saved.required("region").asText());
            browser.closeOutcome();
            browser.reached(saved.required("modifyIndex").asLong());
            browser.button("Disable " + id);
            browser.commit("Disable");
            JsonNode disabled = instanceOf(service, id);
            assertFalse(disabled.required("enabled").asBoolean());
            assertEquals("dc1", disabled.required("datacenter").asText());
            assertEquals("eu-west", disabled.required("region").asText());
        });
    }

    /** A second, service-scoped writer commits while the first operator's review stays open. */
    @Test
    void anEditMustBeReviewedAgainAgainstTheNewRegistration() throws Exception {
        browser.journey("service-edit-conflict", serviceConflict("register"), () -> {
            String service = name();
            String id = openServiceChanges(service);
            reviewPort(id);
            JsonNode other = replaceThroughApi(service, id, false);
            assertServiceConflict("Save");
            assertEquals(other, instanceOf(service, id));
            browser.button("Review again");
            browser.shown("//p[normalize-space()='Port: 9090 → 8082']");
            assertEquals(other, instanceOf(service, id));
            browser.commit("Save");
            JsonNode saved = instanceOf(service, id);
            assertEquals(8082, saved.required("port").asInt());
            assertFalse(saved.required("enabled").asBoolean());
            assertEquals(other.required("tags"), saved.required("tags"));
            assertEquals(other.required("metadata"), saved.required("metadata"));
            assertEquals("dc1", saved.required("datacenter").asText());
            assertEquals("eu", saved.required("region").asText());
        });
    }

    @Test
    void disablingAnInstanceCannotUndoAnotherWritersPortChange() throws Exception {
        browser.journey("service-disable-conflict", serviceConflict("register"), () -> {
            String service = name();
            String id = openServiceChanges(service);
            browser.button("Disable " + id);
            browser.shown("//p[normalize-space()='Enabled: yes → no']");
            JsonNode other = replaceThroughApi(service, id, true);
            assertServiceConflict("Disable");
            assertEquals(other, instanceOf(service, id));
        });
    }

    @Test
    void aDeregistrationReviewCannotDeleteANewInstanceUnderTheOldId() throws Exception {
        browser.journey("service-removal-conflict", serviceConflict("deregister"), () -> {
            String service = name();
            String id = openServiceChanges(service);
            long before = instanceOf(service, id).required("createIndex").asLong();
            browser.button("Deregister " + id);
            browser.shown("//section[@aria-label='Deregister " + id + "']");
            deregister(id);
            JsonNode replacement = replaceThroughApi(service, id, true);
            assertTrue(replacement.required("createIndex").asLong() > before);
            assertServiceConflict("Deregister");
            assertEquals(replacement, instanceOf(service, id));
        });
    }

    @Test
    void aSaveCannotBringBackAnInstanceRemovedDuringReview() throws Exception {
        browser.journey("service-deleted-conflict", serviceConflict("register"), () -> {
            String service = name();
            String id = openServiceChanges(service);
            reviewPort(id);
            deregister(id);
            assertFalse(instanceIds(service).contains(id));
            assertServiceConflict("Save");
            assertFalse(instanceIds(service).contains(id));
        });
    }

    @Test
    void registrationCannotReplaceAnInstanceCreatedDuringReview() throws Exception {
        browser.journey("service-create-conflict", serviceConflict("register"), () -> {
            String service = name();
            openServiceChanges(service);
            String id = service + "-3";
            browser.button("Register an instance");
            browser.choose("select[aria-label='Node']", NODE);
            browser.type("input[aria-label='Instance ID']", id);
            browser.type("input[aria-label='Address']", "10.0.0.9");
            browser.type("input[aria-label='Port']", "8082");
            browser.button("Review");
            browser.shown("//section[@aria-label='Register an instance']");
            JsonNode other = replaceThroughApi(service, id, true);
            assertServiceConflict("Register");
            assertEquals(other, instanceOf(service, id));
        });
    }

    /** Keep a sibling registered so the whole service page stays open after removal of the instance under review. */
    private static String openServiceChanges(String service) {
        browser.register(service);
        String id = service + "-2";
        registerInstance(service, id, "eu-west", 8081, true);
        browser.signIn(browser.ui(), MANAGEMENT);
        browser.page.get(browser.ui() + "services/" + service);
        browser.click("//div[@role='tab' and normalize-space()='Changes']");
        return id;
    }

    private static void reviewPort(String id) {
        browser.button("Update " + id);
        browser.replace("input[aria-label='Port']", "8082");
        browser.button("Review");
        browser.shown("//p[normalize-space()='Port: 8081 → 8082']");
    }

    private static JsonNode replaceThroughApi(String service, String id, boolean enabled) {
        JsonNode writer = tokenWith(name(), "{\"service\":{\"" + service + "\":{\"policy\":\"write\"}}}");
        try {
            String body = """
                    {"service":{"serviceId":"%s","serviceName":"%s","address":"10.0.0.9","port":9090,
                    "tags":["green"],"metadata":{"team":"platform"},"enabled":%s,"datacenter":"dc1","region":"eu"}}"""
                    .formatted(id, service, enabled);
            assertEquals(200, status(browser.as(writer.required("secretId").asText(), "PUT", "/v1/catalog/register", body)));
            JsonNode current = instanceOf(service, id);
            assertEquals(9090, current.required("port").asInt());
            browser.reached(current.required("modifyIndex").asLong());
            return current;
        } finally {
            deleteWithItsPolicy(writer);
        }
    }

    private static List<Pattern> serviceConflict(String route) {
        return List.of(refused(browser.ui(), "/v1/catalog/" + route, 409, "Conflict"));
    }

    private static void assertServiceConflict(String action) {
        String outcome = browser.submit(action);
        assertTrue(outcome.startsWith("Rejected: it conflicts with the current state (service_conflict)"), outcome);
        assertFalse(browser.present("//section[@aria-label='Outcome']//button[normalize-space()='Submit again']"));
    }

    /**
     * The Services list, and a service's page tab by tab, against what the catalog holds: a service in each health,
     * what needs attention first though the names run the other way; then the critical one's page, opened by its link,
     * left by the page's own link and opened again, with its two instances, their check, tags, metadata, indexes and
     * events, and what a token that may only read it may do, explained.
     */
    @Test
    void theServicesListAndAServicesPageShowWhatTheCatalogHolds() throws Exception {
        String ui = browser.ui();
        String base = name();
        browser.journey("services", () -> {
            Map<String, String> services = registerAServiceInEachHealth(base);
            String service = services.get("CRITICAL");
            registerInstance(service, service + "-b", "us-east", 8082, false);
            JsonNode reader = tokenWith(base, "{\"service\":{\"" + service + "\":{\"policy\":\"read\"}}}");
            browser.signIn(ui, MANAGEMENT);
            browser.shown("//h2[normalize-space()='Services']");

            browser.reads("//tbody/tr[td[1][starts-with(normalize-space(), '" + base + "-')]]/td", () -> {
                List<String> rows = new ArrayList<>();
                services.forEach((health, listed) -> {
                    boolean two = listed.equals(service);
                    rows.addAll(List.of(listed, healthLabel(health), two ? "2" : "1",
                            two ? "1 critical, 1 unknown" : "1 " + health.toLowerCase(Locale.ROOT),
                            "tag-of-" + listed, "default / default", two ? "dc1 / eu-west, us-east" : "dc1 / eu-west",
                            "Changed at index " + summaryOf(listed).path("modifyIndex").asLong()));
                });
                return rows;
            });

            browser.click("//td//a[normalize-space()='" + service + "']");
            browser.shown("//h2[normalize-space()='Service: " + service + "']");
            assertTrue(browser.page.getCurrentUrl().endsWith("/ui/services/" + service), browser.page.getCurrentUrl());
            browser.click("//a[normalize-space()='Services' and not(ancestor::nav)]");
            browser.shown("//h2[normalize-space()='Services']");
            browser.click("//td//a[normalize-space()='" + service + "']");
            browser.shown("//h2[normalize-space()='Service: " + service + "']");

            browser.reads(OPEN_TAB + "//tr/*", () -> List.of("Tenant / namespace", "default / default",
                    "Health", healthLabel("CRITICAL"), "Instances", "2, 1 enabled",
                    "Datacenter / region", "dc1 / eu-west, dc1 / us-east"));

            openTab("Instances");
            browser.reads(OPEN_TAB + "//tbody/tr/td", () -> cells(healthOf(service), entry -> {
                JsonNode instance = entry.path("service");
                return List.of(instance.path("serviceId").asText(),
                        instance.path("address").asText() + ":" + instance.path("port").asInt(),
                        instance.path("nodeId").asText(), capitalised(entry.path("nodeStatus").asText()),
                        healthLabel(instance.path("health").asText()),
                        instance.path("enabled").asBoolean() ? "Enabled" : "Disabled");
            }));

            openTab("Health Checks");
            browser.reads(OPEN_TAB + "//tbody/tr/td", () -> cells(healthOf(service), entry ->
                    cells(entry.path("checks"), check -> List.of(entry.path("service").path("serviceId").asText(),
                            check.path("checkId").asText(), healthLabel(check.path("status").asText()), "Required",
                            resultOf(check), check.path("output").asText()))));

            openTab("Metadata");
            browser.reads(OPEN_TAB + "//div[contains(concat(' ', @class, ' '), ' ant-descriptions-title ')]",
                    () -> List.of(service + "-a", service + "-b"));
            browser.reads(OPEN_TAB + "//tr/*", () -> cells(healthOf(service), entry -> List.of(
                    "Tags", "tag-of-" + service, "Metadata", "owner=" + entry.path("service").path("serviceId").asText(),
                    "Indexes", "Created at index " + entry.path("service").path("createIndex").asLong()
                            + ", modified at index " + entry.path("service").path("modifyIndex").asLong())));

            openTab("Events");
            browser.reads(OPEN_TAB + "//tbody/tr/td", () -> eventRows("service=" + service));

            openTab("Access");
            assertEquals(service, browser.page.findElement(By.cssSelector(EXPLAIN + "input[aria-label='Resource name']"))
                    .getDomProperty("value"));
            String rule = "decided by the rule service " + service + ": read of policy " + base + ".";
            explain(reader, "read", "Allowed: " + rule);
            explain(reader, "write", "Denied: " + rule);

            deregister(service + "-b");
            services.values().forEach(listed -> deregister(listed + "-a"));
            deleteWithItsPolicy(reader);
        });
    }

    /**
     * Nodes and Clients, and Health Checks, against what the servers answer: the servers and the client nodes, with
     * the services and failing checks counted on each, and what a token that may only read a node may do, explained;
     * then every check, what needs attention first, and those each status and each text leaves, alone and together, to a
     * check's service opened by its link. No check is ever listed as unknown: one never observed is not listed.
     *
     * <p>A server's match index, lag and last contact move from one read to the next and are not compared here.
     */
    @Test
    void theNodesAndHealthChecksPagesShowWhatTheServersHoldAndFilterIt() throws Exception {
        String ui = browser.ui();
        String base = name();
        browser.journey("nodes-and-checks", () -> {
            Map<String, String> services = registerAServiceInEachHealth(base);
            JsonNode reader = tokenWith(base, "{\"node\":{\"" + NODE + "\":{\"policy\":\"read\"}}}");
            browser.signIn(ui, MANAGEMENT);

            browser.click("//nav[@aria-label='Primary']//a[normalize-space()='Nodes and Clients']");
            browser.shown("//h2[normalize-space()='Nodes and Clients']");
            browser.reads(tableUnder("Servers") + "/tbody/tr/td[position() <= 5]", () -> cells(
                    browser.json("GET", "/v1/operator/raft/members", null).path("servers"), server -> List.of(
                            server.path("name").asText(), server.path("address").asText(),
                            server.path("leader").asBoolean() ? "Leader" : "Follower",
                            server.path("voter").asBoolean() ? "Voter" : "Non-voter",
                            server.path("reachable").isNull() ? "Known to the leader"
                                    : server.path("reachable").asBoolean() ? "Reachable" : "Unreachable")));
            browser.reads(tableUnder("Clients") + "/tbody/tr/td", () -> cells(
                    browser.json("GET", "/v1/catalog/nodes", null), DockerAdminUiBrowserTest::nodeCells));

            browser.replace(EXPLAIN + "input[aria-label='Resource name']", NODE);
            String rule = "decided by the rule node " + NODE + ": read of policy " + base + ".";
            explain(reader, "read", "Allowed: " + rule);
            explain(reader, "write", "Denied: " + rule);

            browser.click("//nav[@aria-label='Primary']//a[normalize-space()='Health Checks']");
            browser.shown("//h2[normalize-space()='Health Checks']");
            browser.reads("//span[contains(., ' checks: ')]", () -> {
                List<String> counts = new ArrayList<>();
                for (String health : HEALTHS) {
                    int count = checksIn(health).size();
                    if (count > 0) counts.add(count + " " + health.toLowerCase(Locale.ROOT));
                }
                return List.of(checksIn("ANY").size() + " checks: " + String.join(", ", counts));
            });
            checksShown(() -> checksIn("ANY"));

            for (String health : HEALTHS) {
                browser.click("//label[normalize-space()='" + capitalised(health) + "']");
                checksShown(() -> checksIn(health));
            }
            browser.click("//label[normalize-space()='All']");
            checksShown(() -> checksIn("ANY"));

            String warned = services.get("WARNING");
            for (String text : List.of(warned, warned + "-a", "check-of-" + warned,
                    ("output of " + warned).toUpperCase(Locale.ROOT))) {
                browser.replace("input[aria-label='Filter']", text);
                checksShown(() -> checksOf(warned));
            }
            browser.replace("input[aria-label='Filter']", NODE);
            checksShown(() -> checksIn("ANY"));
            browser.replace("input[aria-label='Filter']", "output of nothing");
            checksShown(List::of);

            String critical = services.get("CRITICAL");
            browser.replace("input[aria-label='Filter']", critical);
            browser.click("//label[normalize-space()='Passing']");
            checksShown(List::of);
            browser.click("//label[normalize-space()='Critical']");
            checksShown(() -> checksOf(critical));
            browser.click("//td//a[normalize-space()='" + critical + "']");
            browser.shown("//h2[normalize-space()='Service: " + critical + "']");

            services.values().forEach(service -> deregister(service + "-a"));
            deleteWithItsPolicy(reader);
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
            browser.replace("input[aria-label='Lock delay']", "PT0.000000125S");
            reviewSession();
            browser.shown("//p[contains(., '125 ns')]");
            browser.commit("Create");
            browser.click("//a[normalize-space()='Open the session']");
            browser.shown("//h2[normalize-space()='Session " + session + "']");
            String id = browser.text("//dd[@data-field='ID']");
            assertTrue(sessionIds().contains(id), id);
            assertEquals(125L, browser.json("GET", "/v1/session/info/" + id, null)
                    .get(0).required("LockDelay").asLong());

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
     * The form to create a session says what is wrong with its node, TTL and lock delay and, cancelled there or at its
     * review, creates nothing; then a session is created with a lock delay of its own and the behaviour that deletes its
     * keys, its review saying both, and a key it holds is deleted when it is destroyed.
     */
    @Test
    void aSessionIsNotCreatedFromAWrongFormAndDeletesItsKeysWhenItIsToldTo() throws Exception {
        String ui = browser.ui();
        String session = name();
        String key = name();
        String wrongTtl = "A TTL is a duration from 10s to 24h, such as 30s, or none.";
        String wrongDelay = "A lock delay is a duration from 0s to 60s, such as 15s.";
        String once = "It is created once: an unknown outcome is settled by reading the sessions, never by sending it again.";
        browser.journey("session-creation", () -> {
            browser.register(name());
            browser.signIn(ui, MANAGEMENT);
            browser.page.get(ui + "sessions");

            browser.button("Create a session");
            browser.type("input[aria-label='Name']", session);
            browser.type("input[aria-label='TTL']", "9s");
            browser.replace("input[aria-label='Lock delay']", "61s");
            browser.button("Review");
            problemsShown("Choose the node the session is bound to.", wrongTtl, wrongDelay);
            browser.choose("select[aria-label='Bound to node']", NODE);
            browser.replace("input[aria-label='TTL']", "25h");
            browser.replace("input[aria-label='Lock delay']", "soon");
            browser.button("Review");
            problemsShown(wrongTtl, wrongDelay);
            browser.button("Cancel");
            browser.gone("//select[@aria-label='Bound to node']");
            assertTrue(sessionNamed(session).isMissingNode(), "a form cancelled creates no session");

            browser.button("Create a session");
            assertEquals(List.of("", "", "15s"), List.of(held("input[aria-label='Name']"),
                    held("input[aria-label='TTL']"), held("input[aria-label='Lock delay']")));
            browser.choose("select[aria-label='Bound to node']", NODE);
            browser.type("input[aria-label='Name']", session);
            reviewSession();
            reviewSays("Create a session on " + NODE,
                    "It has no TTL: it lasts until it is destroyed, or its node fails or leaves.",
                    "When it ends, the keys it holds are released, keeping their values, and none can be acquired again "
                            + "for 15 s.", once);
            browser.button("Cancel");
            browser.gone("//section[@aria-label='Create a session on " + NODE + "']");
            assertTrue(sessionNamed(session).isMissingNode(), "a review cancelled creates no session");

            browser.button("Create a session");
            browser.choose("select[aria-label='Bound to node']", NODE);
            browser.type("input[aria-label='Name']", session);
            browser.type("input[aria-label='TTL']", "60s");
            browser.replace("input[aria-label='Lock delay']", "20s");
            browser.choose("select[aria-label='Behaviour']", "delete");
            reviewSession();
            reviewSays("Create a session on " + NODE, "It lapses unless renewed within twice its TTL, 120 s; the "
                    + "interface does not renew it.", "When it ends, the keys it holds are deleted.", once);
            browser.commit("Create");
            JsonNode created = sessionNamed(session);
            assertEquals(NODE, created.path("Node").asText());
            assertEquals("1m0s", created.path("TTL").asText());
            assertEquals(Duration.ofSeconds(20).toNanos(), created.path("LockDelay").asLong());
            assertEquals("delete", created.path("Behavior").asText());

            String id = created.path("ID").asText();
            assertAcquires(key, id, "held");
            browser.click("//a[normalize-space()='Open the session']");
            browser.shown("//h2[normalize-space()='Session " + session + "']");
            browser.button("Destroy");
            reviewSays("Destroy session " + id, "It holds 1 key: " + key + " in default/default.", "They are deleted.",
                    "A process that held them through this session loses them at once; its lock delay is 20 s.");
            browser.commit("Destroy");
            assertTrue(sessionNamed(session).isMissingNode(), "destroyed");
            assertNull(browser.raw(key), "its behaviour deletes the key it held");
        });
    }

    /**
     * The Sessions pages of the leader, which alone knows when a session lapses, and of a follower, which says so: every
     * session's row against what the server asked holds, the time left counted down to the deadline the leader keeps, and
     * the sessions of one node; a session's page, opened by its link, with its fields, the keys it holds in two scopes,
     * one opened in its own by its link, and its events; and why each of three sessions ended: destroyed on its page, by
     * its node leaving the catalog while its page is open, and by its TTL.
     */
    @Test
    void theSessionsPagesShowWhatTheLeaderKeepsOfThemAndWhyEachEnded() throws Exception {
        String leader = browser.leader();
        String follower = leader.equals("server1") ? "server2" : "server1";
        String ui = browser.ui(leader);
        String node = name();
        String session = name();
        String key = name();
        String tenant = name();
        String namespace = name();
        String[] scope = {"X-Qraft-Tenant", tenant, "X-Qraft-Namespace", namespace};
        browser.journey("sessions-pages", () -> {
            browser.register(name());
            browser.register(name(), "X-Qraft-Node", node);
            createScope(tenant, namespace);
            String holder = createSession("{\"Node\":\"" + NODE + "\",\"Name\":\"" + session + "\",\"TTL\":\"5m\"}");
            String bound = createSession("{\"Node\":\"" + node + "\",\"LockDelay\":\"0s\",\"Behavior\":\"delete\"}");
            String lapsing = createSession("{\"Node\":\"" + NODE + "\",\"Name\":\"" + name() + "\",\"TTL\":\"10s\"}");
            assertAcquires(key, holder, "in the default scope");
            assertAcquires(key, holder, "in the tenant", scope);

            browser.signIn(browser.ui(follower), MANAGEMENT);
            browser.page.get(browser.ui(follower) + "sessions");
            browser.shown("//*[normalize-space()='This server does not lead, so it cannot say when sessions lapse: only "
                    + "the leader keeps their timers.']");
            sessionsShown(follower, null);
            browser.reads(sessionRow(holder) + "/td[7]", () -> List.of("Known to the leader"));

            browser.signIn(ui, MANAGEMENT);
            browser.click("//nav[@aria-label='Primary']//a[normalize-space()='Sessions']");
            browser.shown("//h2[normalize-space()='Sessions']");
            sessionsShown(leader, null);
            timeLeftShown(sessionRow(holder) + "/td[7]", () -> sessionOn(leader, holder).path("ExpiresAt"));
            browser.reads(sessionRow(bound) + "/td[7]", () -> List.of("No TTL"));

            browser.type("input[aria-label='Node']", node);
            browser.reads("//table[@aria-label='Sessions']/tbody/tr/td[1]", () -> List.of(bound));
            sessionsShown(leader, node);
            browser.replace("input[aria-label='Node']", "no-" + node);
            browser.reads("//table[@aria-label='Sessions']//td",
                    () -> List.of("No session is bound to node no-" + node + "."));
            browser.replace("input[aria-label='Node']", "");
            sessionsShown(leader, null);

            browser.click(sessionRow(holder) + "//a");
            browser.shown("//h2[normalize-space()='Session " + session + "']");
            assertEquals(ui + "sessions/" + holder, browser.page.getCurrentUrl());
            browser.click("//a[normalize-space()='All sessions']");
            browser.shown("//h2[normalize-space()='Sessions']");
            browser.click(sessionRow(holder) + "//a");
            browser.reads("//div[dd[@data-field != 'Lapses']]/*", () -> List.of("ID", holder, "Name", session,
                    "Node", NODE, "Behaviour", "Release its keys", "TTL", "5m0s", "Lock delay", "15 s",
                    "Created at index", sessionOn(leader, holder).path("CreateIndex").asText(),
                    "Last renewed", "Not renewed since this leader was elected"));
            browser.shown("//dd[@data-field='Lapses' and starts-with(normalize-space(), '"
                    + utc(sessionOn(leader, holder).path("ExpiresAt")) + ", in ')]");
            timeLeftShown("//dd[@data-field='Lapses']", () -> sessionOn(leader, holder).path("ExpiresAt"));
            browser.reads(tableUnder("Recent events") + "/tbody/tr/td", () -> eventRows(leader, "session=" + holder));

            browser.reads("//table[@aria-label='Held keys']/tbody/tr/td", () -> cells(
                    browser.readFrom(leader, "/v1/internal/ui/locks?session=" + holder).path("Held"), entry ->
                            List.of(key, scopeOf(entry), entry.path("LockIndex").asText(),
                                    entry.path("ModifyIndex").asText())));
            browser.click("//table[@aria-label='Held keys']//tr[td[2][normalize-space()='" + tenant + "/" + namespace
                    + "']]//a");
            browser.shown("//h2[normalize-space()='" + key + "']");
            browser.reads("//dd[@data-field='Scope']", () -> List.of(tenant + "/" + namespace));
            browser.reads("//pre[@aria-label='Value']", () -> List.of("in the tenant"));

            browser.page.get(ui + "sessions/" + holder);
            browser.button("Destroy");
            browser.commit("Destroy");
            endedShown(holder, "It was destroyed.");
            browser.reads(tableUnder("Recent events") + "/tbody/tr/td", () -> eventRows(leader, "session=" + holder));

            browser.page.get(ui + "sessions/" + bound);
            browser.shown("//h2[normalize-space()='Session " + bound + "']");
            browser.reads("//dd[@data-field='Lapses']", () -> List.of("Never: it has no TTL"));
            browser.json("PUT", "/v1/catalog/deregister", "{}", "X-Qraft-Node", node);
            endedShown(bound, "Its node failed or left the catalog.");

            // It lapses twice its TTL, 20 s, after its creation, so it has mostly run out by now.
            browser.page.get(ui + "sessions/" + lapsing);
            endedShown(lapsing, "Its TTL lapsed without a renewal.");
            browser.api("DELETE", "/v1/tenant/" + tenant, null);
        });
    }

    /**
     * A session's page of the leader once the session is renewed: through the page, whose own change it must show at once,
     * and by the process that holds the session, as a client does every half TTL. A page that kept the old deadline would
     * say that a session being renewed is about to lapse. A renewal is kept by the leader alone and moves no index, so
     * the page cannot learn of it from a blocking read.
     */
    @Test
    void aSessionsPageShowsItsRenewals() throws Exception {
        String leader = browser.leader();
        String ui = browser.ui(leader);
        browser.journey("session-renewal", () -> {
            browser.register(name());
            String id = createSession("{\"Node\":\"" + NODE + "\",\"Name\":\"" + name() + "\",\"TTL\":\"5m\"}");
            browser.signIn(ui, MANAGEMENT);
            browser.page.get(ui + "sessions/" + id);
            browser.reads("//dd[@data-field='Last renewed']",
                    () -> List.of("Not renewed since this leader was elected"));
            assertAll(() -> {
                browser.button("Renew");
                reviewSays("Renew session " + id,
                        "It lapses twice its TTL, 600 s, after the leader takes the renewal.");
                browser.commit("Renew");
                browser.closeOutcome();
                renewalShown(leader, id, Duration.ofSeconds(5));
            }, () -> {
                // Shown to the second, so renewed until the leader has it in another second than the renewal before.
                String before = utc(sessionOn(leader, id).path("RenewedAt"));
                await().atMost(WAIT).pollInterval(Duration.ofMillis(250)).until(() -> {
                    browser.json("PUT", "/v1/session/renew/" + id, null);
                    return !before.equals(utc(sessionOn(leader, id).path("RenewedAt")));
                });
                renewalShown(leader, id, Duration.ofSeconds(15));
            });
            browser.json("PUT", "/v1/session/destroy/" + id, null);
        });
    }

    /**
     * The Locks page against what the servers hold: the keys held in every scope, each opened in its own by its link, and
     * its session by another; while the page is open a key is released, and a session ends, whose key then waits out its
     * lock delay, counted down, and which is listed first among the sessions that ended, with why.
     */
    @Test
    void theLocksPageShowsTheKeysHeldTheirLockDelaysAndTheSessionsThatEnded() throws Exception {
        String server = "server1";
        String ui = browser.ui(server);
        String key = name();
        String freed = name();
        String tenant = name();
        String namespace = name();
        String[] scope = {"X-Qraft-Tenant", tenant, "X-Qraft-Namespace", namespace};
        String heldKeys = "//table[@aria-label='Held keys']/tbody/tr";
        String delayed = "//table[@aria-label='Lock delays']/tbody/tr[td[1][normalize-space()='" + freed + "']]";
        String ended = "//table[@aria-label='Recent invalidations']/tbody/tr";
        Supplier<List<String>> heldRows = () -> cells(browser.readFrom(server, "/v1/internal/ui/locks").path("Held"),
                entry -> List.of(entry.path("Key").asText(), scopeOf(entry), entry.path("Session").asText(),
                        entry.path("LockIndex").asText(), entry.path("ModifyIndex").asText()));
        Supplier<List<String>> endedRows = () -> cells(eventsOf(server, "type=session.destroyed"),
                event -> List.of(event.path("event").path("id").asText(),
                        whyEnded(event.path("event").path("reason").asText()), utc(event.path("observedAt"))));
        browser.journey("locks", () -> {
            browser.register(name());
            createScope(tenant, namespace);
            String holder = sessionWithLockDelay("0s");
            // The longest delay the server gives, so that it still runs when the page is read.
            String ending = sessionWithLockDelay("60s");
            assertAcquires(key, holder, "in the default scope");
            assertAcquires(key, holder, "in the tenant", scope);
            assertAcquires(freed, ending, "freed");
            browser.signIn(ui, MANAGEMENT);
            browser.click("//nav[@aria-label='Primary']//a[normalize-space()='Locks']");
            browser.shown("//h2[normalize-space()='Locks']");
            browser.reads(heldKeys + "/td", heldRows);
            browser.reads(ended + "/td", endedRows);

            browser.json("PUT", "/v1/session/destroy/" + ending, null);
            browser.reads(heldKeys + "/td", heldRows);
            browser.gone(heldKeys + "[td[1][normalize-space()='" + freed + "']]");
            browser.reads(delayed + "/td[position() <= 3]",
                    () -> List.of(freed, "default/default", utc(lockDelayOf(freed))));
            timeLeftShown(delayed + "/td[4]", () -> lockDelayOf(freed));
            browser.reads(ended + "/td", endedRows);
            browser.reads(ended + "[1]/td[position() <= 2]", () -> List.of(ending, "It was destroyed."));

            browser.click(heldKeys + "[td[2][normalize-space()='" + tenant + "/" + namespace + "']]/td[1]//a");
            browser.shown("//h2[normalize-space()='" + key + "']");
            browser.reads("//dd[@data-field='Scope']", () -> List.of(tenant + "/" + namespace));
            browser.reads("//pre[@aria-label='Value']", () -> List.of("in the tenant"));

            browser.page.get(ui + "locks");
            browser.click(delayed + "/td[1]//a");
            browser.shown("//h2[normalize-space()='" + freed + "']");
            browser.reads("//pre[@aria-label='Value']", () -> List.of("freed"));

            browser.page.get(ui + "locks");
            browser.click(heldKeys + "[td[1][normalize-space()='" + key + "']]/td[3]//a");
            browser.reads("//dd[@data-field='ID']", () -> List.of(holder));

            browser.page.get(ui + "locks");
            browser.click(ended + "//a[normalize-space()='" + ending + "']");
            endedShown(ending, "It was destroyed.");

            browser.page.get(ui + "locks");
            browser.reads(heldKeys + "/td", heldRows);
            assertTrue(browser.json("PUT", "/v1/kv/" + key + "?release=" + holder, "released").asBoolean());
            browser.gone(heldKeys + "[td[1][normalize-space()='" + key + "'] and td[2][normalize-space()='default/default']]");
            browser.reads(heldKeys + "/td", heldRows);

            browser.json("PUT", "/v1/session/destroy/" + holder, null);
            browser.api("DELETE", "/v1/tenant/" + tenant, null);
        });
    }

    /** A key watch survives reloading its address and reports byte lengths and indexes without exposing either value. */
    @Test
    void aKeyWatchFollowsTheKeyAtItsSavedAddress() throws Exception {
        String folder = name() + "/";
        String key = folder + "config.json";
        try {
            browser.journey("watch-key", () -> {
                browser.put(key, "x");
                // The index of the store now differs from the key's own modification index.
                browser.put(folder + "other", "another key");
                openWatches();
                browser.button("Start watching");
                watchRefused("Name the key to watch.");
                String start = "Watching the key " + key + WATCH_SCOPE;
                startWatch("key", key, start);
                watchedKey(key, "x");

                browser.page.navigate().refresh();
                watchStarted("key", key, start);
                watchedKey(key, "x");
                browser.put(key, "grüße");
                watchedKey(key, "grüße");
                checkIndexedLog(2);
                assertFalse(browser.text("//table[@aria-label='Watch log']").contains("grüße"));
            });
        } finally {
            clearWatchedFolder(folder);
        }
    }

    /** A prefix includes descendants below the first folder. Each change must arrive before the next is made. */
    @Test
    void aPrefixWatchNamesTheKeysAddedAndRemoved() throws Exception {
        String prefix = name() + "/";
        String first = prefix + "a";
        String nested = prefix + "sub/b";
        String path = "/v1/kv/" + prefix + "?keys";
        try {
            browser.journey("watch-prefix", () -> {
                browser.put(first, "first");
                openWatches();
                startWatch("prefix", prefix, "Watching the keys under " + prefix + WATCH_SCOPE);
                indexedDelivery(path, keys -> {
                    assertEquals(List.of(first), cells(keys, key -> List.of(key.asText())));
                    return "1 key under " + prefix + ".";
                });
                browser.put(nested, "nested");
                indexedDelivery(path, keys -> {
                    assertEquals(List.of(first, nested), cells(keys, key -> List.of(key.asText())));
                    return "2 keys under " + prefix + "; added " + nested + ".";
                });
                assertTrue(browser.json("DELETE", "/v1/kv/" + first, null).asBoolean());
                indexedDelivery(path, keys -> {
                    assertEquals(List.of(nested), cells(keys, key -> List.of(key.asText())));
                    return "1 key under " + prefix + "; removed " + first + ".";
                });
                checkIndexedLog(3);
            });
        } finally {
            clearWatchedFolder(prefix);
        }
    }

    /** A service watch rejects a blank name and reports a check's first observation and a second instance. */
    @Test
    void aServiceWatchShowsTheHealthOfItsInstances() throws Exception {
        String service = name();
        String path = "/v1/health/service/" + service;
        browser.journey("watch-service", () -> {
            registerInstance(service, service + "-a", "eu-west", 8081, true);
            try {
                openWatches();
                browser.choose(WATCH_TARGET, "service");
                browser.type(WATCH_NAME, "   ");
                browser.button("Start watching");
                watchRefused("Name the service to watch.");
                startWatch("service", "  " + service + "  ", "Watching the service " + service + WATCH_SCOPE);
                indexedDelivery(path, entries -> {
                    assertEquals(List.of("UNKNOWN"), watchedHealth(entries));
                    return "1 instance: 1 unknown.";
                });
                observe(service, "CRITICAL");
                indexedDelivery(path, entries -> {
                    assertEquals(List.of("CRITICAL"), watchedHealth(entries));
                    return "1 instance: 1 critical.";
                });
                registerInstance(service, service + "-b", "us-east", 8082, true);
                try {
                    indexedDelivery(path, entries -> {
                        assertEquals(List.of("CRITICAL", "UNKNOWN"), watchedHealth(entries));
                        return "2 instances: 1 critical, 1 unknown.";
                    });
                    checkIndexedLog(3);
                } finally {
                    deregister(service + "-b");
                }
            } finally {
                deregister(service + "-a");
            }
        });
    }

    /** The sessions watch counts the whole list but names only the session created and then destroyed. */
    @Test
    void aSessionsWatchShowsTheSessionThatCameAndWent() throws Exception {
        String service = name();
        browser.journey("watch-sessions", () -> {
            browser.register(service);
            try {
                openWatches();
                startWatch("sessions", "", "Watching the sessions, which belong to no scope, at default consistency.");
                indexedDelivery("/v1/internal/ui/sessions", answer -> sessionCount(answer) + ".");
                String id = sessionWithLockDelay("0s");
                try {
                    watchedSessionChange(id, true);
                } finally {
                    assertTrue(browser.json("PUT", "/v1/session/destroy/" + id, null).asBoolean());
                }
                watchedSessionChange(id, false);
                checkIndexedLog(3);
            } finally {
                deregister(service + "-1");
            }
        });
    }

    /** The event stream follows the initial journal read with one delivery per commit, newest first. */
    @Test
    void anEventWatchDeliversEachKeyEventOnceInOrder() throws Exception {
        String key = name();
        browser.journey("watch-events", () -> {
            openWatches();
            int before = journalSize();
            startWatch("events", "", "Watching the answering server's event journal; the consistency chosen does not "
                    + "apply to it.");
            String initial = browser.text(WATCH_ROWS + "[td[2]='Delivered' and td[3]='—' and "
                    + "starts-with(td[4], 'Read the journal: ')]/td[4]");
            // Even asking for the journal produces an audit event. Bound the page's count by reads on either side.
            int after = journalSize();
            Matcher count = Pattern.compile("Read the journal: (\\d+) events?\\.").matcher(initial);
            assertTrue(count.matches(), initial);
            int read = Integer.parseInt(count.group(1));
            assertTrue(before <= read && read <= after, initial + " expected between " + before + " and " + after);
            browser.put(key, "event value");
            try {
                watchedEvents(key, List.of("key.set"));
            } finally {
                assertTrue(browser.json("DELETE", "/v1/kv/" + key, null).asBoolean());
            }
            watchedEvents(key, List.of("key.deleted", "key.set"));
            checkWatchLog(3);
        });
    }

    /** All three links out of Cluster Overview, with the leader's progress, storage and newest system events. */
    @Test
    void theOverviewAndItsLinksShowWhatTheLeaderHolds() throws Exception {
        browser.journey("cluster-overview", () -> {
            String leader = browser.leader();
            browser.register(name());
            // The ACL cluster snapshots every five entries. Give even the first journey a snapshot to check.
            String key = name();
            for (int i = 0; i < 6; i++) browser.put(key, "revision " + i);
            await().atMost(WAIT).until(() -> browser.readFrom(leader, STORAGE).path("snapshotLastIndex").asLong() > 0);

            pauseOn(leader);
            openPage("Cluster Overview");
            overviewShown(leader);
            followLink("Raft Members", "Raft Members");
            membersShown(leader, true, true);
            openPage("Nodes and Clients");
            membersShown(leader, true, false);

            openPage("Cluster Overview");
            // Let this overview finish, then require a fresh answer on Storage & Snapshots itself.
            raftRead(STORAGE);
            followLink("Storage & Snapshots", "Storage & Snapshots");
            storageShown(leader);
            openPage("Cluster Overview");
            followLink("All events", "Events");
            browser.shown("//span[starts-with(., 'Paused at cursor ')]");
            browser.shown("//tr[@data-row-key]");
        });
    }

    /** A follower gives the configuration and names the leader, with no invented progress on either page. */
    @Test
    void aFollowerSaysWhichServerKnowsTheProgress() throws Exception {
        browser.journey("follower-progress", () -> {
            String leader = browser.leader();
            String follower = leader.equals("server1") ? "server2" : "server1";
            pauseOn(follower);
            openPage("Nodes and Clients");
            membersShown(follower, false, false);
            openPage("Raft Members");
            membersShown(follower, false, true);
            assertTrue(browser.text("//*[@aria-label='Progress known to the leader']")
                    .contains(follower + " follows " + leader + ": only the leader knows"));
        });
    }

    /** Every setting, the file and startup time, both sources, their intersection with a name, and the link out. */
    @Test
    void theConfigurationCanBeNarrowedBySourceAndSetting() throws Exception {
        browser.journey("configuration", () -> {
            browser.signIn(browser.ui(), MANAGEMENT);
            openPage("Configuration");
            JsonNode config = browser.readFrom("server1", "/v1/operator/configuration");
            assertEquals("Read by server1 from " + config.required("file").asText()
                            + "; the server was given it at " + utc(config.required("readAt")) + ".",
                    browser.text("//span[starts-with(., 'Read by ')]"));
            JsonNode settings = config.required("settings");
            settingsShown(settings, "", "");
            browser.click("//label[normalize-space()='Configured']");
            settingsShown(settings, "configured", "");
            browser.replace("input[aria-label='Filter settings']", "  RaFt.  ");
            settingsShown(settings, "configured", "raft.");
            browser.click("//label[normalize-space()='Default']");
            settingsShown(settings, "default", "raft.");
            browser.click("//label[normalize-space()='All']");
            settingsShown(settings, "", "raft.");
            browser.replace("input[aria-label='Filter settings']", "");
            settingsShown(settings, "", "");
            followLink("Raft Members", "Raft Members");
            browser.shown("//tr[@data-row-key='server1']");
        });
    }

    /** Narrow an actual mix of domain and audit events and compare the JSON download with the same two commits. */
    @Test
    void theEventsFiltersAndExportKeepOnlyTheEventsChosenInNewestFirstOrder() throws Exception {
        browser.journey("events-filter", () -> {
            String tenant = name();
            String namespace = name();
            String key = name();
            String request = name();
            String[] scope = {"X-Qraft-Tenant", tenant, "X-Qraft-Namespace", namespace};
            createScope(tenant, namespace);
            try {
                browser.put(key, "first", scope);
                browser.put(key, "second", scope);
                browser.readFrom("server1", "/v1/internal/ui/services", "X-Qraft-Tenant", tenant,
                        "X-Qraft-Namespace", namespace, "X-Request-Id", request);
                String tenantQuery = "tenant=" + tenant;
                String query = tenantQuery + "&namespace=" + namespace;
                await().atMost(WAIT).until(() -> eventsOf("server1", query + "&category=audit").stream()
                        .anyMatch(event -> request.equals(event.path("correlationId").asText())));
                List<JsonNode> writes = eventsOf("server1", query + "&category=domain&key=" + key);
                assertEquals(2, writes.size());

                // All events under test are already in the journal. Start on a one-shot read and pause before
                // opening Events, so neither changing category nor cleanup abandons a live stream on loopback.
                browser.signIn(browser.loopbackUi() + "configuration", MANAGEMENT);
                browser.shown("//span[starts-with(., 'Read by server1 from ')]");
                browser.button("Pause live updates");
                browser.shown("//span[.='Live updates paused']");
                openPage("Events");
                browser.shown("//span[starts-with(., 'Paused at cursor ')]");
                eventFilter("Event tenant", " " + tenant + " ");
                browser.reads(ROWS, () -> eventRows("server1", tenantQuery));
                eventFilter("Event namespace", namespace);
                browser.reads(ROWS, () -> eventRows("server1", query));
                browser.chooseIn("Category", "Domain");
                browser.reads(ROWS, () -> eventRows("server1", query + "&category=domain"));
                browser.chooseIn("Least severity", "Warning or worse");
                noEventsShown();
                browser.chooseIn("Least severity", "Any severity");
                browser.reads(ROWS, () -> eventRows("server1", query + "&category=domain"));

                eventFilter("Term", "0");
                noEventsShown();
                eventFilter("Term", writes.getFirst().required("term").asText());
                eventFilter("Least committed index", writes.getFirst().required("committedIndex").asText());
                browser.reads(ROWS, () -> eventCells(writes.getFirst()));
                eventFilter("Least committed index", writes.getLast().required("committedIndex").asText());
                browser.reads(ROWS, () -> cells(writes, DockerAdminUiBrowserTest::eventCells));
                exportShown(writes);

                eventFilter("Least committed index", "");
                eventFilter("Term", "");
                browser.chooseIn("Category", "Audit");
                browser.reads(ROWS, () -> eventRows("server1", query + "&category=audit"));
                eventFilter("Correlation ID", request);
                correlatedEventShown("server1", query, request);
            } finally {
                browser.json("DELETE", "/v1/tenant/" + tenant, null);
            }
        });
    }

    /** A tenant with two namespaces, one containing a service, a free key and a held key. */
    @Test
    void theGovernPagesShowTheHoldingsLinksAndEventsOfEachScope() throws Exception {
        browser.journey("tenancy-pages", () -> {
            String tenant = name();
            String namespace = name();
            String service = name();
            String key = name();
            String[] scope = {"X-Qraft-Tenant", tenant, "X-Qraft-Namespace", namespace};
            createScope(tenant, namespace);
            browser.register(name());
            String holder = sessionWithLockDelay("0s");
            try {
                browser.register(service, scope);
                browser.put(name(), "free", scope);
                assertAcquires(key, holder, "held", scope);
                JsonNode services = browser.json("GET", "/v1/internal/ui/services", null, scope);
                assertEquals(1, services.size());
                browser.signIn(browser.ui(), MANAGEMENT);
                openPage("Tenants");
                cancelCreation(null);
                browser.reads(tableCells("Tenants"), () -> cells(tenants(), DockerAdminUiBrowserTest::tenantCells));
                followLink(tenant, "Tenant " + tenant);
                cancelCreation(tenant);
                browser.reads(tableCells("Namespaces"), () -> namespaceCells(namedIn(tenants(), tenant), false));
                String query = "tenant=" + tenant;
                scopeEventsShown(query);

                String heading = "Namespace " + tenant + "/" + namespace;
                followLink(namespace, heading);
                browser.reads(tableCells("Services"), () -> cells(services, item ->
                        List.of(item.required("name").asText(), item.required("instanceCount").asText())));
                browser.reads(tableCells("Held keys"), () -> {
                    JsonNode held = browser.readFrom("server1", "/v1/internal/ui/locks?session=" + holder).required("Held");
                    assertEquals(1, held.size());
                    assertEquals(tenant + "/" + namespace, scopeOf(held.get(0)));
                    return cells(held, item -> List.of(item.required("Key").asText(), item.required("Session").asText()));
                });
                scopeEventsShown(query + "&namespace=" + namespace);
                String suffix = "?" + query + "&namespace=" + namespace;
                browser.shown("//a[@href='/ui/services/" + service + suffix + "' and normalize-space()='" + service + "']");
                browser.shown("//a[@href='/ui/sessions/" + holder + "' and normalize-space()='" + holder + "']");
                followLink("Tenant " + tenant, "Tenant " + tenant);
                followLink("All tenants", "Tenants");

                openPage("Namespaces");
                browser.reads(tableCells("Namespaces"), () -> cells(tenants(), item -> namespaceCells(item, true)));
                followLink(namespace, heading);
                browser.click("//table[@aria-label='Held keys']//a[normalize-space()='" + key + "']");
                browser.shown("//dd[@data-field='Scope' and normalize-space()='" + tenant + "/" + namespace + "']");
                assertEquals(browser.ui() + "kv" + suffix + "&path=" + key, browser.page.getCurrentUrl());
                browser.page.get("about:blank");
            } finally {
                browser.json("PUT", "/v1/session/destroy/" + holder, null);
                browser.json("DELETE", "/v1/tenant/" + tenant, null);
            }
        });
    }

    /** A forwarded create reports its index. Follow its audit event and the subsequent edit's file record. */
    @Test
    void aCommittedKeyLinksToItsOwnAuditEventAndRecord() throws Exception {
        browser.journey("outcome-audit", () -> {
            String tenant = name();
            String namespace = name();
            String key = name();
            // A follower returns the leader's applied index. A direct write need not report one.
            String follower = browser.leader().equals("server1") ? "server3" : "server1";
            String ui = browser.ui(follower);
            String scope = "tenant=" + tenant + "&namespace=" + namespace;
            String[] headers = {"X-Qraft-Tenant", tenant, "X-Qraft-Namespace", namespace};
            createScope(tenant, namespace);
            try {
                // Give the folder a real entry and wait for the chosen follower to have applied it.
                String other = name();
                browser.put(other, "another key", headers);
                await().atMost(WAIT).until(() -> status(browser.getFrom(follower, MANAGEMENT,
                        "/v1/kv/" + other, headers)) == 200);
                browser.signIn(ui, MANAGEMENT);
                browser.page.get(ui + "kv?" + scope);
                browser.button("Create a key");
                browser.type("input[aria-label='Name']", key);
                browser.type("textarea[aria-label='New value']", "first");
                String create = commitKeyAndReadRequest(key, "Create");
                String index = (String) browser.page.executeScript("return window.writeIndex");
                assertTrue(index != null && Long.parseLong(index) > 0, "the forwarded create's X-Qraft-Index");
                browser.reads("//section[@aria-label='Outcome']//*[contains(concat(' ', @class, ' '), ' ant-alert-message ')]",
                        () -> List.of("Committed and applied at index " + index + "."));
                JsonNode created = browser.readFrom(follower, "/v1/kv/" + key, headers).get(0);
                assertTrue(created.required("ModifyIndex").asLong() <= Long.parseLong(index));
                followLink("Audit events of this request", "Events");
                assertEquals(ui + "events?" + scope + "&category=audit&correlation=" + create,
                        browser.page.getCurrentUrl());
                assertEquals(create, held("input[aria-label='Correlation ID']"));
                correlatedEventShown(follower, scope, create);

                // Only server2 has an audit file. Wait for it to see the forwarded create before opening the edit.
                await().atMost(WAIT).until(() -> {
                    HttpResponse<String> read = browser.getFrom("server2", MANAGEMENT, "/v1/kv/" + key + "?raw", headers);
                    return status(read) == 200 && "first".equals(read.body());
                });
                String fileUi = browser.ui("server2");
                browser.signIn(fileUi, MANAGEMENT);
                browser.page.get(fileUi + "kv?" + scope + "&path=" + key);
                browser.button("Edit");
                browser.replace("textarea[aria-label='New value']", "second");
                String edit = commitKeyAndReadRequest(key, "Save");
                assertFalse(create.equals(edit));
                await().atMost(WAIT).until(() -> "second".equals(browser.raw(key, headers)));
                String filter = "requestId=" + edit;
                // The file sink is asynchronous. Open the page only once the file holds this write.
                JsonNode page = await().atMost(WAIT).until(() -> auditPage(filter),
                        result -> !result.required("Records").isEmpty());
                assertEquals(1, page.path("Records").size());
                JsonNode record = page.path("Records").get(0);
                assertEquals(edit, record.required("RequestId").asText());
                assertEquals(tenant + "/" + namespace, scopeOf(record));
                assertEquals("PUT", record.required("Method").asText());
                assertEquals("/v1/kv", record.required("Route").asText());
                assertEquals(200, record.required("Status").asInt());
                followLink("Audit records of this request", "Audit");
                auditShown(scope + "&" + filter, page);
            } finally {
                browser.json("DELETE", "/v1/tenant/" + tenant, null);
            }
        });
    }

    /** Observe the actual compare-and-set answer independently of the addresses the outcome renders. */
    private static String commitKeyAndReadRequest(String key, String action) {
        browser.button("Review");
        browser.page.executeScript("""
                const path = arguments[0], text = Response.prototype.text;
                Response.prototype.text = function () {
                    const url = new URL(this.url);
                    if (this.ok && url.pathname === path && url.searchParams.has('cas')) {
                        Response.prototype.text = text;
                        window.writeRequest = this.headers.get('X-Request-Id');
                        window.writeIndex = this.headers.get('X-Qraft-Index');
                    }
                    return text.call(this);
                };
                """, "/v1/kv/" + key);
        browser.commit(action);
        String request = (String) browser.page.executeScript("return window.writeRequest");
        assertTrue(request != null && !request.isBlank(), "the committed write's X-Request-Id");
        return request;
    }

    /** A server with no audit file labels the journal's limits and follows a request made after the page opened. */
    @Test
    void theAuditJournalShowsANewRequestWhenThereIsNoFile() throws Exception {
        browser.journey("audit-journal", () -> {
            assertFalse(browser.readFrom("server1", AUDIT).required("Configured").asBoolean());
            browser.signIn(browser.ui(), MANAGEMENT);
            openPage("Audit");
            browser.shown("//span[starts-with(., 'This server writes no audit file:') "
                    + "and contains(., 'it is not a complete record.')]");
            assertTrue(browser.text("//*[@aria-label='Ephemeral journal']").contains("server1 keeps only its last"));
            browser.shown("//span[starts-with(., 'Following from cursor ')]");
            String request = name();
            String tenant = name();
            browser.readFrom("server1", MEMBERS, "X-Request-Id", request, "X-Qraft-Tenant", tenant);
            browser.reads("//tr[@data-row-key and td[8]='" + tenant + " / default']/td", () ->
                    eventCells(auditEvent("server1", "tenant=" + tenant, request)));
            browser.gone("//table[@aria-label='Audit records']");
        });
    }

    /** The file is server2's own. A scope unique to this journey keeps the page boundary fixed as reads are audited. */
    @Test
    void theAuditFileFiltersAndPagesByTheOffsetAndLinksARequestToItsEvent() throws Exception {
        browser.journey("audit-file", () -> {
            String tenant = name();
            String namespace = name();
            String[] scope = {"X-Qraft-Tenant", tenant, "X-Qraft-Namespace", namespace};
            String query = "tenant=" + tenant + "&namespace=" + namespace;
            String address = "inTenant=" + tenant + "&inNamespace=" + namespace;
            String ui = browser.ui("server2");
            createScope(tenant, namespace);
            JsonNode reader = tokenWith(name(), "{\"node\":{\"" + NODE + "\":{\"policy\":\"read\"}}}");
            try {
                // One more allowed request than fits on a page, and a genuine refusal under another principal.
                for (int i = 0; i < 101; i++) browser.readFrom("server2", MEMBERS, scope);
                String accessor = reader.required("accessorId").asText();
                await().atMost(WAIT).until(() -> StreamSupport.stream(
                        browser.readFrom("server2", "/v1/acl/tokens").spliterator(), false)
                        .anyMatch(token -> accessor.equals(token.path("accessorId").asText())));
                assertEquals(403, status(browser.getFrom("server2", reader.required("secretId").asText(), MEMBERS, scope)));
                await().atMost(WAIT).until(() -> browser.readFrom("server2", "/v1/internal/ui/audit?limit=200&" + query)
                        .required("Records").size() == 102);
                JsonNode newest = auditPage(query + "&result=allowed");
                assertEquals(100, newest.required("Records").size());
                long offset = newest.required("Next").asLong();
                assertTrue(offset > 0);
                JsonNode older = auditPage(query + "&result=allowed&from=" + offset);
                assertEquals(1, older.required("Records").size());
                assertTrue(older.required("Next").isNull());

                browser.signIn(ui, MANAGEMENT);
                openPage("Audit");
                browser.shown("//span[contains(., 'in " + newest.required("File").asText() + ", until an operator')]");
                auditField("In tenant", " " + tenant + " ");
                auditField("In namespace", namespace);
                applyResult("allowed");
                auditShown(address + "&result=allowed", newest);
                browser.button("Older records");
                auditShown(address + "&result=allowed&from=" + offset, older);
                browser.gone("//button[normalize-space()='Older records']");
                browser.button("Newest records");
                auditShown(address + "&result=allowed", newest);
                browser.gone("//button[normalize-space()='Newest records']");

                applyResult("failed");
                auditShown(address + "&result=failed", auditPage(query + "&result=failed"));
                applyResult("denied");
                JsonNode denied = auditPage(query + "&result=denied");
                auditShown(address + "&result=denied", denied);
                assertEquals(1, denied.required("Records").size());
                JsonNode record = denied.path("Records").get(0);
                assertEquals(accessor, record.required("AccessorId").asText());
                assertEquals(403, record.required("Status").asInt());
                String request = record.required("RequestId").asText();
                String at = record.required("Timestamp").asText();
                auditField("Principal", accessor);
                auditField("Request ID", request);
                auditField("Method", "GET");
                auditField("Route", "/v1/operator/raft");
                auditField("Before", at);
                applyResult("");
                String filters = "accessor=" + accessor + "&requestId=" + request
                        + "&method=GET&route=%2Fv1%2Foperator%2Fraft&";
                String before = "&before=" + URLEncoder.encode(at, StandardCharsets.UTF_8);
                auditShown(filters + address + before, auditPage(filters + query + before));
                auditField("Before", "");
                browser.button("Apply");
                auditShown(filters + address, auditPage(filters + query));
                followLink(request, "Events");
                assertEquals(ui + "events?category=audit&correlation=" + request, browser.page.getCurrentUrl());
                assertEquals(request, held("input[aria-label='Correlation ID']"));
                correlatedEventShown("server2", query, request);
            } finally {
                deleteWithItsPolicy(reader);
                browser.json("DELETE", "/v1/tenant/" + tenant, null);
            }
        });
    }

    /** Each Access link, the security status and an explanation in the service identity's scope and outside it. */
    @Test
    void accessShowsTheWritersTheTokensDueToExpireAndWhyAnIdentityAllowsAWrite() throws Exception {
        browser.journey("access-status", () -> {
            String service = name();
            String tenant = name();
            String namespace = name();
            JsonNode token = browser.json("PUT", "/v1/acl/token", """
                    {"description":"%s","expirationTtl":"30m","nodeIdentities":[{"nodeName":"%s"}],
                     "serviceIdentities":[{"serviceName":"%s","tenant":"%s","namespace":"%s"}]}
                    """.formatted(name(), NODE, service, tenant, namespace));
            try {
                browser.signIn(browser.ui(), MANAGEMENT);
                browser.click("//nav[@aria-label='Primary']//a[normalize-space()='Access']");
                browser.shown("//h2[normalize-space()='Access control']");
                securityShown(token.required("accessorId").asText());
                accessLink("Tokens");
                browser.shown("//table[@aria-label='Tokens']//a[.='" + token.path("accessorId").asText() + "']");
                accessLink("Policies");
                browser.shown("//table[@aria-label='Policies']//a[.='global-management']");
                accessLink("Explain");
                browser.replace(EXPLAIN + "input[aria-label='Resource name']", service);
                browser.replace(EXPLAIN + "input[aria-label='Resource tenant']", tenant);
                browser.replace(EXPLAIN + "input[aria-label='Resource namespace']", namespace);
                explainService(token, service, tenant, namespace, true);
                browser.replace(EXPLAIN + "input[aria-label='Resource namespace']", "default");
                explainService(token, service, tenant, "default", false);
                accessLink("Status");
                securityShown(token.path("accessorId").asText());
            } finally {
                browser.json("DELETE", TOKEN + token.path("accessorId").asText(), null);
            }
        });
    }

    /** Create both kinds of identity, use the secret and links, change the policy and revoke the token itself. */
    @Test
    void aTokensIdentitiesExpiryPoliciesAndRevocationAgreeWithTheServer() throws Exception {
        String ui = browser.ui();
        List<Pattern> deleted = new ArrayList<>();
        browser.journey("token-identities", deleted, () -> {
            String tenant = name();
            String namespace = name();
            String service = name();
            String identity = service + " in " + tenant + "/" + namespace;
            String policy = name();
            String description = name();
            createScope(tenant, namespace);
            browser.register(service, "X-Qraft-Tenant", tenant, "X-Qraft-Namespace", namespace);
            JsonNode permanent = tokenWith(policy, "{\"operator\":\"read\"}");
            String policyId = permanent.required("policies").get(0).required("id").asText();
            try {
                // Only Copy needs the secure context. Leave the live service and node pages on the direct route.
                browser.signIn(browser.loopbackUi() + "access/tokens", MANAGEMENT);
                browser.button("Create token");
                browser.type("input[aria-label='Description']", description);
                browser.click("//input[@aria-label='Policy " + policy + "']");
                browser.type("input[aria-label='Node identities']", NODE);
                browser.type("input[aria-label='Service identities']", service + "@" + tenant + "/" + namespace);
                browser.type("input[aria-label='Time to live']", "30m");
                browser.button("Review");
                browser.shown("//section[@aria-label='Create token']//p[.='Node identities: " + NODE + "']");
                browser.shown("//section[@aria-label='Create token']//p[.='Service identities: " + identity + "']");
                browser.commit("Create");
                String secret = browser.text("//section[@aria-label='New secret']//code");
                HttpResponse<String> self = browser.getFrom("server1", secret, TOKEN + "self");
                assertEquals(200, status(self));
                JsonNode token = JSON.readTree(self.body());
                String accessor = token.required("accessorId").asText();
                deleted.add(refused(ui, TOKEN + accessor, 404, "Not Found"));
                assertEquals(description, token.path("description").asText());
                assertEquals(NODE, token.path("nodeIdentities").path(0).path("nodeName").asText());
                assertEquals(identity, serviceIdentity(token.required("serviceIdentities").get(0)));
                assertEquals(policyId, token.path("policies").path(0).path("id").asText());
                assertEquals(Duration.ofMinutes(30), Duration.between(Instant.parse(token.path("createTime").asText()),
                        Instant.parse(token.required("expirationTime").asText())));
                copyAndSignIn(secret, description);

                browser.signIn(ui, MANAGEMENT);
                browser.page.get(ui + "access/tokens");
                tokenFiltersShown(policyId, service, token);
                followLink(accessor, "Token " + description);
                tokenFieldsShown(token, policy, identity);
                followLink(NODE, "Nodes and Clients");
                browser.shown(tableUnder("Clients") + "//td[normalize-space()='" + NODE + "']");
                browser.page.get(ui + "access/tokens/" + accessor);
                followLink(identity, "Service: " + service);
                assertEquals(ui + "services/" + service + "?tenant=" + tenant + "&namespace=" + namespace,
                        browser.page.getCurrentUrl());
                openTab("Instances");
                browser.shown("//td[normalize-space()='" + service + "-1']");
                browser.page.get(ui + "access/tokens/" + accessor);
                followLink(policy, "Policy " + policy);
                followLink(accessor, "Token " + description);

                browser.button("Edit");
                browser.click("//input[@aria-label='Policy " + policy + "']");
                browser.click("//input[@aria-label='Policy builtin/global-read-only']");
                browser.button("Review");
                reviewSays("Update token", "Policies added: builtin/global-read-only", "Policies removed: " + policy);
                browser.commit("Save");
                JsonNode updated = browser.readFrom("server1", TOKEN + accessor);
                assertEquals(1, updated.required("policies").size());
                assertEquals(GLOBAL_READ_ONLY_POLICY, updated.path("policies").get(0).path("id").asText());
                for (String field : List.of("nodeIdentities", "serviceIdentities", "expirationTime")) {
                    assertEquals(token.required(field), updated.required(field), field);
                }
                browser.closeOutcome();
                tokenFieldsShown(updated, "builtin/global-read-only", identity);
                browser.button("Delete");
                String review = "//section[@aria-label='Delete token']";
                browser.reads(review + "//dd", () -> List.of(accessor, description));
                browser.shown(review + "//p[contains(., 'The client of node " + NODE + " becomes not ready')]");
                browser.shown(review + "//p[.='What registers " + identity + " with this token can no longer do so.']");
                browser.shown(review + "//p[starts-with(., 'Revocation takes effect on the leader at once')]");
                browser.commit("Delete");
                assertEquals(404, status(browser.getFrom("server1", MANAGEMENT, TOKEN + accessor)));
                assertEquals(403, status(browser.getFrom("server1", secret, TOKEN + "self")));
                browser.closeOutcome();
                browser.shown("//h2[normalize-space()='Tokens']");
                browser.reads(tableCells("Tokens"), () -> tokenRows(browser.readFrom("server1", TOKENS)));
                browser.gone("//table[@aria-label='Tokens']//a[.='" + accessor + "']");
            } finally {
                deleteWithItsPolicy(permanent);
                browser.json("DELETE", "/v1/tenant/" + tenant, null);
            }
        });
    }

    /** The policy list's counts, the three sorts of rule, both linked tokens and a prefix decision in its scope. */
    @Test
    void aPolicyShowsItsRulesLinksAndTheDecisionTheyGive() throws Exception {
        browser.journey("policy-links", () -> {
            String policy = name();
            String tenant = name();
            String namespace = name();
            String rules = """
                    {"node":{"%s":{"policy":"read"}},"operator":"read",
                     "tenant":{"%s":{"namespace":{"%s":{"service_prefix":{"web-":{"policy":"write"}}}}}}}
                    """.formatted(NODE, tenant, namespace);
            JsonNode first = tokenWith(policy, rules);
            String id = first.required("policies").get(0).required("id").asText();
            JsonNode second = browser.json("PUT", "/v1/acl/token",
                    "{\"description\":\"" + name() + "\",\"policies\":[{\"id\":\"" + id + "\"}]}");
            try {
                browser.signIn(browser.ui(), MANAGEMENT);
                browser.page.get(browser.ui() + "access/policies");
                policiesShown();
                String row = "//table[@aria-label='Policies']//tr[td[1]='" + policy + "']";
                browser.reads(row + "/td[3]", () -> List.of("node " + NODE
                        + ": read; service_prefix \"web-\": write; operator: read"));
                followLink(policy, "Policy " + policy);
                JsonNode current = browser.readFrom("server1", POLICY + id);
                assertEquals(JSON.readTree(rules), current.required("rules"));
                assertEquals(current.path("rules"), JSON.readTree(browser.text("//pre")));
                browser.reads("//section[@aria-label='Rules']//tbody/tr/td", () -> List.of(
                        "node " + NODE, "Exact name", "read", "",
                        "service_prefix \"web-\"", "Prefix", "write", "Tenant " + tenant + ", namespace " + namespace,
                        "operator", "The resource", "read", ""));
                JsonNode linked = browser.readFrom("server1", TOKENS + "?policy=" + id);
                assertEquals(2, linked.size());
                browser.reads("//section[@aria-label='Linked tokens']//li", () -> cells(linked, token ->
                        List.of(token.required("accessorId").asText() + " " + token.required("description").asText())));
                browser.replace(EXPLAIN + "input[aria-label='Resource name']", "web-api");
                browser.replace(EXPLAIN + "input[aria-label='Resource tenant']", tenant);
                browser.replace(EXPLAIN + "input[aria-label='Resource namespace']", namespace);
                explain(second, "write", "Allowed: decided by the rule service_prefix \"web-\": write of policy "
                        + policy + ".");
                followLink(second.path("accessorId").asText(), "Token " + second.path("description").asText());
                assertEquals(browser.ui() + "access/tokens/" + second.path("accessorId").asText(),
                        browser.page.getCurrentUrl());
            } finally {
                browser.page.get("about:blank");
                browser.json("DELETE", TOKEN + second.path("accessorId").asText(), null);
                deleteWithItsPolicy(first);
            }
        });
    }

    /** Reject broken JSON locally, an unknown rule on submission, and a save after another writer's deletion. */
    @Test
    void thePolicyFormDistinguishesBadJsonAnInvalidRuleAndAMissingPolicy() throws Exception {
        String ui = browser.ui();
        List<Pattern> refusals = new ArrayList<>(List.of(refused(ui, "/v1/acl/policy", 400, "Bad Request")));
        browser.journey("policy-refusals", refusals, () -> {
            String policy = name();
            browser.signIn(ui, MANAGEMENT);
            browser.page.get(ui + "access/policies");
            browser.button("Create policy");
            browser.type("input[aria-label='Name']", policy);
            String rules = "textarea[aria-label='Rules (JSON)']";
            browser.replace(rules, "{");
            browser.button("Review");
            browser.shown("//section[@aria-label='Policy form']//*[starts-with(., 'The rules are not valid JSON:')]");
            browser.replace(rules, "[]");
            browser.button("Review");
            browser.shown("//section[@aria-label='Policy form']//*[.='The rules must be a JSON object.']");
            browser.replace(rules, "{\"unknown_resource\":\"read\"}");
            browser.button("Review");
            refusedChange("Create", "Rejected by validation: ACL rules, at unknown_resource: "
                    + "not an ACL resource or field this server knows");
            assertNull(policyNamedOrNull(policy));

            JsonNode saved = browser.json("PUT", "/v1/acl/policy", "{\"name\":\"" + policy
                    + "\",\"rules\":{\"operator\":\"read\"}}");
            String id = saved.required("id").asText();
            refusals.add(refused(ui, POLICY + id, 404, "Not Found"));
            browser.page.get(ui + "access/policies/" + id);
            browser.shown("//h2[.='Policy " + policy + "']");
            browser.button("Pause live updates");
            browser.button("Edit");
            browser.replace("input[aria-label='Description']", "concurrent edit");
            browser.button("Review");
            browser.shown("//section[@aria-label='Update policy']");
            assertTrue(browser.json("DELETE", POLICY + id, null).asBoolean());
            refusedChange("Save", "Not found: ACL not found: no such policy " + id);
            assertNull(policyNamedOrNull(policy));
        });
    }

    /** An expiring writer cannot revoke the last permanent writer, or submit a review after losing acl:write. */
    @Test
    void accessProtectsTheLastPermanentWriterAndChecksPermissionAgainAtSubmission() throws Exception {
        String ui = browser.ui();
        String permanent = browser.readFrom("server1", TOKEN + "self").required("accessorId").asText();
        browser.journey("access-guards", List.of(refused(ui, TOKEN + permanent, 409, "Conflict"),
                refused(ui, "/v1/acl/policy", 403, "Forbidden")), () -> {
            String policyName = name();
            String id = browser.json("PUT", "/v1/acl/policy", "{\"name\":\"" + policyName
                    + "\",\"rules\":{\"acl\":\"write\"}}").required("id").asText();
            JsonNode writer = browser.json("PUT", "/v1/acl/token", "{\"expirationTtl\":\"30m\","
                    + "\"policies\":[{\"id\":\"" + id + "\"}]}");
            try {
                JsonNode writers = browser.readFrom("server1", ACL_STATUS).required("aclWriters");
                assertEquals(1, writers.size());
                assertEquals(permanent, writers.get(0).path("accessorId").asText());
                browser.signIn(ui, writer.required("secretId").asText());
                browser.page.get(ui + "access/tokens/" + permanent);
                browser.button("Delete");
                browser.shown("//section[@aria-label='Delete token']//*[contains(., 'refuse its deletion (acl_lockout)')]");
                refusedChange("Delete", "Refused to protect the cluster's integrity (acl_lockout): "
                        + "No token would hold acl:write without an expiry after this change, so it is refused");
                assertEquals(writers, browser.readFrom("server1", ACL_STATUS).path("aclWriters"));

                accessLink("Policies");
                String proposed = name();
                browser.button("Create policy");
                browser.type("input[aria-label='Name']", proposed);
                browser.button("Review");
                browser.shown("//section[@aria-label='Create policy']");
                browser.json("PUT", POLICY + id, "{\"name\":\"" + policyName + "\",\"rules\":{\"acl\":\"read\"}}");
                refusedChange("Create", "Refused: your token lacks the permission. Permission denied: token with "
                        + "AccessorID '" + writer.path("accessorId").asText() + "' lacks permission 'acl:write'");
                assertNull(policyNamedOrNull(proposed));
                browser.signOut();
            } finally {
                deleteWithItsPolicy(writer);
            }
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
            createScope(tenant, namespace);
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

    /** Opens a page through the primary navigation, even when the page has another link of the same name. */
    private static void openPage(String title) {
        browser.click("//nav[@aria-label='Primary']//a[normalize-space()='" + title + "']");
        browser.shown("//h2[normalize-space()='" + title + "']");
    }

    /** Follows a link in the page itself. */
    private static void followLink(String link, String title) {
        browser.click("//a[not(ancestor::nav) and normalize-space()='" + link + "']");
        browser.shown("//h2[normalize-space()='" + title + "']");
    }

    /**
     * Waits for the strip's own membership read and pauses its polling. Each page still reads once when opened.
     * A second request could give a different time since last contact, snapshot age, queue depth or latest snapshot
     * event. Keep those response bodies, returning the same text to the application. Navigation to a new document
     * at the start of every journey drops the observer.
     */
    private static void pauseOn(String server) {
        browser.signIn(browser.ui(server), MANAGEMENT);
        browser.reads(STRIP + "//span[contains(concat(' ', @class, ' '), ' ant-typography ')]",
                () -> statusItems(server));
        browser.button("Pause live updates");
        browser.shown("//button[normalize-space()='Resume live updates']");
        browser.page.executeScript("""
                const [members, storage, events] = arguments;
                const text = Response.prototype.text;
                window.raftReads = {};
                Response.prototype.text = async function () {
                    const body = await text.call(this);
                    const url = new URL(this.url);
                    const path = url.pathname;
                    if (this.ok && (path === members || path === storage ||
                            (path === events && url.searchParams.get('category') === 'system'))) {
                        window.raftReads[path] = body;
                    }
                    return body;
                };
                """, MEMBERS, STORAGE, EVENTS);
    }

    /** The strip includes progress only on the leader. Read while still following, so changing lag can settle. */
    private static List<String> statusItems(String server) {
        JsonNode status = browser.readFrom(server, "/raft/status");
        JsonNode members = browser.readFrom(server, MEMBERS);
        JsonNode security = browser.readFrom(server, ACL_STATUS);
        assertEquals("ready", browser.readFrom(server, "/health/ready").required("status").asText());
        String role = status.required("state").asText();
        String leader = status.required("leaderId").asText();
        assertEquals(leader, members.required("leaderId").asText());
        List<String> items = new ArrayList<>(List.of("Answering node: " + status.required("nodeId").asText(),
                "Role: " + role.charAt(0) + role.substring(1).toLowerCase(Locale.ROOT),
                "Leader: " + leader, "Term: " + status.required("term").asText(), "Readiness: Ready"));
        if (server.equals(leader)) {
            JsonNode quorum = members.required("quorum");
            items.add("Quorum: " + quorum.required("reachableVoters").asText() + " of "
                    + quorum.required("voters").asText() + " voters reachable");
            items.add("Failure tolerance: " + quorum.required("failureTolerance").asText());
            long lag = 0;
            for (JsonNode member : members.required("servers")) lag = Math.max(lag, member.path("lag").asLong());
            items.add("Replication lag: " + lag);
        } else {
            items.add("Quorum: known to the leader, " + leader);
        }
        items.add("Security profile: " + security.required("securityProfile").asText());
        items.add("Access control: " + (security.required("enabled").asBoolean() ? "on" : "off"));
        return items;
    }

    /** The server's answer to the page just opened, used once so an earlier page's read cannot stand in for it. */
    private static JsonNode raftRead(String path) throws Exception {
        String body = await().atMost(WAIT).until(() -> (String) browser.page.executeScript("""
                const path = arguments[0], body = window.raftReads[path];
                delete window.raftReads[path];
                return body;
                """, path), value -> value != null);
        return JSON.readTree(body);
    }

    /** The cluster's summary from its four reads, and the answering server's ten most recent system events. */
    private static void overviewShown(String leader) throws Exception {
        JsonNode members = raftRead(MEMBERS);
        JsonNode storage = raftRead(STORAGE);
        JsonNode quorum = members.required("quorum");
        assertEquals(leader, members.required("leaderId").asText());
        JsonNode services = browser.readFrom(leader, "/v1/internal/ui/services");
        int instances = 0;
        for (JsonNode service : services) instances += service.required("instanceCount").asInt();
        int nodes = browser.readFrom(leader, "/v1/catalog/nodes").size();
        List<String> fields = List.of("Servers", count(members.required("servers").size(), "server") + ", "
                        + quorum.required("reachableVoters").asText() + " reachable, leader " + leader,
                "Quorum", "Quorum of " + quorum.required("quorumSize").asText() + " of "
                        + quorum.required("voters").asText() + " voters; tolerates "
                        + count(quorum.required("failureTolerance").asInt(), "failure"),
                "Services", count(services.size(), "service") + ", " + count(instances, "instance")
                        + " in the default tenant and namespace",
                "Client nodes", count(nodes, "client node"),
                "Storage", sizeOf(storage) + "; snapshot at index " + storage.required("snapshotLastIndex").asText()
                        + "; " + count(storage.required("transitionQueueDepth").asInt(), "transition") + " queued");
        browser.reads("//tr[th and td]/*", () -> fields);
        JsonNode page = raftRead(EVENTS);
        assertEquals("complete", page.required("status").asText());
        List<JsonNode> recent = new ArrayList<>();
        for (JsonNode event : page.required("events")) {
            assertEquals("system", event.required("category").asText());
            recent.addFirst(event);
            if (recent.size() > 10) recent.removeLast();
        }
        assertFalse(recent.isEmpty());
        browser.reads(tableUnder("Recent events") + "/tbody/tr[@data-row-key]/td",
                () -> cells(recent, DockerAdminUiBrowserTest::eventCells));
    }

    /** All columns on Nodes and Clients and Raft Members, including the fields only a leader can supply. */
    private static void membersShown(String server, boolean leader, boolean detailed) throws Exception {
        JsonNode members = raftRead(MEMBERS);
        assertEquals(server, members.required("answeredBy").asText());
        assertEquals(leader ? "leader" : "follower", members.required("view").asText());
        assertEquals(!leader, members.required("quorum").isNull());
        assertEquals(3, members.required("servers").size());
        if (detailed && leader) {
            JsonNode quorum = members.required("quorum");
            assertEquals("A quorum is " + quorum.required("quorumSize").asText() + " of "
                            + quorum.required("voters").asText() + " voters; "
                            + quorum.required("reachableVoters").asText() + " reachable; tolerates "
                            + count(quorum.required("failureTolerance").asInt(), "failure"),
                    browser.text("//span[starts-with(., 'A quorum is ')]"));
        }
        String unknown = "Known to the leader";
        List<String> rows = cells(members.required("servers"), member -> {
            List<String> row = new ArrayList<>(List.of(member.required("name").asText(),
                    member.required("address").asText(), member.required("leader").asBoolean() ? "Leader" : "Follower",
                    member.required("voter").asBoolean() ? "Voter" : "Non-voter",
                    member.required("reachable").isNull() ? unknown
                            : member.path("reachable").asBoolean() ? "Reachable" : "Unreachable",
                    member.required("matchIndex").asText(unknown)));
            if (detailed) row.add(member.required("nextIndex").asText(unknown));
            row.add(member.required("lag").asText(unknown));
            row.add(!leader ? unknown : member.required("self").asBoolean() ? "—"
                    : lastContact(member.required("lastContactMillis")));
            if (detailed) row.add(member.required("healthy").isNull() ? unknown
                    : member.path("healthy").asBoolean() ? "Healthy" : "Unhealthy");
            return row;
        });
        browser.reads(detailed ? ROWS : tableUnder("Servers") + ROWS, () -> rows);
    }

    /** The ACL cluster has a storage directory and takes snapshots, with no fence or snapshot failure. */
    private static void storageShown(String leader) throws Exception {
        JsonNode storage = raftRead(STORAGE);
        assertEquals(leader, storage.required("answeredBy").asText());
        browser.shown("//*[normalize-space()='As " + leader + " holds it']");
        assertFalse(storage.required("fenced").asBoolean());
        assertTrue(storage.required("lastSnapshotFailure").isNull());
        assertTrue(storage.required("snapshotLastIndex").asLong() > 0);
        long age = storage.required("snapshotAgeSeconds").asLong(-1);
        browser.reads("//tr[th and td]/*", () -> List.of("Size", sizeOf(storage),
                "Snapshot", "Index " + storage.path("snapshotLastIndex").asText() + ", term "
                        + storage.required("snapshotLastTerm").asText() + (age < 0 ? "" : ", taken " + age + " s ago"),
                "First log index held", storage.required("firstLogIndex").asText(),
                "Log", "Last " + storage.required("lastLogIndex").asText() + ", committed "
                        + storage.required("commitIndex").asText() + ", applied " + storage.required("lastApplied").asText(),
                "Transition queue", storage.required("transitionQueueDepth").asText() + " queued",
                "Fencing", "Not fenced", "Last snapshot failure", "No snapshot has failed since the server started."));
    }

    private static String count(int number, String noun) {
        return number + " " + noun + (number == 1 ? "" : "s");
    }

    private static String sizeOf(JsonNode storage) {
        long bytes = storage.required("storageBytes").asLong(-1);
        assertTrue(bytes >= 0);
        if (bytes < 1024) return bytes + " B";
        return bytes < 1048576 ? decimal(bytes / 1024.0) + " kB" : decimal(bytes / 1048576.0) + " MB";
    }

    private static String lastContact(JsonNode contact) {
        if (contact.isNull()) return "Never answered";
        long millis = contact.asLong();
        if (millis < 1000) return millis + " ms ago";
        return millis < 60000 ? decimal(millis / 1000.0) + " s ago" : Math.round(millis / 60000.0) + " min ago";
    }

    /** Like toFixed(1), round the actual binary value to the nearest tenth. */
    private static String decimal(double number) {
        return new BigDecimal(number).setScale(1, RoundingMode.HALF_UP).toPlainString();
    }

    /** Checks the whole filtered table in file order, including the map of server addresses. */
    private static void settingsShown(JsonNode settings, String source, String needle) {
        List<String> rows = new ArrayList<>();
        for (JsonNode setting : settings) {
            String key = setting.required("key").asText();
            String origin = setting.required("source").asText();
            if (!source.isEmpty() && !origin.equals(source)) continue;
            if (!key.toLowerCase(Locale.ROOT).contains(needle)) continue;
            JsonNode value = setting.required("value");
            String text = value.asText("Not set");
            if (value.isObject()) {
                List<String> pairs = new ArrayList<>();
                value.properties().forEach(entry -> pairs.add(entry.getKey() + "=" + entry.getValue().asText()));
                text = String.join(", ", pairs);
            }
            rows.addAll(List.of(key, setting.required("redacted").asBoolean() ? "Redacted" : text,
                    origin.equals("configured") ? "Configured" : "Default",
                    setting.required("restartRequired").asBoolean() ? "Restart required" : "Applies at once"));
        }
        assertFalse(rows.isEmpty());
        browser.reads(ROWS, () -> rows);
    }

    private static void eventFilter(String label, String value) {
        browser.replace("input[aria-label='" + label + "']", value);
    }

    private static void noEventsShown() {
        browser.shown("//*[normalize-space()='No event in the journal matches.']");
        browser.shown("//button[normalize-space()='Export the events shown' and @disabled]");
        assertEquals(List.of(), browser.texts(ROWS));
    }

    private static JsonNode auditEvent(String server, String query, String request) {
        List<JsonNode> events = eventsOf(server, query + "&category=audit").stream()
                .filter(event -> request.equals(event.path("correlationId").asText())).toList();
        assertEquals(1, events.size(), request);
        return events.getFirst();
    }

    /** A correlation must identify the request itself, even though its ID is not a displayed column. */
    private static void correlatedEventShown(String server, String query, String request) {
        JsonNode event = auditEvent(server, query, request);
        browser.reads(ROWS, () -> eventCells(event));
        browser.shown("//tr[@data-row-key='" + event.required("cursor").asText() + "']");
    }

    /**
     * The link is detached and its URL revoked as soon as it is clicked. Keep the Blob the real download uses
     * across that revocation, without fetching a blob URL under the page's content security policy.
     */
    private static void exportShown(List<JsonNode> writes) throws Exception {
        browser.page.executeScript("""
                const create = URL.createObjectURL, click = HTMLAnchorElement.prototype.click;
                const files = new Map();
                URL.createObjectURL = function (blob) {
                    const url = create.call(this, blob);
                    files.set(url, blob);
                    return url;
                };
                HTMLAnchorElement.prototype.click = function () {
                    const file = files.get(this.href);
                    if (this.download && file) {
                        window.exportName = this.download;
                        file.text().then(text => { window.exportBody = text; });
                    }
                    return click.call(this);
                };
                """);
        browser.button("Export the events shown");
        String body = await().atMost(WAIT).until(() -> (String) browser.page.executeScript("return window.exportBody"),
                value -> value != null);
        String filename = (String) browser.page.executeScript("return window.exportName");
        assertTrue(filename.matches("qraft-events-server1-[0-9]{8}T[0-9]{6}Z[.]json"), filename);
        assertEquals(JSON.valueToTree(writes), JSON.readTree(body), filename);
    }

    private static String tableCells(String label) {
        return "//table[@aria-label='" + label + "']/tbody/tr/td";
    }

    private static JsonNode tenants() {
        return browser.readFrom("server1", "/v1/internal/ui/scopes").required("Tenants");
    }

    /** Reject a name outside the DNS label rule, then cancel a valid draft and check that nothing changed. */
    private static void cancelCreation(String tenant) {
        String draft = name();
        browser.button(tenant == null ? "Create a tenant" : "Create a namespace");
        browser.type("input[aria-label='Name']", "Bad_Name");
        browser.button("Review");
        problemsShown("A name is lowercase letters, digits and dashes, starting and ending with a letter or digit, "
                + "at most 63 characters.");
        browser.replace("input[aria-label='Name']", draft);
        browser.button("Cancel");
        browser.gone("//input[@aria-label='Name']");
        if (tenant == null) assertTrue(namedIn(tenants(), draft).isMissingNode());
        else assertFalse(namespacesOf(tenant).has(draft));
    }

    /** A tenant's counts sum what the server reports separately for each namespace. */
    private static List<String> tenantCells(JsonNode tenant) {
        JsonNode namespaces = tenant.required("Namespaces");
        List<String> row = new ArrayList<>(List.of(tenant.required("Name").asText(),
                tenant.required("Description").asText(), String.valueOf(namespaces.size())));
        for (String field : List.of("Services", "Instances", "Keys", "HeldKeys")) {
            int total = 0;
            for (JsonNode namespace : namespaces) total += namespace.required(field).asInt();
            row.add(String.valueOf(total));
        }
        return row;
    }

    /** The same table appears on the tenant's page without the tenant column. */
    private static List<String> namespaceCells(JsonNode tenant, boolean withTenant) {
        return cells(tenant.required("Namespaces"), namespace -> {
            List<String> row = new ArrayList<>();
            row.add(namespace.required("Name").asText());
            if (withTenant) row.add(tenant.required("Name").asText());
            for (String field : List.of("Description", "Services", "Instances", "Keys", "HeldKeys")) {
                row.add(namespace.required(field).asText());
            }
            return row;
        });
    }

    /** Reads of the events endpoint itself are audited in the default scope, outside this tenant. */
    private static void scopeEventsShown(String query) {
        browser.shown("//span[starts-with(., 'Following from cursor ')]");
        browser.reads(tableUnder("Recent events") + ROWS, () -> {
            List<String> rows = eventRows("server1", query);
            assertFalse(rows.isEmpty());
            return rows;
        });
    }

    private static JsonNode auditPage(String query) {
        JsonNode page = browser.readFrom("server2", AUDIT + "&" + query);
        assertTrue(page.required("Configured").asBoolean());
        return page;
    }

    private static void auditField(String label, String value) {
        browser.replace("form[aria-label='Audit filters'] input[aria-label='" + label + "']", value);
    }

    private static void applyResult(String result) {
        browser.choose("select[aria-label='Result']", result);
        browser.button("Apply");
    }

    /** Compare the address and every cell, including the decision and the request link, for exactly one page. */
    private static void auditShown(String filter, JsonNode page) {
        String address = browser.ui("server2") + "audit?" + filter;
        await().atMost(WAIT).untilAsserted(() -> assertEquals(address, browser.page.getCurrentUrl()));
        JsonNode records = page.required("Records");
        if (records.isEmpty()) browser.shown("//table[@aria-label='Audit records']/tfoot//td[.='No record matches.']");
        browser.reads(tableCells("Audit records"), () -> cells(records, record -> {
            assertEquals("audit.http_request", record.required("Type").asText());
            int status = record.required("Status").asInt();
            return List.of(utc(record.required("Timestamp")), record.required("AccessorId").asText(),
                    scopeOf(record), record.required("RequestId").asText(),
                    record.required("Method").asText() + " " + record.required("Route").asText(),
                    String.valueOf(status), status == 403 ? "Denied" : status >= 500 ? "Failed" : "Allowed");
        }));
        browser.reads("//table[@aria-label='Audit records']/tbody//a", () ->
                cells(records, record -> List.of(record.required("RequestId").asText())));
    }

    /** Access has its own navigation within the primary Access page. */
    private static void accessLink(String label) {
        browser.click("//nav[@aria-label='Access pages']//a[normalize-space()='" + label + "']");
        browser.shown("//h2[normalize-space()='" + (label.equals("Status") ? "Access control" : label) + "']");
    }

    private static String described(JsonNode token) {
        String description = token.path("description").asText("");
        String accessor = token.required("accessorId").asText();
        return description.isEmpty() ? accessor : description + " (" + accessor + ")";
    }

    private static String serviceIdentity(JsonNode identity) {
        return identity.required("serviceName").asText() + " in " + identity.required("tenant").asText()
                + "/" + identity.required("namespace").asText();
    }

    /** The ACL fixture starts with one permanent writer from a file and an anonymous token without grants. */
    private static void securityShown(String expiring) {
        JsonNode status = browser.readFrom("server1", ACL_STATUS);
        String section = "//section[@aria-label='Security status']";
        assertTrue(status.required("enabled").asBoolean());
        assertFalse(status.required("transport").required("https").asBoolean());
        assertTrue(status.required("anonymous").required("policies").isEmpty());
        assertTrue(status.path("anonymous").required("writes").isEmpty());
        assertEquals(1, status.required("aclWriters").size());
        assertEquals(1, status.required("managementTokens").size());
        assertTrue(StreamSupport.stream(status.required("expiringSoon").spliterator(), false)
                .anyMatch(token -> expiring.equals(token.path("accessorId").asText())));
        browser.reads(section + "/p[position() <= 5]", () -> List.of(
                "Security profile: " + status.required("securityProfile").asText(),
                "ACLs enabled, default policy " + status.required("defaultPolicy").asText(),
                "Every request without a token acts as the anonymous token.",
                "The anonymous token holds no policy.", "1 token holds acl:write without an expiry"));
        browser.reads(section + "//*[contains(concat(' ', @class, ' '), ' ant-alert-message ')]", () -> List.of(
                "This listener serves plain HTTP: tokens cross the network unencrypted.",
                "Only one token holds acl:write without an expiry: the next change to it would be a lock-out."));
        browser.reads(section + "/h3[.='Management tokens']/following-sibling::ul[1]/li", () ->
                cells(status.path("managementTokens"), token -> List.of(described(token)
                        + (token.required("installedFromFile").asBoolean() ? " · Installed from the management file" : "")
                        + (token.required("expirationTime").isNull() ? "" : " · Expires " + utc(token.path("expirationTime"))))));
        browser.reads(section + "/h3[.='Who can change access control']/following-sibling::ul[1]/li", () ->
                cells(status.path("aclWriters"), token -> List.of(described(token))));
        browser.reads(section + "/h3[.='Expiring soon']/following-sibling::ul[1]/li", () ->
                cells(status.path("expiringSoon"), token -> {
                    StringBuilder entry = new StringBuilder(described(token)).append(" · Expires ")
                            .append(utc(token.required("expirationTime")));
                    for (JsonNode node : token.required("nodeIdentities")) {
                        entry.append(" · Node identity ").append(node.required("nodeName").asText());
                    }
                    for (JsonNode service : token.required("serviceIdentities")) {
                        entry.append(" · Service identity ").append(serviceIdentity(service));
                    }
                    if (token.required("holdsAclWrite").asBoolean()) entry.append(" · Holds acl:write");
                    return List.of(entry.toString());
                }));
    }

    /** In its namespace the exact service identity grants write. Elsewhere only the node's read prefix applies. */
    private static void explainService(JsonNode token, String service, String tenant, String namespace, boolean allowed) {
        JsonNode decision = browser.json("POST", "/v1/acl/explain", """
                {"accessorId":"%s","resource":"service","access":"write","name":"%s","tenant":"%s","namespace":"%s"}
                """.formatted(token.required("accessorId").asText(), service, tenant, namespace));
        assertEquals(allowed, decision.required("allowed").asBoolean());
        if (allowed) {
            assertEquals(service, decision.required("rule").required("name").asText());
            explain(token, "write", "Allowed: decided by the rule service " + service
                    + ": write of the service identity " + serviceIdentity(decision.required("serviceIdentity")) + ".");
        } else {
            assertTrue(decision.required("rule").required("prefix").asBoolean());
            explain(token, "write", "Denied: decided by the rule service_prefix \"\": read of the node identity "
                    + decision.required("nodeIdentity").required("nodeName").asText() + ".");
        }
    }

    /** Use the actual clipboard in the masked sign-in field. No failure message prints either value. */
    private static void copyAndSignIn(String secret, String description) {
        assertEquals(Boolean.TRUE, browser.page.executeScript("return window.isSecureContext && !!navigator.clipboard"));
        browser.button("Copy");
        browser.shown("//section[@aria-label='New secret']//button[normalize-space()='Copied']");
        browser.closeOutcome();
        browser.gone("//section[@aria-label='New secret']");
        browser.signOut();
        WebElement field = browser.page.findElement(By.cssSelector("input[aria-label='Token secret']"));
        field.sendKeys(Keys.chord(Keys.CONTROL, "v"));
        await().atMost(WAIT).until(() -> secret.equals(field.getDomProperty("value")));
        browser.click("//button[@type='submit']");
        assertEquals("Token: " + description, browser.text("//button[@aria-label='Token in use']"));
    }

    /** The policy has two tokens. Only the one created here expires, and only it has these identities. */
    private static void tokenFiltersShown(String policy, String service, JsonNode created) {
        String table = tableCells("Tokens");
        JsonNode all = browser.readFrom("server1", TOKENS);
        JsonNode linked = browser.readFrom("server1", TOKENS + "?policy=" + policy);
        assertEquals(2, linked.size());
        browser.reads(table, () -> tokenRows(all));
        browser.choose("select[aria-label='Policy']", policy);
        browser.reads(table, () -> tokenRows(linked));
        browser.click("//input[@aria-label='Expiring soon']");
        List<String> justCreated = tokenRows(List.of(created));
        browser.reads(table, () -> justCreated);
        browser.click("//input[@aria-label='Expiring soon']");
        browser.reads(table, () -> tokenRows(linked));
        String identity = "input[aria-label='Identity']";
        browser.replace(identity, "  " + service.toUpperCase(Locale.ROOT) + "  ");
        browser.reads(table, () -> justCreated);
        browser.replace(identity, name());
        browser.shown("//table[@aria-label='Tokens']/tfoot//td[.='No token matches.']");
        browser.replace(identity, "Node " + NODE);
        browser.reads(table, () -> justCreated);
        browser.replace(identity, "");
        browser.choose("select[aria-label='Policy']", "");
        browser.reads(table, () -> tokenRows(all));
    }

    private static String expiry(JsonNode token) {
        return token.required("expirationTime").isNull() ? "Does not expire" : "Expires " + utc(token.path("expirationTime"));
    }

    /** All seven columns, with the server's link and identity order preserved. */
    private static List<String> tokenRows(Iterable<JsonNode> tokens) {
        return cells(tokens, token -> {
            List<String> policies = new ArrayList<>();
            List<String> identities = new ArrayList<>();
            List<String> marks = new ArrayList<>();
            for (JsonNode link : token.required("policies")) {
                policies.add(link.path("name").asText(link.required("id").asText()));
                if (link.path("id").asText().equals(GLOBAL_MANAGEMENT_POLICY)) marks.add("Management token");
            }
            for (JsonNode node : token.required("nodeIdentities")) identities.add("Node " + node.path("nodeName").asText());
            for (JsonNode service : token.required("serviceIdentities")) identities.add("Service " + serviceIdentity(service));
            if (token.required("installedFromFile").asBoolean()) marks.add("Installed from the management file");
            String id = token.required("accessorId").asText();
            if (id.equals(ANONYMOUS_ACCESSOR)) marks.add("Anonymous token");
            return List.of(id, token.path("description").asText(""), String.join(", ", policies),
                    String.join(", ", identities), expiry(token), utc(token.required("createTime")), String.join(", ", marks));
        });
    }

    private static void tokenFieldsShown(JsonNode token, String policy, String identity) {
        browser.reads("//dl/div[dt and dd]/*", () -> List.of("Accessor ID", token.required("accessorId").asText(),
                "Description", token.required("description").asText(), "Created", utc(token.required("createTime")),
                "Expiry", expiry(token), "Marks", "None", "Policies", policy, "Node identities", NODE,
                "Service identities", identity));
    }

    /** Count links from the complete token list independently of the policy page's filtered request. */
    private static void policiesShown() {
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (JsonNode token : browser.readFrom("server1", TOKENS)) {
            for (JsonNode link : token.required("policies")) counts.merge(link.required("id").asText(), 1, Integer::sum);
        }
        JsonNode policies = browser.readFrom("server1", POLICIES);
        browser.reads(tableCells("Policies") + "[position() != 3]", () -> cells(policies, policy -> {
            String id = policy.required("id").asText();
            boolean builtIn = id.equals(GLOBAL_MANAGEMENT_POLICY) || id.equals(GLOBAL_READ_ONLY_POLICY);
            return List.of(policy.required("name").asText(), policy.path("description").asText(""),
                    count(counts.getOrDefault(id, 0), "token"), builtIn ? "Built-in" : "");
        }));
    }

    /** A definitive refusal offers neither a retry nor an uncertain outcome's read. Close returns to the page. */
    private static void refusedChange(String action, String message) {
        assertEquals(message, browser.submit(action));
        browser.reads("//section[@aria-label='Outcome']//button", () -> List.of("Close"));
        browser.closeOutcome();
        browser.gone("//section[@aria-label='Outcome']");
    }

    /** Enters Watches by the primary link with no target in the address and no watch running. */
    private static void openWatches() {
        browser.signIn(browser.ui(), MANAGEMENT);
        browser.click("//nav[@aria-label='Primary']//a[normalize-space()='Watches']");
        browser.shown("//h2[normalize-space()='Watches']");
        browser.shown("//*[normalize-space()='Choose what to watch, and start the watch.']");
        assertEquals(browser.ui() + "watches", browser.page.getCurrentUrl());
        assertFalse(browser.present("//table[@aria-label='Watch log']"));
    }

    private static void watchRefused(String reason) {
        problemsShown(reason);
        assertEquals(browser.ui() + "watches", browser.page.getCurrentUrl());
        assertFalse(browser.present("//table[@aria-label='Watch log']"));
    }

    /** Starts a watch through its form. Only service names have surrounding whitespace trimmed. */
    private static void startWatch(String target, String name, String start) {
        browser.choose(WATCH_TARGET, target);
        if (!name.isEmpty()) browser.replace(WATCH_NAME, name);
        browser.button("Start watching");
        watchStarted(target, target.equals("service") ? name.trim() : name, start);
    }

    /** The address, the form it restores and the first row of the log must all describe the same watch. */
    private static void watchStarted(String target, String name, String start) {
        browser.reads(WATCH_ROWS + "[td[2]='Started']/td[position()>1]", () -> List.of("Started", "—", start));
        String query = "?target=" + target
                + (name.isEmpty() ? "" : "&name=" + URLEncoder.encode(name, StandardCharsets.UTF_8));
        assertEquals(browser.ui() + "watches" + query, browser.page.getCurrentUrl());
        assertEquals(target, held(WATCH_TARGET));
        if (name.isEmpty()) assertFalse(browser.present("//input[@aria-label='Watched name']"));
        else assertEquals(name, held(WATCH_NAME));
        problemsShown();
    }

    /**
     * Waits for the page's latest delivery to agree with a separate read on the same server. The header and body
     * come from one answer: the key/value index for a key or prefix, the applied index for health or sessions.
     */
    private static void indexedDelivery(String path, Function<JsonNode, String> describe) {
        await().atMost(WAIT).pollInterval(Duration.ofMillis(250)).untilAsserted(() -> {
            HttpResponse<String> answer = watchRead(path);
            String index = answer.headers().firstValue("X-Qraft-Index").orElseThrow();
            String detail = describe.apply(JSON.readTree(answer.body()));
            assertEquals(List.of("Delivered", index, detail), browser.texts(WATCH_ROWS + "[1]/td[position()>1]"), path);
        });
    }

    /** The browser uses server1. A fallback answer from another replica cannot establish its applied index. */
    private static HttpResponse<String> watchRead(String path) {
        HttpResponse<String> answer = browser.api("GET", path, null);
        assertEquals(200, status(answer), path);
        assertEquals("server1", answer.headers().firstValue("X-Qraft-Answered-By").orElseThrow(), path);
        return answer;
    }

    /** After the journey captures any failure, stop watching before deletion would produce a 404 on the page. */
    private static void clearWatchedFolder(String prefix) {
        browser.page.get("about:blank");
        assertTrue(browser.json("DELETE", "/v1/kv/" + prefix + "?recurse", null).asBoolean());
    }

    /** Compares the stored bytes with what was written but expects only their length in the log. */
    private static void watchedKey(String key, String value) {
        indexedDelivery("/v1/kv/" + key, entries -> {
            JsonNode entry = entries.path(0);
            assertEquals(key, entry.path("Key").asText());
            byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
            assertEquals(Base64.getEncoder().encodeToString(bytes), entry.path("Value").asText());
            assertFalse(entry.has("Session"));
            return "Modified at index " + entry.path("ModifyIndex").asText() + "; " + bytes.length
                    + (bytes.length == 1 ? " byte" : " bytes") + "; no session holds it.";
        });
    }

    private static List<String> watchedHealth(JsonNode entries) {
        return cells(entries, entry -> List.of(entry.path("service").path("health").asText()))
                .stream().sorted().toList();
    }

    private static String sessionCount(JsonNode answer) {
        int count = answer.required("Sessions").size();
        return count + (count == 1 ? " session" : " sessions");
    }

    /**
     * An unrelated commit can add a newer row with the same count and no change of IDs. Find the change itself.
     * Its index must cover the commit in the journal and cannot exceed a read made after seeing the row.
     */
    private static void watchedSessionChange(String id, boolean created) {
        String change = (created ? "created " : "ended ") + id;
        String type = created ? "session.created" : "session.destroyed";
        String row = WATCH_ROWS + "[contains(td[4], '" + change + "')]/td[position()>1]";
        await().atMost(WAIT).pollInterval(Duration.ofMillis(250)).untilAsserted(() -> {
            List<String> shown = browser.texts(row);
            assertEquals(3, shown.size(), change);
            HttpResponse<String> answer = watchRead("/v1/internal/ui/sessions");
            JsonNode sessions = JSON.readTree(answer.body());
            assertEquals(created, sessions.required("Sessions").findValuesAsText("ID").contains(id));
            assertEquals("Delivered", shown.get(0));
            assertEquals(sessionCount(sessions) + "; " + change + ".", shown.get(2));
            List<JsonNode> events = eventsOf("server1", "session=" + id + "&type=" + type);
            assertEquals(1, events.size(), type);
            long commit = events.getFirst().required("committedIndex").asLong();
            long index = Long.parseLong(shown.get(1));
            long current = answer.headers().firstValueAsLong("X-Qraft-Index").orElseThrow();
            assertTrue(commit <= index && index <= current, shown + " expected index " + commit + " to " + current);
        });
    }

    /** Counts all pages of the journal the watch starts from, up to the number the server can retain. */
    private static int journalSize() {
        String path = "/v1/operator/events?limit=1000";
        JsonNode page = browser.readFrom("server1", path);
        int capacity = page.required("capacity").asInt();
        int count = page.required("events").size();
        while (count < capacity && page.path("status").asText().equals("more")) {
            String cursor = URLEncoder.encode(page.required("next").asText(), StandardCharsets.UTF_8);
            page = browser.readFrom("server1", path + "&after=" + cursor);
            assertFalse(page.required("events").isEmpty(), cursor);
            count += page.path("events").size();
        }
        if (count < capacity) assertEquals("complete", page.path("status").asText());
        return Math.min(count, capacity);
    }

    /**
     * Each server has its own journal. The stream also delivers unrelated events, including audits of our own reads.
     * Compare the key events in the log with the events of this journey's key on the server serving the page.
     */
    private static void watchedEvents(String key, List<String> types) {
        String rows = WATCH_ROWS + "[td[4]='key.set' or td[4]='key.deleted']/td[position()>1]";
        browser.reads(rows, () -> {
            List<JsonNode> events = eventsOf("server1", "tenant=default&namespace=default&key=" + key);
            assertEquals(types, events.stream().map(event -> event.path("type").asText()).toList());
            return cells(events, event -> List.of("Delivered", event.required("committedIndex").asText(),
                    event.path("type").asText()));
        });
    }

    /** An indexed watch logs each new index once. Events can share an index or have none. */
    private static void checkIndexedLog(int deliveries) {
        checkWatchLog(deliveries);
        long newer = Long.MAX_VALUE;
        for (String cell : browser.texts(WATCH_ROWS + "[td[2]='Delivered']/td[3]")) {
            long index = Long.parseLong(cell);
            assertTrue(index < newer, "expected an index before " + newer + ", got " + index);
            newer = index;
        }
    }

    /** All deliveries stay above the start row, newest first, with times in UTC and no intervening failure. */
    private static void checkWatchLog(int deliveries) {
        List<String> log = browser.texts(WATCH_ROWS + "/td");
        assertEquals(0, log.size() % 4, log::toString);
        assertTrue(log.size() >= (deliveries + 1) * 4, log::toString);
        Instant newer = Instant.ofEpochMilli(((Number) browser.page.executeScript("return Date.now();")).longValue());
        for (int row = 0; row < log.size(); row += 4) {
            Instant at = Instant.from(UTC.parse(log.get(row)));
            assertFalse(at.isAfter(newer), log::toString);
            assertEquals(row == log.size() - 4 ? "Started" : "Delivered", log.get(row + 1), log::toString);
            newer = at;
        }
    }

    /** Selects the session to acquire the open key with, and opens the review of the acquisition. */
    private static void reviewAcquisition(String session) {
        browser.button("Acquire");
        browser.choose("select[aria-label='Acquire with session']", session);
        browser.button("Review");
    }

    /** Selects the session to acquire the open key with, and acquires it. */
    private static void acquire(String session) {
        reviewAcquisition(session);
        browser.commit("Acquire");
        browser.closeOutcome();
    }

    /** Creates a session on the journeys' node, which must be registered, and answers its ID. */
    private static String sessionWithLockDelay(String delay) {
        return createSession("{\"Node\":\"" + NODE + "\",\"Name\":\"" + name() + "\",\"LockDelay\":\"" + delay
                + "\"}");
    }

    /**
     * Creates the session `body` describes through the API, as a process that takes locks does, and answers its ID. Its
     * node must be registered; one that sends no heartbeat, as the journeys' do not, is given up 90 s after it was last
     * registered, and its sessions end with it, so a journey registers the node it binds sessions to.
     */
    private static String createSession(String body) {
        return browser.json("PUT", "/v1/session/create", body).path("ID").asText();
    }

    /** Acquires `key`, its query any, for `session` in `headers`' scope through the API, as another writer does. */
    private static void assertAcquires(String key, String session, String value, String... headers) {
        String path = "/v1/kv/" + key + (key.contains("?") ? "&" : "?") + "acquire=" + session;
        assertTrue(browser.json("PUT", path, value, headers).asBoolean(), path);
    }

    /** Opens the review of the session the form gives, offered once the server has said the token may create it. */
    private static void reviewSession() {
        await().atMost(WAIT).pollInterval(Duration.ofMillis(500)).until(() -> {
            if (browser.present("//button[normalize-space()='Review']")) browser.button("Review");
            return browser.present("//div[contains(concat(' ', @class, ' '), ' ant-card ')]");
        });
    }

    /** Waits until the open review, titled `title`, says `lines` and nothing else. */
    private static void reviewSays(String title, String... lines) {
        browser.reads("//section[@aria-label='" + title + "']//p", () -> List.of(lines));
    }

    /** The row of the session `id` in the Sessions table, as an XPath. */
    private static String sessionRow(String id) {
        return "//table[@aria-label='Sessions']/tbody/tr[td[1][normalize-space()='" + id + "']]";
    }

    /**
     * Waits until the Sessions table lists what `server`, whose page is open, answers of every session, or of those bound
     * to `node`, all but the time left, which runs.
     */
    private static void sessionsShown(String server, String node) {
        browser.reads("//table[@aria-label='Sessions']/tbody/tr/td[position() != 7]", () -> {
            JsonNode held = browser.readFrom(server, "/v1/internal/ui/locks").path("Held");
            return cells(browser.readFrom(server, "/v1/internal/ui/sessions").path("Sessions"), session -> {
                if (node != null && !node.equals(session.path("Node").asText())) return List.of();
                String id = session.path("ID").asText();
                String ttl = session.path("TTL").asText();
                long keys = StreamSupport.stream(held.spliterator(), false)
                        .filter(key -> id.equals(key.path("Session").asText())).count();
                return List.of(id, session.path("Name").asText(), session.path("Node").asText(),
                        session.path("Behavior").asText().equals("delete") ? "Delete its keys" : "Release its keys",
                        ttl.isEmpty() ? "None" : ttl, lockDelay(session.path("LockDelay").asLong()),
                        Long.toString(keys), session.path("CreateIndex").asText());
            });
        });
    }

    /** A lock delay of `nanos` as the interface shows it. */
    private static String lockDelay(long nanos) {
        return nanos == 0 ? "None" : BigDecimal.valueOf(nanos, 9).stripTrailingZeros().toPlainString() + " s";
    }

    /**
     * Waits until the element `xpath` finds counts down to `end` by the browser's clock. The page reads that clock once a
     * second and rounds down, so what it shows may be up to 2 s more than is left, and never less.
     */
    private static void timeLeftShown(String xpath, Supplier<JsonNode> end) {
        await().atMost(WAIT).pollInterval(Duration.ofMillis(250)).untilAsserted(() -> {
            String shown = String.join(" and ", browser.texts(xpath));
            Instant now = Instant.ofEpochMilli(((Number) browser.page.executeScript("return Date.now();")).longValue());
            Matcher left = TIME_LEFT.matcher(shown);
            assertTrue(left.find(), xpath + " shows no time left: " + shown);
            long minutes = left.group(1) == null ? 0 : Long.parseLong(left.group(1));
            long ahead = minutes * 60 + Long.parseLong(left.group(2))
                    - Duration.between(now, Instant.parse(end.get().asText())).toSeconds();
            assertTrue(ahead >= 0 && ahead <= 2, xpath + " shows " + shown + ", " + ahead + " s more than is left");
        });
    }

    /**
     * Waits, for as long as `limit`, until the open page of the session `id` gives the renewal the leader, `server`,
     * holds, and with it the deadline.
     */
    private static void renewalShown(String server, String id, Duration limit) {
        browser.reads("//dd[@data-field='Last renewed']", limit,
                () -> List.of(utc(sessionOn(server, id).path("RenewedAt"))));
        String lapses = browser.text("//dd[@data-field='Lapses']");
        String deadline = utc(sessionOn(server, id).path("ExpiresAt"));
        assertTrue(lapses.startsWith(deadline + ", in "), lapses + " is not the deadline " + deadline);
    }

    /** Waits until the open page of the session `id` says that it has ended, and `why`. */
    private static void endedShown(String id, String why) {
        browser.shown("//*[normalize-space()='No session " + id + " exists: it has ended, or never existed.']");
        browser.shown("//*[normalize-space()='" + why + "']");
    }

    /** Why a session ended, as the interface says the `reason` its event gives. */
    private static String whyEnded(String reason) {
        return switch (reason) {
            case "destroyed" -> "It was destroyed.";
            case "ttl" -> "Its TTL lapsed without a renewal.";
            case "node" -> "Its node failed or left the catalog.";
            default -> throw new AssertionError("no reason " + reason);
        };
    }

    /** Creates `tenant` and `namespace` in it. */
    private static void createScope(String tenant, String namespace) {
        browser.json("PUT", "/v1/tenant", "{\"Name\":\"" + tenant + "\",\"Description\":\"\"}");
        browser.json("PUT", "/v1/namespace", "{\"Name\":\"" + namespace + "\",\"Tenant\":\"" + tenant
                + "\",\"Description\":\"\"}");
    }

    /** The scope of a held key as the interface shows it. */
    private static String scopeOf(JsonNode held) {
        return held.path("Tenant").asText() + "/" + held.path("Namespace").asText();
    }

    /** The page of a folder or a key, below the interface's own address. */
    private static String keyValue(String path) {
        return path.isEmpty() ? "kv" : "kv?path=" + URLEncoder.encode(path, StandardCharsets.UTF_8);
    }

    /** Opens the folder or key named `name` in the open folder's table. */
    private static void openInFolder(String name) {
        browser.click("//table[@aria-label='Keys']//a[normalize-space()='" + name + "']");
    }

    private static void openBreadcrumb(String name) {
        browser.click("//nav[@aria-label='Folders']//a[normalize-space()='" + name + "']");
    }

    /**
     * Waits until the page is that of the folder `path`: its address, its breadcrumbs, and the folders and keys the API
     * holds in it, folders first and each group by name.
     */
    private static void folderShown(String ui, String path) {
        browser.reads("//table[@aria-label='Keys']/tbody/tr/td", () -> namesIn(path).stream()
                .sorted(Comparator.comparing((String name) -> !name.endsWith("/")).thenComparing(name -> name))
                .flatMap(name -> Stream.of(name, name.endsWith("/") ? "Folder" : "Key")).toList());
        addressAndBreadcrumbsShown(ui, path);
    }

    /** Waits until the breadcrumbs lead to the folders of `path`, a folder itself among them, at its own address. */
    private static void addressAndBreadcrumbsShown(String ui, String path) {
        List<String> folders = new ArrayList<>(List.of("Key/Value"));
        for (int from = 0, slash = path.indexOf('/'); slash >= 0; from = slash + 1, slash = path.indexOf('/', from)) {
            folders.add(path.substring(from, slash + 1));
        }
        browser.reads("//nav[@aria-label='Folders']//a", () -> folders);
        assertEquals(ui + keyValue(path), browser.page.getCurrentUrl());
    }

    /** The folders, ending in /, and keys the API holds directly in the folder `path`, in the order of keys. */
    private static List<String> namesIn(String path) {
        return StreamSupport.stream(browser.json("GET", "/v1/kv/" + path + "?keys&separator=/", null).spliterator(),
                false).map(key -> key.asText().substring(path.length())).toList();
    }

    /** Waits until the page's fields give `size`, `flags` and `session`, and the indexes the API holds for `key`. */
    private static void entryShown(String key, String size, String flags, String session) {
        browser.reads("//div[dd/@data-field]/*", () -> {
            JsonNode entry = entryOf(key);
            return List.of("Scope", "default/default", "Size", size, "Flags", flags,
                    "Created at index", entry.path("CreateIndex").asText(),
                    "Modified at index", entry.path("ModifyIndex").asText(),
                    "Lock index", entry.path("LockIndex").asText(), "Session", session);
        });
    }

    /** Waits until the open form says that `problems`, and nothing else, are wrong with it. */
    private static void problemsShown(String... problems) {
        browser.reads("//span[contains(concat(' ', @class, ' '), ' ant-typography-danger ')]", () -> List.of(problems));
    }

    /** What the field `selector` finds holds. */
    private static String held(String selector) {
        return browser.page.findElement(By.cssSelector(selector)).getDomProperty("value");
    }

    /**
     * Registers a service in each health and answers them by it, what needs attention first: one instance each,
     * `<service>-a`, with one check observed in that health, or for UNKNOWN declared and never observed. The names run
     * the other way, so a list in the order of names is not one in the order of health.
     */
    private static Map<String, String> registerAServiceInEachHealth(String base) {
        Map<String, String> services = new LinkedHashMap<>();
        for (String health : HEALTHS) {
            String service = base + "-" + (HEALTHS.size() - services.size());
            services.put(health, service);
            registerInstance(service, service + "-a", "eu-west", 8081, true);
            if (!health.equals("UNKNOWN")) observe(service, health);
        }
        return services;
    }

    /** Registers `instance` of `service` on the journeys' node, declaring the check {@link #observe} reports. */
    private static void registerInstance(String service, String instance, String region, int port, boolean enabled) {
        browser.json("PUT", "/v1/catalog/register", """
                {"node":{"address":"10.0.0.9"},"service":{"serviceId":"%s","serviceName":"%s","address":"10.0.0.9",
                 "port":%d,"tags":["tag-of-%s"],"metadata":{"owner":"%s"},"datacenter":"dc1","region":"%s","enabled":%s,
                 "checks":["check-of-%s"]}}"""
                .formatted(instance, service, port, service, instance, region, enabled, service));
    }

    /**
     * Observes the check of `<service>-a` in `health`, an hour before the servers accept it, so that the two times
     * cannot be taken for each other, and for longer than the class may run, so that it does not expire.
     */
    private static void observe(String service, String health) {
        browser.json("PUT", "/v1/catalog/check/observe", """
                {"serviceId":"%s-a","checkId":"check-of-%s","status":"%s","sequenceNumber":1,"observedAt":"%s",
                 "ttlMillis":7200000,"required":true,"output":"output of %s"}"""
                .formatted(service, service, health, Instant.now().minus(Duration.ofHours(1)), service));
    }

    private static void deregister(String instance) {
        browser.json("PUT", "/v1/catalog/deregister", "{\"serviceId\":\"" + instance + "\"}");
    }

    /** A token with one policy of its own, both named `name`, holding `rules`. */
    private static JsonNode tokenWith(String name, String rules) {
        browser.json("PUT", "/v1/acl/policy", "{\"name\":\"" + name + "\",\"rules\":" + rules + "}");
        return browser.json("PUT", "/v1/acl/token",
                "{\"description\":\"" + name + "\",\"policies\":[{\"name\":\"" + name + "\"}]}");
    }

    private static void deleteWithItsPolicy(JsonNode token) {
        browser.json("DELETE", "/v1/acl/token/" + token.path("accessorId").asText(), null);
        browser.json("DELETE", "/v1/acl/policy/" + token.path("policies").path(0).path("id").asText(), null);
    }

    /** Asks the open page's explanation whether `token` has `access` to what the panel names, which must be `answer`. */
    private static void explain(JsonNode token, String access, String answer) {
        browser.replace(EXPLAIN + "input[aria-label='Accessor ID']", token.path("accessorId").asText());
        browser.choose(EXPLAIN + "select[aria-label='Access']", access);
        browser.button("Explain");
        browser.reads("//section[@aria-label='Explain a decision']"
                + "//*[contains(concat(' ', @class, ' '), ' ant-alert-message ')]", () -> List.of(answer));
    }

    private static void openTab(String label) {
        browser.click("//div[@role='tab' and normalize-space()='" + label + "']");
    }

    /** The first table after the heading `title`. */
    private static String tableUnder(String title) {
        return "(//h3[normalize-space()='" + title + "']/following::table)[1]";
    }

    /** The cells of a table with a row for each of `items`, one row after another. */
    private static List<String> cells(Iterable<JsonNode> items, Function<JsonNode, List<String>> row) {
        List<String> cells = new ArrayList<>();
        items.forEach(item -> cells.addAll(row.apply(item)));
        return cells;
    }

    /** Waits until Health Checks lists `checks`, what needs attention first, or says that none matches. */
    private static void checksShown(Supplier<List<JsonNode>> checks) {
        browser.reads("//tbody/tr/td", () -> {
            // The API's order is by service, instance and check, which a stable sort by health keeps.
            List<JsonNode> listed = checks.get().stream()
                    .sorted(Comparator.comparingInt(check -> HEALTHS.indexOf(check.path("status").asText()))).toList();
            return listed.isEmpty() ? List.of("No check matches the filters.") : cells(listed, check -> List.of(
                    check.path("serviceName").asText(), check.path("serviceId").asText(),
                    check.path("nodeId").asText() + "\n" + capitalised(check.path("nodeStatus").asText()),
                    check.path("checkId").asText(), healthLabel(check.path("status").asText()), resultOf(check),
                    check.path("output").asText()));
        });
    }

    /** The checks the servers hold in `health`, or in every health for ANY. */
    private static List<JsonNode> checksIn(String health) {
        List<JsonNode> checks = new ArrayList<>();
        browser.json("GET", "/v1/health/state/" + health.toLowerCase(Locale.ROOT), null).forEach(checks::add);
        return checks;
    }

    private static List<JsonNode> checksOf(String service) {
        return checksIn("ANY").stream().filter(check -> service.equals(check.path("serviceName").asText())).toList();
    }

    /** A client node's row: what the catalog holds of it, its services in the default scope and their failing checks. */
    private static List<String> nodeCells(JsonNode node) {
        String name = node.path("name").asText();
        int services = browser.json("GET", "/v1/catalog/node-services/" + name, null).size();
        long failing = checksIn("ANY").stream().filter(check -> name.equals(check.path("nodeId").asText()))
                .filter(check -> List.of("CRITICAL", "WARNING").contains(check.path("status").asText())).count();
        return List.of(name, node.path("id").asText("Not assigned"), capitalised(node.path("status").asText()),
                node.path("address").asText(), node.path("datacenter").asText("no datacenter") + " / "
                        + node.path("region").asText("no region"),
                node.path("metadata").path("qraft.version").asText("Not reported"),
                node.path("registrationTime").isNull() ? "Not recorded" : utc(node.path("registrationTime")),
                node.path("lastHeartbeat").isNull() ? "No heartbeat yet" : utc(node.path("lastHeartbeat")),
                services + (services == 1 ? " service" : " services"),
                failing == 0 ? "None failing" : failing + " failing");
    }

    /** The rows of an events table for the default scope's events of `one`, a `service=` or `key=`, on server1. */
    private static List<String> eventRows(String one) {
        return eventRows("server1", "tenant=default&namespace=default&" + one);
    }

    /** The rows of an events table for the events `query` asks of `server`. */
    private static List<String> eventRows(String server, String query) {
        return cells(eventsOf(server, query), DockerAdminUiBrowserTest::eventCells);
    }

    /** The events `query` asks for in the journal of `server`, newest first: each server keeps its own. */
    private static List<JsonNode> eventsOf(String server, String query) {
        List<JsonNode> newestFirst = new ArrayList<>();
        browser.readFrom(server, EVENTS + "?limit=1000&" + query).path("events")
                .forEach(event -> newestFirst.add(0, event));
        return newestFirst;
    }

    /** An event's row in an events table. */
    private static List<String> eventCells(JsonNode event) {
        List<String> details = new ArrayList<>();
        event.path("event").properties().forEach(field -> details.add(field.getKey() + "="
                + (field.getValue().isTextual() ? field.getValue().asText() : field.getValue().toString())));
        String severity = switch (event.path("severity").asText()) {
            case "info" -> "i Info";
            case "warning" -> "! Warning";
            default -> "✕ Error";
        };
        return List.of(utc(event.path("observedAt")), severity, event.path("category").asText(),
                event.path("type").asText(), event.path("node").asText(), event.path("term").asText(),
                event.path("committedIndex").asText("—"),
                event.has("tenant") ? event.path("tenant").asText() + " / " + event.path("namespace").asText("—") : "—",
                details.isEmpty() ? "—" : String.join(", ", details));
    }

    /** When a check was observed, when the servers accepted it, and by when it must be renewed, as a table says it. */
    private static String resultOf(JsonNode check) {
        return "Observed " + utc(check.path("observedAt")) + "\nAccepted " + utc(check.path("acceptedAt"))
                + "\nRenew by " + utc(check.path("deadline"));
    }

    /** An instant as the interface shows it: in UTC, to the second. */
    private static String utc(JsonNode instant) {
        return UTC.format(Instant.parse(instant.asText()));
    }

    /** A health as the interface shows it, its mark before its name. */
    private static String healthLabel(String health) {
        String mark = switch (health) {
            case "CRITICAL" -> "✕";
            case "WARNING" -> "!";
            case "MAINTENANCE" -> "‖";
            case "UNKNOWN" -> "?";
            case "PASSING" -> "✓";
            default -> throw new AssertionError("no health " + health);
        };
        return mark + " " + capitalised(health);
    }

    private static String capitalised(String word) {
        return word.substring(0, 1).toUpperCase(Locale.ROOT) + word.substring(1).toLowerCase(Locale.ROOT);
    }

    /** The summary of `service` the Services list is read from. */
    private static JsonNode summaryOf(String service) {
        for (JsonNode summary : browser.json("GET", "/v1/internal/ui/services", null)) {
            if (service.equals(summary.path("name").asText())) return summary;
        }
        throw new AssertionError("no summary of " + service);
    }

    /** The instances of `service`, each with its checks and its node's status. */
    private static JsonNode healthOf(String service) {
        return browser.json("GET", "/v1/health/service/" + service, null);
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

    /** The session `id` as `server` answers it: with its renewal and its deadline when `server` leads. */
    private static JsonNode sessionOn(String server, String id) {
        for (JsonNode session : browser.readFrom(server, "/v1/internal/ui/sessions").path("Sessions")) {
            if (id.equals(session.path("ID").asText())) return session;
        }
        throw new AssertionError("no session " + id + " on " + server);
    }

    /** The session named `name`, or a missing node. */
    private static JsonNode sessionNamed(String name) {
        return namedIn(browser.json("GET", "/v1/internal/ui/sessions", null).path("Sessions"), name);
    }

    private static List<String> sessionIds() {
        return StreamSupport.stream(browser.json("GET", "/v1/internal/ui/sessions", null).path("Sessions")
                .spliterator(), false).map(session -> session.path("ID").asText()).toList();
    }

    /** The entry of `key` as the API answers it. */
    private static JsonNode entryOf(String key) {
        return browser.json("GET", "/v1/kv/" + key, null).path(0);
    }

    /** When the lock delay that runs on `key` ends. */
    private static JsonNode lockDelayOf(String key) {
        for (JsonNode delay : browser.json("GET", "/v1/internal/ui/locks", null).path("Delays")) {
            if (key.equals(delay.path("Key").asText())) return delay.path("Until");
        }
        throw new AssertionError("no lock delay runs on " + key);
    }

    /** The session that holds `key`, or null when none does. */
    private static String holderOf(String key) {
        JsonNode session = entryOf(key).path("Session");
        return session.isMissingNode() || session.isNull() ? null : session.asText();
    }

    /** The entry named `name` in a list of tenants, namespaces or sessions, or a missing node. */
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
