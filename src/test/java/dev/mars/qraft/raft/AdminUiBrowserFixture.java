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
import dev.mars.qraft.testing.fault.DockerLogCaptureHelper;
import org.openqa.selenium.By;
import org.openqa.selenium.Keys;
import org.openqa.selenium.OutputType;
import org.openqa.selenium.WebElement;
import org.openqa.selenium.chrome.ChromeDriver;
import org.openqa.selenium.chrome.ChromeOptions;
import org.openqa.selenium.logging.LogEntry;
import org.openqa.selenium.logging.LogType;
import org.openqa.selenium.logging.LoggingPreferences;
import org.openqa.selenium.remote.RemoteWebDriver;
import org.testcontainers.containers.ComposeContainer;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.selenium.BrowserWebDriverContainer;
import org.testcontainers.utility.DockerImageName;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.regex.Pattern;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The administrative interface in a real browser on a test cluster: a Chromium container on the
 * cluster's network, or with {@code -Dqraft.browser=headed} a Chrome window on this machine for a person to watch. It
 * signs in as any token, runs a journey with a console of its own that must hold no warning or error the journey did
 * not declare, leaves a screenshot of a failing journey in {@code target/browser-screenshots/}, and asks the API
 * directly what a change through the interface did.
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2026-12-13
 * @version 1.4
 */
final class AdminUiBrowserFixture implements AutoCloseable {
    /**
     * The Chromium image whose Selenium Grid matches the Selenium client in pom.xml, {@code selenium.version}: the
     * Selenium project's build of {@code standalone-chrome} for amd64 and arm64, which Testcontainers knows only by the
     * older name.
     */
    private static final DockerImageName BROWSER = DockerImageName.parse("selenium/standalone-chromium:4.55.0")
            .asCompatibleSubstituteFor("selenium/standalone-chrome");
    /**
     * {@code -Dqraft.browser=headed}: the journeys in a Chrome window on this machine, for a person to watch, in place
     * of the Chromium container. ChromeDriver comes from Selenium Manager, matched to the installed Chrome.
     */
    private static final boolean HEADED = "headed".equals(System.getProperty("qraft.browser"));
    /** The test-only management secret in {@code docker/config/three-node-acl/management-token}. */
    static final String MANAGEMENT = "3f1c6b2a-8d4e-4f7a-9b2c-5e6d7f8a9b0c";
    /** The catalog node the journeys' services are registered on, and their sessions bound to. */
    static final String NODE = "browser-node";
    /** Where a failing journey leaves the page as the browser showed it; below target/, where nothing is committed. */
    private static final Path SCREENSHOTS = Path.of("target", "browser-screenshots");
    static final Duration WAIT = Duration.ofSeconds(30);
    /** The panel of the tab that is open, as an XPath's start; a tab opened before stays on the page, hidden. */
    static final String OPEN_TAB = "//div[@role='tabpanel' and @aria-hidden='false']";
    private static final Pattern APPLIED_INDEX = Pattern.compile("Applied index (\\d+)");
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private static final ObjectMapper JSON = new ObjectMapper();

    private final List<String> servers;
    private final String defaultToken;
    private final BrowserWebDriverContainer browser;
    private GenericContainer<?> loopback;
    final RemoteWebDriver page;

    /** A browser for `cluster`, once one of its servers knows the management token. */
    AdminUiBrowserFixture(ComposeContainer cluster) {
        this(cluster, true);
    }

    /** For an already started cluster without access control, where there is no management token to wait for. */
    static AdminUiBrowserFixture withoutAccessControl(ComposeContainer cluster) {
        return new AdminUiBrowserFixture(cluster, false);
    }

    private AdminUiBrowserFixture(ComposeContainer cluster, boolean accessControl) {
        servers = SharedDockerClusterFixture.getNodeEndpoints(cluster, 3);
        defaultToken = accessControl ? MANAGEMENT : null;
        if (accessControl) {
            await().atMost(Duration.ofSeconds(60)).until(() -> servers.stream().anyMatch(server ->
                    status(send(server, MANAGEMENT, "GET", "/v1/acl/token/self", null)) == 200));
        }
        if (HEADED) {
            browser = null;
            page = new ChromeDriver(options());
        } else {
            browser = new BrowserWebDriverContainer(BROWSER)
                    .withNetworkMode(SharedDockerClusterFixture.networkOf(cluster));
            browser.start();
            page = new RemoteWebDriver(browser.getSeleniumAddress(), options());
        }
    }

    @Override
    public void close() {
        try {
            page.quit();
        } finally {
            try {
                if (loopback != null) captureAndStop(loopback, "browser-loopback");
            } finally {
                if (browser != null) captureAndStop(browser, "browser");
            }
        }
    }

    private static void captureAndStop(GenericContainer<?> container, String name) {
        try {
            DockerLogCaptureHelper.capture(container.getContainerId(), name, container.getLogs());
        } finally {
            container.stop();
        }
    }

    /** Chromium, keeping every console message the page writes for the journey to read. */
    private static ChromeOptions options() {
        LoggingPreferences logging = new LoggingPreferences();
        logging.enable(LogType.BROWSER, Level.ALL);
        ChromeOptions options = new ChromeOptions();
        options.setCapability(ChromeOptions.LOGGING_PREFS, logging);
        return options;
    }

    /**
     * The interface on `server`, a compose service, as the browser reaches it: in the container by the server's name on
     * the cluster's network; in a headed Chrome on this machine by the port the server's 8080 is published on.
     */
    String ui(String server) {
        return HEADED ? endpoint(server) + "/ui/" : "http://" + server + ":8080/ui/";
    }

    /** Where this machine reaches the API of `server`, a compose service. */
    private String endpoint(String server) {
        return servers.get(Integer.parseInt(server.substring("server".length())) - 1);
    }

    /** The interface on server1. */
    String ui() {
        return ui("server1");
    }

    /**
     * The same server1 page on the browser's loopback interface. The clipboard needs a secure context and on
     * build 106 Chromium reported a download from plain HTTP on the Compose network as insecure. Headed Chrome
     * already uses localhost. In Docker, share the browser's network namespace and forward only its loopback port
     * to server1, using the same socat image as Testcontainers' Compose port forwards. No port is published.
     */
    String loopbackUi() {
        if (HEADED) return ui();
        if (loopback == null) {
            GenericContainer<?> forward = new GenericContainer<>(DockerImageName.parse("alpine/socat:1.7.4.3-r0"))
                    .withNetworkMode("container:" + browser.getContainerId())
                    .withCreateContainerCmdModifier(command -> command.withEntrypoint("socat"))
                    // Chromium closes a cancelled connection completely. Do not wait for more data to send
                    // back after EOF on its socket (build 107, browser-loopback.log).
                    .withCommand("-d", "-d", "-t0", "TCP4-LISTEN:18080,bind=127.0.0.1,reuseaddr,fork",
                            "TCP4:server1:8080")
                    .waitingFor(Wait.forLogMessage(".*listening on .*127[.]0[.]0[.]1:18080.*\\n", 1));
            forward.start();
            loopback = forward;
        }
        return "http://127.0.0.1:18080/ui/";
    }

    /** A name no other journey uses, valid for a key, a service, a session, a tenant and a namespace. */
    static String name() {
        return "browser-" + UUID.randomUUID().toString().substring(0, 8);
    }

    // ---- Journeys -------------------------------------------------------------------------------------------------

    @FunctionalInterface
    interface Journey {
        void run() throws Exception;
    }

    void journey(String name, Journey steps) throws Exception {
        journey(name, List.of(), steps);
    }

    /**
     * Runs a journey with a console of its own, which must hold no warning or error but those `expected` names, each
     * matched whole, and leaves a screenshot if it fails.
     */
    void journey(String name, List<Pattern> expected, Journey steps) throws Exception {
        // The page the last journey left goes on reading, and its console with it, until another replaces it.
        page.get("about:blank");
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

    /**
     * The console line Chromium writes for an answer of `status` to a request to `path` below the interface's server
     * `base`, its query any: a request the journey makes refused on purpose.
     */
    static Pattern refused(String base, String path, int status, String reason) {
        return Pattern.compile(Pattern.quote(base.replace("/ui/", "") + path) + "(\\?\\S*)? - Failed to load resource: "
                + "the server responded with a status of " + status + " \\(" + Pattern.quote(reason) + "\\)");
    }

    // ---- The page -------------------------------------------------------------------------------------------------

    /** Opens the interface on `base` signed in with `secret`, signing out first whatever token is in use. */
    void signIn(String base, String secret) {
        page.get(base);
        await().atMost(WAIT).pollInterval(Duration.ofMillis(250)).until(() -> present("//input[@aria-label='Token secret']")
                || present("//button[@aria-label='Token in use']"));
        if (present("//button[@aria-label='Token in use']")) signOut();
        type("input[aria-label='Token secret']", secret);
        click("//button[@type='submit']");
        shown("//nav[@aria-label='Primary']");
    }

    /** Signs out through the token menu, and waits for the sign-in. */
    void signOut() {
        click("//button[@aria-label='Token in use']");
        click("//button[normalize-space()='Sign out']");
        shown("//input[@aria-label='Token secret']");
    }

    boolean present(String xpath) {
        return !page.findElements(By.xpath(xpath)).isEmpty();
    }

    /** Waits until the page shows an element `xpath` finds. */
    void shown(String xpath) {
        await().atMost(WAIT).pollInterval(Duration.ofMillis(250)).until(() -> present(xpath));
    }

    /** Waits until the page shows no element `xpath` finds. */
    void gone(String xpath) {
        await().atMost(WAIT).pollInterval(Duration.ofMillis(250)).until(() -> !present(xpath));
    }

    /** The text of the element `xpath` finds, once shown. */
    String text(String xpath) {
        shown(xpath);
        return page.findElement(By.xpath(xpath)).getText();
    }

    /**
     * What a person reads in each element `xpath` finds, in the page's order, leaving out those not shown, as on a tab
     * that is not open. One script reads them all, so the page cannot change between two of them.
     */
    @SuppressWarnings("unchecked")
    List<String> texts(String xpath) {
        return (List<String>) page.executeScript("""
                const found = document.evaluate(arguments[0], document, null,
                    XPathResult.ORDERED_NODE_SNAPSHOT_TYPE, null);
                return Array.from({ length: found.snapshotLength }, (_, item) => found.snapshotItem(item))
                    .filter(element => element.checkVisibility())
                    .map(element => element.innerText.trim());
                """, xpath);
    }

    /**
     * Waits until the elements `xpath` finds read as `expected`, which is asked again each time: the page follows the
     * cluster, and what the API answers may move on while the page catches up.
     */
    void reads(String xpath, Supplier<List<String>> expected) {
        reads(xpath, WAIT, expected);
    }

    /** As {@link #reads(String, Supplier)}, for what the page must show within `limit`. */
    void reads(String xpath, Duration limit, Supplier<List<String>> expected) {
        await().atMost(limit).pollInterval(Duration.ofMillis(250))
                .untilAsserted(() -> assertEquals(expected.get(), texts(xpath), xpath));
    }

    /** Waits until the page's own read holds `index`, so that the change it offers next starts from that state. */
    void reached(long index) {
        await().atMost(WAIT).pollInterval(Duration.ofMillis(250)).until(() ->
                texts("//span[contains(., 'Applied index ')]").stream().map(APPLIED_INDEX::matcher)
                        .anyMatch(read -> read.find() && Long.parseLong(read.group(1)) >= index));
    }

    void click(String xpath) {
        shown(xpath);
        page.findElement(By.xpath(xpath)).click();
    }

    /** Clicks the button whose text is `label`. */
    void button(String label) {
        click("//button[normalize-space()=" + literal(label) + "]");
    }

    void type(String selector, String text) {
        await().atMost(WAIT).until(() -> !page.findElements(By.cssSelector(selector)).isEmpty());
        page.findElement(By.cssSelector(selector)).sendKeys(text);
    }

    /**
     * Replaces what a field holds with `text`, as a person does: clear() would not tell React's controlled field the
     * value changed.
     */
    void replace(String selector, String text) {
        await().atMost(WAIT).until(() -> !page.findElements(By.cssSelector(selector)).isEmpty());
        WebElement field = page.findElement(By.cssSelector(selector));
        field.sendKeys(Keys.chord(Keys.CONTROL, "a"), Keys.DELETE, text);
    }

    /** Chooses `value` in the native select `selector`, once it offers it. */
    void choose(String selector, String value) {
        By option = By.cssSelector(selector + " option[value=\"" + value + "\"]");
        await().atMost(WAIT).until(() -> !page.findElements(option).isEmpty());
        page.findElement(option).click();
    }

    /** Chooses `option` in the Ant Design select whose input is labelled `label`, as the header's scope selector is. */
    void chooseIn(String label, String option) {
        click("//input[@aria-label=" + literal(label) + "]/ancestor::div[contains(concat(' ', @class, ' '), ' ant-select ')]");
        click("//div[contains(concat(' ', @class, ' '), ' ant-select-item-option ') and @title=" + literal(option) + "]");
    }

    /**
     * Submits the change the open review offers by its `action` button, and answers the outcome the page shows: the
     * buttons of a review are in its card.
     */
    String submit(String action) {
        click("//div[contains(concat(' ', @class, ' '), ' ant-card ')]//button[normalize-space()=" + literal(action) + "]");
        return text("//section[@aria-label='Outcome']//*[contains(concat(' ', @class, ' '), ' ant-alert-message ')]");
    }

    /** Submits the open review's change, which must commit. */
    void commit(String action) {
        String outcome = submit(action);
        assertTrue(outcome.startsWith("Committed and applied"), action + ": " + outcome);
    }

    /** Closes the outcome. */
    void closeOutcome() {
        click("//section[@aria-label='Outcome']//button[normalize-space()='Close']");
        gone("//section[@aria-label='Outcome']");
    }

    /** `text` as an XPath string literal. */
    static String literal(String text) {
        if (!text.contains("'")) return "'" + text + "'";
        return "concat('" + text.replace("'", "', \"'\", '") + "')";
    }

    // ---- The API --------------------------------------------------------------------------------------------------

    /** The first answer from a server, using the management token only on a cluster with access control. */
    HttpResponse<String> api(String method, String path, String body, String... headers) {
        return as(defaultToken, method, path, body, headers);
    }

    /** The first answer to `token`, as {@link #api}. */
    HttpResponse<String> as(String token, String method, String path, String body, String... headers) {
        for (String server : servers) {
            HttpResponse<String> answer = send(server, token, method, path, body, headers);
            if (answer != null) return answer;
        }
        return null;
    }

    /** The answer to the cluster request, which must be 200, as JSON. */
    JsonNode json(String method, String path, String body, String... headers) {
        return parsed(method + " " + path, api(method, path, body, headers));
    }

    /**
     * What `server`, a compose service, itself answers to a read of `path`, which must be 200, as JSON: its own journal,
     * or on the leader the sessions' timers, which no other server has.
     */
    JsonNode readFrom(String server, String path, String... headers) {
        return parsed(server + " GET " + path, getFrom(server, defaultToken, path, headers));
    }

    /** The answer of one particular server, including a refusal that belongs in its own audit file. */
    HttpResponse<String> getFrom(String server, String token, String path, String... headers) {
        return send(endpoint(server), token, "GET", path, null, headers);
    }

    private static JsonNode parsed(String request, HttpResponse<String> answer) {
        assertEquals(200, status(answer), request + ": " + (answer == null ? "unanswered" : answer.body()));
        try {
            return JSON.readTree(answer.body());
        } catch (IOException unreadable) {
            throw new AssertionError(request + " answered " + answer.body(), unreadable);
        }
    }

    /** The leader the answering server knows, once one is elected. */
    String leader() {
        AtomicReference<String> leader = new AtomicReference<>();
        await().atMost(Duration.ofSeconds(60)).pollInterval(Duration.ofMillis(500)).until(() -> {
            leader.set(json("GET", "/raft/status", null).path("leaderId").asText(""));
            return leader.get().matches("server[1-3]");
        });
        return leader.get();
    }

    /** A key's value as the API answers it in `headers`' scope, or null when there is no such key. */
    String raw(String key, String... headers) {
        HttpResponse<String> answer = api("GET", "/v1/kv/" + key + "?raw", null, headers);
        if (status(answer) == 404) return null;
        assertEquals(200, status(answer), key);
        return answer.body();
    }

    /** Writes a key through whichever server answers. */
    void put(String key, String value, String... headers) {
        HttpResponse<String> answer = api("PUT", "/v1/kv/" + key, value, headers);
        assertEquals(200, status(answer), key + ": " + (answer == null ? "unanswered" : answer.body()));
    }

    /**
     * Registers one instance of `name`, `name-1`, on {@link #NODE} in `headers`' scope, as a client registers its
     * services, through whichever server answers.
     */
    void register(String name, String... headers) {
        String body = """
                {"node":{"address":"10.0.0.9"},"service":{"serviceId":"%s-1","serviceName":"%s","address":"10.0.0.9",
                 "port":8081,"tags":[],"metadata":{},"enabled":false}}""".formatted(name, name);
        await().atMost(WAIT).until(() -> status(api("PUT", "/v1/catalog/register", body, headers)) == 200);
    }

    /** The answer of `server` to one request, or null; `headers`, names and values in turn, replace those sent always. */
    private static HttpResponse<String> send(String server, String token, String method, String path, String body,
                                             String... headers) {
        try {
            HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(server + path))
                    .timeout(Duration.ofSeconds(5))
                    .header("X-Qraft-Node", NODE).header("Content-Type", "application/json")
                    .method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                            : HttpRequest.BodyPublishers.ofString(body));
            if (token != null) request.header("X-Qraft-Token", token);
            for (int header = 0; header < headers.length; header += 2) {
                request.setHeader(headers[header], headers[header + 1]);
            }
            return HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
        } catch (Exception unanswered) {
            return null;
        }
    }

    static int status(HttpResponse<String> response) {
        return response == null ? -1 : response.statusCode();
    }
}
