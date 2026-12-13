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

import dev.mars.qraft.testing.fault.DockerLogCaptureHelper;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.openqa.selenium.By;
import org.openqa.selenium.Keys;
import org.openqa.selenium.OutputType;
import org.openqa.selenium.WebElement;
import org.openqa.selenium.chrome.ChromeOptions;
import org.openqa.selenium.logging.LogEntry;
import org.openqa.selenium.logging.LogType;
import org.openqa.selenium.logging.LoggingPreferences;
import org.openqa.selenium.remote.RemoteWebDriver;
import org.testcontainers.containers.ComposeContainer;
import org.testcontainers.selenium.BrowserWebDriverContainer;
import org.testcontainers.utility.DockerImageName;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.regex.Pattern;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The administrative interface in a real browser: a Chromium container on the cluster's network loads the page a
 * server container serves from the jar it was built from, under that server's content security policy, and an
 * operator signed in with the management token uses it. Each journey fails on any warning or error in the browser's
 * console: a script that failed to load, an uncaught exception, a request refused, or anything the content security
 * policy blocked, which jsdom, where the Vitest tests run, neither loads nor enforces (interface contract task list,
 * decision 4). A failing journey leaves the page as the browser showed it in {@code target/browser-screenshots/}.
 *
 * <p>Requires Docker. Excluded from the default build; run with
 * {@code mvn test -Dgroups=docker -Dtest.excludedGroups=}.
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2026-12-12
 * @version 1.1
 */
@Tag("docker")
@Timeout(value = 10, unit = TimeUnit.MINUTES)
class DockerAdminUiBrowserTest {
    /**
     * The Chromium image whose Selenium Grid matches the Selenium client in pom.xml, {@code selenium.version}: the
     * Selenium project's build of {@code standalone-chrome} for amd64 and arm64, which Testcontainers knows only by the
     * older name.
     */
    private static final DockerImageName BROWSER = DockerImageName.parse("selenium/standalone-chromium:4.55.0")
            .asCompatibleSubstituteFor("selenium/standalone-chrome");
    /** The test-only management secret in {@code docker/config/three-node-acl/management-token}. */
    private static final String MANAGEMENT = "3f1c6b2a-8d4e-4f7a-9b2c-5e6d7f8a9b0c";
    /** The accessor ID of the built-in global-management policy every server installs. */
    private static final String GLOBAL_MANAGEMENT_POLICY = "00000000-0000-0000-0000-000000000001";
    /** The interface as the browser reaches it: by its server's name on the cluster's network. */
    private static final String INTERFACE = "http://server1:8080/ui/";
    /** Where a failing journey leaves the page as the browser showed it; below target/, where nothing is committed. */
    private static final Path SCREENSHOTS = Path.of("target", "browser-screenshots");
    private static final Duration WAIT = Duration.ofSeconds(30);
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    private static ComposeContainer cluster;
    private static BrowserWebDriverContainer browser;
    private static RemoteWebDriver page;
    private static List<String> servers;

    /** One cluster with access control on and one browser for every journey, signed in with the management token. */
    @BeforeAll
    static void signIn() {
        cluster = SharedDockerClusterFixture.startIsolatedThreeNodeAclCluster();
        servers = SharedDockerClusterFixture.getNodeEndpoints(cluster, 3);
        await().atMost(Duration.ofSeconds(60)).until(() -> servers.stream().anyMatch(server ->
                status(send(server, "GET", "/v1/acl/token/self", null)) == 200));
        browser = new BrowserWebDriverContainer(BROWSER).withNetworkMode(SharedDockerClusterFixture.networkOf(cluster));
        browser.start();
        page = new RemoteWebDriver(browser.getSeleniumAddress(), options());

        page.get(INTERFACE);
        page.findElement(By.cssSelector("input[aria-label='Token secret']")).sendKeys(MANAGEMENT);
        page.findElement(By.xpath("//button[@type='submit']")).click();
        shown("//h2[normalize-space()='Services']");
    }

    @AfterAll
    static void stop() {
        try {
            if (page != null) page.quit();
        } finally {
            if (browser != null) {
                DockerLogCaptureHelper.capture(browser.getContainerId(), "browser", browser.getLogs());
                browser.stop();
            }
            if (cluster != null) SharedDockerClusterFixture.stopAndCapture(cluster);
        }
    }

    @Test
    void anOperatorSeesAServiceArriveFollowsItsEventAndOpensItsPage() throws Exception {
        journey("arriving-service", () -> {
            page.get(INTERFACE);
            shown("//h2[normalize-space()='Services']");
            String first = name();
            register(first);
            shown("//a[normalize-space()='" + first + "']");

            page.findElement(By.xpath("//nav[@aria-label='Primary']//a[normalize-space()='Events']")).click();
            shown("//*[starts-with(normalize-space(), 'Following from cursor')]");
            String second = name();
            register(second);
            shown("//td[contains(., 'serviceName=" + second + "')]");

            page.get(INTERFACE + "services/" + first);
            shown("//h2[normalize-space()='Service: " + first + "']");
        });
    }

    /**
     * Every page the navigation links to, and a page of each thing one names, opens with its heading and with no read
     * that failed: each read the page makes is answered by a real server, in the fields the interface reads.
     */
    @Test
    void everyViewOpensAndReadsWhatItShows() throws Exception {
        journey("every-view", () -> {
            String service = name();
            register(service);
            String key = name();
            assertEquals(200, status(firstAnswering("PUT", "/v1/kv/" + key, "a value")));
            page.get(INTERFACE);
            shown("//h2[normalize-space()='Services']");

            Set<String> addresses = new LinkedHashSet<>();
            for (WebElement link : page.findElements(By.xpath("//nav[@aria-label='Primary']//a"))) {
                addresses.add(link.getDomProperty("href"));
            }
            assertTrue(addresses.size() >= 15, "the navigation of a management token: " + addresses);
            addresses.addAll(List.of(INTERFACE + "services/" + service,
                    INTERFACE + "kv?path=" + URLEncoder.encode(key, StandardCharsets.UTF_8),
                    INTERFACE + "access/policies/" + GLOBAL_MANAGEMENT_POLICY,
                    INTERFACE + "tenants/default",
                    INTERFACE + "namespaces/default/default"));

            for (String address : addresses) {
                page.get(address);
                shown("//h2");
                // A read that fails shows a panel named for it; none must, for as long as the page settles.
                await().during(Duration.ofSeconds(1)).atMost(Duration.ofSeconds(10)).until(() ->
                        page.findElements(By.xpath("//*[@role='alert' and contains(@aria-label, 'could not be')]"))
                                .isEmpty());
                assertFalse(page.getPageSource().contains("No such view"), address);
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
        String key = name();
        Pattern missing = Pattern.compile(Pattern.quote(INTERFACE.replace("/ui/", "/v1/kv/") + key)
                + "\\?\\S* - Failed to load resource: the server responded with a status of 404 \\(Not Found\\)");
        journey("key-changes", List.of(missing), () -> {
            page.get(INTERFACE + "kv");
            click("//button[normalize-space()='Create a key']");
            type("input[aria-label='Name']", key);
            type("textarea[aria-label='New value']", "first");
            click("//button[normalize-space()='Review']");
            click("//button[normalize-space()='Create']");
            committed();
            assertEquals("first", raw(key));

            click("//a[normalize-space()='Open " + key + "']");
            click("//button[normalize-space()='Edit']");
            // As a person replaces it: clear() would not tell React's controlled textarea the value changed.
            WebElement value = page.findElement(By.cssSelector("textarea[aria-label='New value']"));
            value.sendKeys(Keys.chord(Keys.CONTROL, "a"), Keys.DELETE, "second");
            click("//button[normalize-space()='Review']");
            click("//button[normalize-space()='Save']");
            committed();
            assertEquals("second", raw(key));

            page.get(INTERFACE + "kv?path=" + URLEncoder.encode(key, StandardCharsets.UTF_8));
            click("//button[normalize-space()='Delete']");
            List<WebElement> deletes = page.findElements(By.xpath("//button[normalize-space()='Delete']"));
            deletes.getLast().click();
            committed();
            await().atMost(WAIT).until(() -> status(firstAnswering("GET", "/v1/kv/" + key + "?raw", null)) == 404);
        });
    }

    private static void journey(String name, Journey steps) throws Exception {
        journey(name, List.of(), steps);
    }

    /**
     * Runs a journey with a console of its own, which must hold no warning or error but those `expected` names, each
     * matched whole, and leaves a screenshot if it fails.
     */
    private static void journey(String name, List<Pattern> expected, Journey steps) throws Exception {
        page.manage().logs().get(LogType.BROWSER);
        List<LogEntry> console = new ArrayList<>();
        try {
            steps.run();
            console.addAll(page.manage().logs().get(LogType.BROWSER).getAll());
            assertEquals(List.of(), console.stream()
                    .filter(entry -> entry.getLevel().intValue() >= Level.WARNING.intValue())
                    .filter(entry -> expected.stream()
                            .noneMatch(pattern -> pattern.matcher(entry.getMessage()).matches()))
                    .map(LogEntry::toString).toList(), "the browser's console warned or failed");
        } catch (Throwable failure) {
            Files.createDirectories(SCREENSHOTS);
            Path shot = SCREENSHOTS.resolve(name + ".png");
            Files.write(shot, page.getScreenshotAs(OutputType.BYTES));
            failure.addSuppressed(new AssertionError("the page as the browser showed it: " + shot.toAbsolutePath()));
            throw failure;
        }
    }

    @FunctionalInterface
    private interface Journey {
        void run() throws Exception;
    }

    /** Chromium, keeping every console message the page writes for the test to read. */
    private static ChromeOptions options() {
        LoggingPreferences logging = new LoggingPreferences();
        logging.enable(LogType.BROWSER, Level.ALL);
        ChromeOptions options = new ChromeOptions();
        options.setCapability(ChromeOptions.LOGGING_PREFS, logging);
        return options;
    }

    private static String name() {
        return "browser-" + UUID.randomUUID().toString().substring(0, 8);
    }

    /** Waits until the page shows an element `xpath` finds. */
    private static void shown(String xpath) {
        await().atMost(WAIT).pollInterval(Duration.ofMillis(250))
                .until(() -> !page.findElements(By.xpath(xpath)).isEmpty());
    }

    private static void click(String xpath) {
        shown(xpath);
        page.findElement(By.xpath(xpath)).click();
    }

    private static void type(String selector, String text) {
        await().atMost(WAIT).until(() -> !page.findElements(By.cssSelector(selector)).isEmpty());
        page.findElement(By.cssSelector(selector)).sendKeys(text);
    }

    /** Waits for the outcome of a change, which must be a commit. */
    private static void committed() {
        shown("//section[@aria-label='Outcome']");
        String outcome = page.findElement(By.xpath("//section[@aria-label='Outcome']")).getText();
        assertTrue(outcome.contains("Committed and applied"), outcome);
    }

    /** A key's value as the API answers it, read from whichever server answers. */
    private static String raw(String key) {
        HttpResponse<String> answer = firstAnswering("GET", "/v1/kv/" + key + "?raw", null);
        assertEquals(200, status(answer), key);
        return answer.body();
    }

    /** Registers one instance of `name` through whichever server answers, as a client registers its services. */
    private static void register(String name) {
        String body = """
                {"node":{"address":"10.0.0.9"},"service":{"serviceId":"%s-1","serviceName":"%s","address":"10.0.0.9",
                 "port":8081,"tags":[],"metadata":{},"enabled":false}}""".formatted(name, name);
        await().atMost(WAIT).until(() -> status(firstAnswering("PUT", "/v1/catalog/register", body)) == 200);
    }

    /** The first answer that is not a failure to connect, trying each server in turn. */
    private static HttpResponse<String> firstAnswering(String method, String path, String body) {
        for (String server : servers) {
            HttpResponse<String> answer = send(server, method, path, body);
            if (answer != null) return answer;
        }
        return null;
    }

    private static HttpResponse<String> send(String server, String method, String path, String body) {
        try {
            HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(server + path))
                    .timeout(Duration.ofSeconds(5)).header("X-Qraft-Token", MANAGEMENT)
                    .header("X-Qraft-Node", "browser-node").header("Content-Type", "application/json")
                    .method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                            : HttpRequest.BodyPublishers.ofString(body));
            return HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
        } catch (Exception unanswered) {
            return null;
        }
    }

    private static int status(HttpResponse<String> response) {
        return response == null ? -1 : response.statusCode();
    }
}
