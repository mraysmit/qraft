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
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.openqa.selenium.By;
import org.openqa.selenium.OutputType;
import org.openqa.selenium.chrome.ChromeOptions;
import org.openqa.selenium.logging.LogEntry;
import org.openqa.selenium.logging.LogType;
import org.openqa.selenium.logging.LoggingPreferences;
import org.openqa.selenium.remote.RemoteWebDriver;
import org.testcontainers.containers.ComposeContainer;
import org.testcontainers.selenium.BrowserWebDriverContainer;
import org.testcontainers.utility.DockerImageName;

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
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The administrative interface in a real browser: a Chromium container on the cluster's network loads the page a
 * server container serves from the jar it was built from, under that server's content security policy, and an
 * operator signs in, sees a service the API registers arrive in the list, follows its event arriving on the live
 * watch, and opens its page by its address. The browser's console must hold no error: a script that failed to load,
 * an uncaught exception, a request refused, or anything the content security policy blocked, which jsdom, where the
 * Vitest tests run, neither loads nor enforces (interface contract task list, decision 4).
 *
 * <p>Requires Docker. Excluded from the default build; run with
 * {@code mvn test -Dgroups=docker -Dtest.excludedGroups=}.
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2026-12-12
 * @version 1.0
 */
@Tag("docker")
@Timeout(value = 10, unit = TimeUnit.MINUTES)
class DockerAdminUiBrowserTest {
    /** Where a failing run leaves the page as the browser showed it; below target/, where nothing is committed. */
    private static final Path SCREENSHOTS = Path.of("target", "browser-screenshots");
    /**
     * The Chromium image whose Selenium Grid matches the Selenium client in pom.xml, {@code selenium.version}: the
     * Selenium project's build of {@code standalone-chrome} for amd64 and arm64, which Testcontainers knows only by the
     * older name.
     */
    private static final DockerImageName BROWSER = DockerImageName.parse("selenium/standalone-chromium:4.55.0")
            .asCompatibleSubstituteFor("selenium/standalone-chrome");
    /** The test-only management secret in {@code docker/config/three-node-acl/management-token}. */
    private static final String MANAGEMENT = "3f1c6b2a-8d4e-4f7a-9b2c-5e6d7f8a9b0c";
    /** The interface as the browser reaches it: by its server's name on the cluster's network. */
    private static final String INTERFACE = "http://server1:8080/ui/";
    private static final Duration WAIT = Duration.ofSeconds(30);
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    @Test
    void anOperatorSignsInSeesAServiceArriveFollowsItsEventAndOpensItsPageWithoutABrowserError() throws Exception {
        ComposeContainer cluster = SharedDockerClusterFixture.startIsolatedThreeNodeAclCluster();
        BrowserWebDriverContainer browser = null;
        RemoteWebDriver driver = null;
        List<LogEntry> console = new ArrayList<>();
        try {
            List<String> servers = SharedDockerClusterFixture.getNodeEndpoints(cluster, 3);
            await().atMost(Duration.ofSeconds(60)).until(() -> servers.stream().anyMatch(server ->
                    status(send(server, "GET", "/v1/acl/token/self", null)) == 200));
            browser = new BrowserWebDriverContainer(BROWSER)
                    .withNetworkMode(SharedDockerClusterFixture.networkOf(cluster));
            browser.start();
            driver = new RemoteWebDriver(browser.getSeleniumAddress(), options());
            RemoteWebDriver page = driver;

            page.get(INTERFACE);
            page.findElement(By.cssSelector("input[aria-label='Token secret']")).sendKeys(MANAGEMENT);
            page.findElement(By.xpath("//button[@type='submit']")).click();
            shown(page, "//h2[normalize-space()='Services']");
            console.addAll(page.manage().logs().get(LogType.BROWSER).getAll());

            String first = "browser-" + UUID.randomUUID().toString().substring(0, 8);
            register(servers, first);
            shown(page, "//a[normalize-space()='" + first + "']");

            page.findElement(By.xpath("//nav[@aria-label='Primary']//a[normalize-space()='Events']")).click();
            shown(page, "//*[starts-with(normalize-space(), 'Following from cursor')]");
            String second = "browser-" + UUID.randomUUID().toString().substring(0, 8);
            register(servers, second);
            shown(page, "//td[contains(., 'serviceName=" + second + "')]");
            console.addAll(page.manage().logs().get(LogType.BROWSER).getAll());

            page.get(INTERFACE + "services/" + first);
            shown(page, "//h2[normalize-space()='Service: " + first + "']");
            console.addAll(page.manage().logs().get(LogType.BROWSER).getAll());

            assertEquals(List.of(), console.stream().filter(entry -> entry.getLevel().intValue() >= Level.WARNING
                    .intValue()).map(LogEntry::toString).toList(), "the browser's console warned or failed");
        } catch (Throwable failure) {
            if (driver != null) {
                Files.createDirectories(SCREENSHOTS);
                Path shot = SCREENSHOTS.resolve("anOperatorSignsIn.png");
                Files.write(shot, driver.getScreenshotAs(OutputType.BYTES));
                failure.addSuppressed(new AssertionError("the page as the browser showed it: "
                        + shot.toAbsolutePath()));
            }
            throw failure;
        } finally {
            if (driver != null) driver.quit();
            if (browser != null) {
                DockerLogCaptureHelper.capture(browser.getContainerId(), "browser", browser.getLogs());
                browser.stop();
            }
            SharedDockerClusterFixture.stopAndCapture(cluster);
        }
    }

    /** Chromium, keeping every console message the page writes for the test to read. */
    private static ChromeOptions options() {
        LoggingPreferences logging = new LoggingPreferences();
        logging.enable(LogType.BROWSER, Level.ALL);
        ChromeOptions options = new ChromeOptions();
        options.setCapability(ChromeOptions.LOGGING_PREFS, logging);
        return options;
    }

    /** Waits until the page shows an element `xpath` finds. */
    private static void shown(RemoteWebDriver page, String xpath) {
        await().atMost(WAIT).pollInterval(Duration.ofMillis(250))
                .until(() -> !page.findElements(By.xpath(xpath)).isEmpty());
    }

    /** Registers one instance of `name` through whichever server answers, as a client registers its services. */
    private static void register(List<String> servers, String name) {
        String body = """
                {"node":{"address":"10.0.0.9"},"service":{"serviceId":"%s-1","serviceName":"%s","address":"10.0.0.9",
                 "port":8081,"tags":[],"metadata":{},"enabled":false}}""".formatted(name, name);
        await().atMost(WAIT).until(() -> servers.stream().anyMatch(server ->
                status(send(server, "PUT", "/v1/catalog/register", body)) == 200));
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
