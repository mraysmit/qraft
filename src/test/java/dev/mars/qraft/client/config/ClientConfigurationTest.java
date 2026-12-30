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

package dev.mars.qraft.client.config;

import dev.mars.qraft.client.health.HealthCheckDefinition;
import dev.mars.qraft.client.health.HttpCheck;
import dev.mars.qraft.client.health.TcpCheck;
import dev.mars.qraft.client.health.TtlCheck;
import dev.mars.qraft.common.ServiceDefinition;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests {@link ClientConfiguration} building, JSON parsing, defaults, server seed normalization,
 * and validation of services and health checks.
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2026-09-09
 * @version 1.0
 */
class ClientConfigurationTest {
    @ParameterizedTest
    @CsvSource({"127.0.0.1,", "127.0.0.1,127.0.0.1", "0.0.0.0,127.0.0.1", "127.0.0.1,0.0.0.0",
            "::1,0:0:0:0:0:0:0:1", "::,::1"})
    void dnsCannotBindTheSameTcpSocketAsTheLocalApi(String bind, String dnsHost) {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> listeners(bind, 8181, dnsHost, 8181));
        assertTrue(error.getMessage().contains("client.httpPort"), error::getMessage);
        assertTrue(error.getMessage().contains("client.dns.port"), error::getMessage);
    }

    @ParameterizedTest
    @CsvSource({"127.0.0.1,0,127.0.0.1,0", "127.0.0.1,8181,127.0.0.2,8181", "0.0.0.0,8181,127.0.0.1,8182"})
    void distinctOrUnassignedSocketsRemainValid(String bind, int httpPort, String dnsHost, int dnsPort) {
        ClientConfiguration config = listeners(bind, httpPort, dnsHost, dnsPort);
        assertEquals(httpPort, config.getClientPort());
        assertEquals(dnsPort, config.getDns().orElseThrow().port());
    }

    private static ClientConfiguration listeners(String bind, int httpPort, String dnsHost, int dnsPort) {
        String host = dnsHost == null ? "" : "\"host\":\"" + dnsHost + "\",";
        return ClientConfiguration.fromJson("""
                {"version":1,"client":{"nodeName":"client","dataDirectory":"data",
                  "bindAddress":"%s","httpPort":%d,"dns":{%s"port":%d}},
                 "servers":{"urls":["http://server:8080"]}}
                """.formatted(bind, httpPort, host, dnsPort));
    }

    @Test
    void invalidServerLocationsAreRejectedBeforeStartingTheClient() {
        for (String urls : List.of("{}", "[null]", "[\" \"]", "[\"http:/\"]", "[\"http://user@host/\"]")) {
            assertThrows(IllegalArgumentException.class, () -> ClientConfiguration.fromJson(minimalJson(urls, "")),
                    urls);
        }
        assertThrows(IllegalArgumentException.class, () -> ClientConfiguration.builder().serverUrls(null));
        assertThrows(IllegalArgumentException.class, () -> ClientConfiguration.builder()
                .serverUrls(java.util.Collections.singletonList(null)));
        assertThrows(IllegalArgumentException.class, () -> ClientConfiguration.fromJson(
                minimalJson("[\"http://localhost\"]", "\"services\":[1]")));
    }

    @Test
    void invalidIntervalsBlankScopeAndDuplicateIdentitiesCannotStartReconciliation() {
        assertThrows(IllegalArgumentException.class, () -> validClient().heartbeatInterval(0).build());
        assertThrows(IllegalArgumentException.class, () -> validClient().registrationRetryMinMs(0).build());
        assertThrows(IllegalArgumentException.class, () -> validClient().registrationRetryMaxMs(-1).build());
        assertThrows(IllegalArgumentException.class, () -> validClient().tenant(" ").build());
        assertThrows(IllegalArgumentException.class, () -> validClient().namespace(null).build());
        ServiceDefinition web = new ServiceDefinition("web", "web", "localhost", 8080, List.of(), Map.of(), true);
        assertEquals(List.of(web), validClient().services(List.of(web)).build().getServices());
        assertThrows(IllegalArgumentException.class, () -> validClient().services(List.of(web, web)).build());
    }

    private static ClientConfiguration.Builder validClient() {
        return ClientConfiguration.builder().nodeName("worker").dataDirectory(Path.of("data"))
                .address("127.0.0.1").serverUrl("http://localhost:9000");
    }

    @Test
    void buildsDiscoveryConfiguration() {
        ClientConfiguration config = ClientConfiguration.builder()
                .nodeName("client-1").dataDirectory(Path.of("data")).address("127.0.0.1")
                .clientPort(8081).region("eu").datacenter("dc1")
                .serverUrl("http://localhost:9000").heartbeatInterval(1000)
                .requestTimeoutMs(2500).build();

        assertEquals("client-1", config.getNodeName());
        assertEquals(8081, config.getClientPort());
        assertEquals("eu", config.getRegion());
        assertEquals("dc1", config.getDatacenter());
        assertEquals(1000, config.getHeartbeatInterval());
        assertEquals(2500, config.getRequestTimeoutMs());
    }

    @Test
    void rejectsInvalidRequiredValues() {
        assertThrows(IllegalArgumentException.class, () -> ClientConfiguration.builder()
                .serverUrl("http://localhost").build());
        assertThrows(IllegalArgumentException.class, () -> ClientConfiguration.builder()
                .nodeName("client").dataDirectory(Path.of("data")).build());
        assertThrows(IllegalArgumentException.class, () -> ClientConfiguration.builder()
                .nodeName("client").dataDirectory(Path.of("data"))
                .serverUrl("http://localhost").clientPort(-1).build());
        assertThrows(IllegalArgumentException.class, () -> ClientConfiguration.builder()
                .nodeName("client").dataDirectory(Path.of("data"))
                .serverUrl("http://localhost").clientPort(65_536).build());
    }

    @Test
    void portZeroAsksForAnyFreePort() {
        assertEquals(0, ClientConfiguration.builder()
                .nodeName("client").dataDirectory(Path.of("data"))
                .serverUrl("http://localhost").clientPort(0).build().getClientPort());
        assertEquals(0, ClientConfiguration.fromJson("""
                {"version":1,"client":{"nodeName":"a","dataDirectory":"data","httpPort":0},
                 "servers":{"urls":["http://localhost:8080"]},"catalog":{}}
                """).getClientPort());
        assertEquals(65_535, ClientConfiguration.builder()
                .nodeName("client").dataDirectory(Path.of("data"))
                .serverUrl("http://localhost").clientPort(65_535).build().getClientPort());
    }

    @Test
    void parsesACompleteVersionedJsonDocument() {
        ClientConfiguration config = ClientConfiguration.fromJson("""
                {
                  "version": 1,
                  "client": {
                    "nodeName": "node-a", "dataDirectory": "/var/lib/qraft", "address": "10.0.0.4",
                    "httpPort": 8181, "heartbeatIntervalMs": 4000,
                    "shutdownTimeoutMs": 12000,
                    "datacenter": "dc1", "region": "eu-west"
                  },
                  "servers": {
                    "urls": ["http://one:8080", "http://two:8080/", "http://one:8080"],
                    "requestTimeoutMs": 2500
                  },
                  "catalog": {
                    "tenant": "tenant-a", "namespace": "payments",
                    "registrationRetryMinMs": 100, "registrationRetryMaxMs": 10000,
                    "contactFreshnessMs": 15000,
                    "services": [{
                      "id": "web", "name": "web-api", "address": "10.0.0.4", "port": 9000,
                      "tags": ["primary"], "metadata": {"zone": "a"}, "enabled": false
                    }]
                  },
                  "logging": {"directory": "/var/log/qraft"}
                }
                """);

        assertEquals("node-a", config.getNodeName());
        assertEquals(List.of(URI.create("http://one:8080"), URI.create("http://two:8080")),
                config.getServerUrls());
        assertEquals("tenant-a", config.getTenant());
        assertEquals("payments", config.getNamespace());
        assertEquals(100, config.getRegistrationRetryMinMs());
        assertEquals(10_000, config.getRegistrationRetryMaxMs());
        assertEquals(15_000, config.getContactFreshnessMs());
        assertEquals(12_000, config.getShutdownTimeoutMs());
        assertEquals(2_500, config.getRequestTimeoutMs());
        assertEquals("/var/log/qraft", config.getLoggingDirectory());
        assertEquals(new ServiceDefinition("web", "web-api", "10.0.0.4", 9000,
                List.of("primary"), java.util.Map.of("zone", "a"), false), config.getServices().getFirst());
    }

    @Test
    void defaultsCatalogScopeAndAcceptsNoServices() {
        ClientConfiguration config = ClientConfiguration.fromJson(minimalJson(
                "[\"http://localhost:8080\"]", "\"services\": []"));

        assertEquals("default", config.getTenant());
        assertEquals("default", config.getNamespace());
        assertEquals(List.of(), config.getServices());
    }

    @Test
    void aMinimalDocumentTakesEveryDocumentedDefault() {
        ClientConfiguration config = ClientConfiguration.fromJson("""
                {"version":1,"client":{"nodeName":"client-a","dataDirectory":"data"},
                 "servers":{"urls":["http://localhost:8080"]}}
                """);

        assertEquals(8080, config.getClientPort());
        assertEquals(30_000, config.getHeartbeatInterval());
        assertEquals(30_000, config.getShutdownTimeoutMs());
        assertEquals("default", config.getDatacenter());
        assertEquals("default", config.getRegion());
        assertEquals(5_000, config.getRequestTimeoutMs());
        assertEquals("default", config.getTenant());
        assertEquals("default", config.getNamespace());
        assertEquals(250, config.getRegistrationRetryMinMs());
        assertEquals(30_000, config.getRegistrationRetryMaxMs());
        assertEquals(90_000, config.getContactFreshnessMs());
        assertEquals(List.of(), config.getServices());
        assertEquals(List.of(), config.getHealthChecks());
        assertEquals("./logs", config.getLoggingDirectory());
        assertFalse(config.getAddress().isBlank(), "the address defaults to the local host's");
    }

    @Test
    void aDocumentThatIsNotAVersionOneObjectIsRefusedWithTheReason() {
        assertRefused("{", "Client configuration is not valid JSON");
        assertRefused("[]", "Client configuration must be a JSON object");
        assertRefused("\"text\"", "Client configuration must be a JSON object");
        for (int version : new int[] {0, 2}) {
            assertRefused("""
                    {"version":%d,"client":{"nodeName":"client-a","dataDirectory":"data"},
                     "servers":{"urls":["http://localhost:8080"]}}
                    """.formatted(version), "Unsupported configuration version: " + version);
        }
    }

    @Test
    void aFileThatCannotBeReadIsRefusedByName(@TempDir Path directory)
            throws Exception {
        Path missing = directory.resolve("missing.json");
        Path aDirectory = Files.createDirectories(directory.resolve("client.json"));

        for (Path unreadable : List.of(missing, aDirectory)) {
            IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                    () -> ClientConfiguration.fromFile(unreadable), unreadable.toString());
            assertTrue(refused.getMessage().contains("Could not read client configuration " + unreadable),
                    refused.getMessage());
        }
        assertTrue(assertThrows(IllegalArgumentException.class, () -> ClientConfiguration.fromFile(null))
                .getMessage().contains("configuration path is required"));
    }

    @Test
    void anEnvironmentStylePlaceholderIsRefused() {
        for (String document : List.of(
                "{\"version\":1,\"client\":{\"nodeName\":\"${NODE_NAME}\",\"dataDirectory\":\"data\"},"
                        + "\"servers\":{\"urls\":[\"http://a:8080\"]}}",
                "{\"version\":1,\"client\":{\"nodeName\":\"a\",\"dataDirectory\":\"data\"},"
                        + "\"servers\":{\"urls\":[\"http://${SERVER}:8080\"]}}",
                minimalJson("[\"http://localhost:8080\"]", """
                        "services":[{"id":"web","name":"web","address":"${WEB_HOST}","port":8080}]"""),
                minimalJson("[\"http://localhost:8080\"]", """
                        "services":[{"id":"web","name":"web","address":"127.0.0.1","port":8080,
                          "checks":[{"id":"http","type":"http","url":"http://${WEB_HOST}/health"}]}]"""))) {
            IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                    () -> ClientConfiguration.fromJson(document), document);
            assertTrue(refused.getMessage().contains("environment-style placeholder"), refused.getMessage());
        }
    }

    private static void assertRefused(String document, String reason) {
        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                () -> ClientConfiguration.fromJson(document), document);
        assertEquals(reason, refused.getMessage());
    }

    @Test
    void rejectsInvalidServerSeeds() {
        assertThrows(IllegalArgumentException.class,
                () -> ClientConfiguration.fromJson(minimalJson("[]", "")));
        assertThrows(IllegalArgumentException.class,
                () -> ClientConfiguration.fromJson(minimalJson("[\"not a uri\"]", "")));
        assertThrows(IllegalArgumentException.class,
                () -> ClientConfiguration.fromJson(minimalJson("[\"ftp://host/path\"]", "")));
        assertThrows(IllegalArgumentException.class,
                () -> ClientConfiguration.fromJson(minimalJson("[\"http://host/qraft\"]", "")));
        assertThrows(IllegalArgumentException.class,
                () -> ClientConfiguration.fromJson(minimalJson("[\"http://host?zone=a\"]", "")));
        assertThrows(IllegalArgumentException.class,
                () -> ClientConfiguration.fromJson(minimalJson("[\"http://host#seed\"]", "")));
    }

    @Test
    void normalizesRootTrailingSlashesBeforeDeduplicatingServerSeeds() {
        ClientConfiguration config = ClientConfiguration.fromJson(
                minimalJson("[\"http://one:8080/\",\"http://one:8080\"]", ""));

        assertEquals(List.of(URI.create("http://one:8080")), config.getServerUrls());
    }

    @Test
    void rejectsBlankScopeAndBadNumericValues() {
        assertThrows(IllegalArgumentException.class, () -> ClientConfiguration.fromJson(
                minimalJson("[\"http://localhost:8080\"]", "\"tenant\": \" \"")));
        assertThrows(IllegalArgumentException.class, () -> ClientConfiguration.fromJson("""
                {"version":1,"client":{"nodeName":"a","dataDirectory":"data","httpPort":"invalid"},
                 "servers":{"urls":["http://localhost:8080"]},"catalog":{}}
                """));
        assertThrows(IllegalArgumentException.class, () -> ClientConfiguration.fromJson("""
                {"version":1,"client":{"nodeName":"a","dataDirectory":"data","httpPort":70000},
                 "servers":{"urls":["http://localhost:8080"]},"catalog":{}}
                """));
        assertThrows(IllegalArgumentException.class, () -> ClientConfiguration.fromJson("""
                {"version":1,"client":{"nodeName":"a","dataDirectory":"data"},
                 "servers":{"urls":["http://localhost:8080"],"requestTimeoutMs":0},
                 "catalog":{}}
                """));
        assertThrows(IllegalArgumentException.class, () -> ClientConfiguration.fromJson("""
                {"version":1,"client":{"nodeName":"a","dataDirectory":"data"},
                 "servers":{"urls":["http://localhost:8080"]},
                 "catalog":{"registrationRetryMinMs":1000,"registrationRetryMaxMs":100}}
                """));
        assertThrows(IllegalArgumentException.class, () -> ClientConfiguration.fromJson("""
                {"version":1,"client":{"nodeName":"a","dataDirectory":"data"},
                 "servers":{"urls":["http://localhost:8080"]},
                 "catalog":{"contactFreshnessMs":0}}
                """));
        assertThrows(IllegalArgumentException.class, () -> ClientConfiguration.fromJson("""
                {"version":1,"client":{"nodeName":"a","dataDirectory":"data","shutdownTimeoutMs":0},
                 "servers":{"urls":["http://localhost:8080"]},"catalog":{}}
                """));
    }

    @Test
    void rejectsUnknownSettingsAndDuplicateJsonKeys() {
        assertThrows(IllegalArgumentException.class, () -> ClientConfiguration.fromJson("""
                {"version":1,"client":{"nodeName":"a","dataDirectory":"data","unexpected":true},
                 "servers":{"urls":["http://localhost:8080"]}}
                """));
        assertThrows(IllegalArgumentException.class, () -> ClientConfiguration.fromJson("""
                {"version":1,"version":1,"client":{"nodeName":"a","dataDirectory":"data"},
                 "servers":{"urls":["http://localhost:8080"]}}
                """));
        IllegalArgumentException removed = assertThrows(IllegalArgumentException.class,
                () -> ClientConfiguration.fromJson("""
                {"version":1,"client":{"nodeName":"a","dataDirectory":"data","hostname":"host-a"},
                 "servers":{"urls":["http://localhost:8080"]}}
                """));
        assertEquals("Unknown client setting: hostname", removed.getMessage(),
                "a node has no host name, so the setting that named one is gone");
        IllegalArgumentException versionSetting = assertThrows(IllegalArgumentException.class,
                () -> ClientConfiguration.fromJson("""
                {"version":1,"client":{"nodeName":"a","dataDirectory":"data","version":"1.0.0"},
                 "servers":{"urls":["http://localhost:8080"]}}
                """));
        assertEquals("Unknown client setting: version", versionSetting.getMessage(),
                "a client reports the version of its build, so no setting names one");
    }

    @Test
    void readsTheNodeNameAndTheDataDirectory() {
        ClientConfiguration config = ClientConfiguration.fromJson("""
                {"version":1,"client":{"nodeName":"web-01","dataDirectory":"/var/lib/qraft"},
                 "servers":{"urls":["http://localhost:8080"]},"catalog":{}}
                """);

        assertEquals("web-01", config.getNodeName());
        assertEquals(Path.of("/var/lib/qraft"), config.getDataDirectory());
    }

    @Test
    void theLocalApiBindsToTheLoopbackAddressUnlessAnotherIsGiven() {
        ClientConfiguration loopback = ClientConfiguration.fromJson("""
                {"version":1,"client":{"nodeName":"web-01","dataDirectory":"data"},
                 "servers":{"urls":["http://localhost:8080"]},"catalog":{}}
                """);
        ClientConfiguration everywhere = ClientConfiguration.fromJson("""
                {"version":1,"client":{"nodeName":"web-01","dataDirectory":"data","bindAddress":"0.0.0.0"},
                 "servers":{"urls":["http://localhost:8080"]},"catalog":{}}
                """);
        ClientConfiguration ipv6 = ClientConfiguration.fromJson("""
                {"version":1,"client":{"nodeName":"web-01","dataDirectory":"data","bindAddress":"::1"},
                 "servers":{"urls":["http://localhost:8080"]},"catalog":{}}
                """);

        // Consul's client_addr defaults to 127.0.0.1, so its HTTP API is reached only from the host itself.
        assertEquals(java.net.InetAddress.getLoopbackAddress(), loopback.getBindAddress());
        assertTrue(everywhere.getBindAddress().isAnyLocalAddress());
        assertTrue(ipv6.getBindAddress().isLoopbackAddress());
    }

    @Test
    void aBindAddressMustBeAnIpAddressAsConsulsClientAddrIs() {
        for (String value : new String[]{"\"localhost\"", "\"client-example\"", "\"\"", "\"300.1.1.1\"", "8080"}) {
            IllegalArgumentException refused = assertThrows(IllegalArgumentException.class, () ->
                    ClientConfiguration.fromJson("""
                            {"version":1,"client":{"nodeName":"web-01","dataDirectory":"data","bindAddress":%s},
                             "servers":{"urls":["http://localhost:8080"]},"catalog":{}}
                            """.formatted(value)));
            assertTrue(refused.getMessage().contains("client.bindAddress"), value + ": " + refused.getMessage());
        }
    }

    @Test
    void theNodeNameDefaultsToTheHostName() throws Exception {
        String hostName = java.net.InetAddress.getLocalHost().getHostName();

        assertEquals(hostName, ClientConfiguration.fromJson("""
                {"version":1,"client":{"dataDirectory":"data"},
                 "servers":{"urls":["http://localhost:8080"]},"catalog":{}}
                """).getNodeName());
        assertEquals(hostName, ClientConfiguration.builder().dataDirectory(Path.of("data"))
                .serverUrl("http://localhost").build().getNodeName());
    }

    @Test
    void aDataDirectoryIsRequiredAndMustBeAPath() {
        IllegalArgumentException missing = assertThrows(IllegalArgumentException.class,
                () -> ClientConfiguration.fromJson("""
                {"version":1,"client":{"nodeName":"a"},"servers":{"urls":["http://localhost:8080"]}}
                """));
        assertEquals("client.dataDirectory must be a non-blank string", missing.getMessage());
        IllegalArgumentException blank = assertThrows(IllegalArgumentException.class,
                () -> ClientConfiguration.fromJson("""
                {"version":1,"client":{"nodeName":"a","dataDirectory":"  "},
                 "servers":{"urls":["http://localhost:8080"]}}
                """));
        assertEquals("client.dataDirectory must be a non-blank string", blank.getMessage());
        IllegalArgumentException notAPath = assertThrows(IllegalArgumentException.class,
                () -> ClientConfiguration.fromJson("""
                {"version":1,"client":{"nodeName":"a","dataDirectory":"da\\u0000ta"},
                 "servers":{"urls":["http://localhost:8080"]}}
                """));
        assertTrue(notAPath.getMessage().startsWith("client.dataDirectory is not a path: "),
                notAPath.getMessage());
        IllegalArgumentException builder = assertThrows(IllegalArgumentException.class,
                () -> ClientConfiguration.builder().nodeName("a").serverUrl("http://localhost").build());
        assertEquals("client.dataDirectory is required", builder.getMessage());
    }

    @Test
    void theRetiredIdSettingIsRefusedLikeAnyUnknownSetting() {
        IllegalArgumentException retired = assertThrows(IllegalArgumentException.class,
                () -> ClientConfiguration.fromJson("""
                {"version":1,"client":{"id":"a","dataDirectory":"data"},
                 "servers":{"urls":["http://localhost:8080"]}}
                """));

        assertEquals("Unknown client setting: id", retired.getMessage(), "client.id became client.nodeName");
    }

    @Test
    void rejectsDuplicateAndMalformedServiceDefinitions() {
        String duplicate = """
                "services":[
                  {"id":"web","name":"web","address":"localhost","port":8080},
                  {"id":"web","name":"other","address":"localhost","port":8081}
                ]
                """;
        assertThrows(IllegalArgumentException.class,
                () -> ClientConfiguration.fromJson(minimalJson("[\"http://localhost:8080\"]", duplicate)));
        assertThrows(IllegalArgumentException.class, () -> ClientConfiguration.fromJson(
                minimalJson("[\"http://localhost:8080\"]",
                        "\"services\":[{\"id\":\"web\",\"name\":\"web\",\"port\":0}]")));
    }

    @Test
    void producedCollectionsCannotBeMutated() {
        ClientConfiguration config = ClientConfiguration.fromJson(
                minimalJson("[\"http://localhost:8080\"]", ""));
        assertThrows(UnsupportedOperationException.class,
                () -> config.getServerUrls().add(URI.create("http://other")));
        assertThrows(UnsupportedOperationException.class,
                () -> config.getServices().add(null));
        assertFalse(config.getServerUrls().isEmpty());
    }

    @Test
    void parsesHealthChecksNestedUnderServiceDefinitions() {
        ClientConfiguration config = ClientConfiguration.fromJson(minimalJson("[\"http://localhost:8080\"]", """
                "services": [
                  {"id":"web","name":"web","address":"10.0.0.4","port":9000,"checks":[
                    {"id":"http","type":"http","url":"http://127.0.0.1:9000/health",
                     "intervalMs":10000,"timeoutMs":2000,"ttlMs":30000},
                    {"id":"tcp","type":"tcp","intervalMs":5000,"required":false},
                    {"id":"app","type":"ttl","ttlMs":15000}
                  ]},
                  {"id":"db","name":"db","address":"10.0.0.5","port":5432,"checks":[
                    {"id":"db-tcp","type":"tcp","address":"db.local","port":6432,"intervalMs":1000}
                  ]},
                  {"id":"cache","name":"cache","address":"10.0.0.6","port":6379}
                ]
                """));

        assertEquals(List.of(
                new HttpCheck("web", "http", URI.create("http://127.0.0.1:9000/health"),
                        Duration.ofSeconds(10), Duration.ofSeconds(2), Duration.ofSeconds(30), true),
                new TcpCheck("web", "tcp", "10.0.0.4", 9000, Duration.ofSeconds(5),
                        Duration.ofSeconds(2), Duration.ofSeconds(15), false),
                new TtlCheck("web", "app", Duration.ofSeconds(15), true),
                new TcpCheck("db", "db-tcp", "db.local", 6432, Duration.ofSeconds(1),
                        Duration.ofSeconds(1), Duration.ofSeconds(3), true)),
                config.getHealthChecks());
        assertEquals(3, config.getServices().size());
        assertThrows(UnsupportedOperationException.class, () -> config.getHealthChecks().add(null));
    }

    @Test
    void servicesDeclareTheIdentifiersOfTheirConfiguredChecks() {
        ClientConfiguration parsed = ClientConfiguration.fromJson(minimalJson("[\"http://localhost:8080\"]", """
                "services": [
                  {"id":"web","name":"web","address":"localhost","port":8080,"checks":[
                    {"id":"tcp","type":"tcp"},{"id":"app","type":"ttl","ttlMs":1000}]},
                  {"id":"db","name":"db","address":"localhost","port":5432}
                ]
                """));
        assertEquals(List.of("app", "tcp"), parsed.getServices().get(0).checkIds());
        assertEquals(List.of(), parsed.getServices().get(1).checkIds());

        ServiceDefinition web = new ServiceDefinition("web", "web", "localhost", 8080, List.of(), Map.of(), true);
        ClientConfiguration built = ClientConfiguration.builder().nodeName("client").dataDirectory(Path.of("data"))
                .serverUrl("http://localhost")
                .services(List.of(web)).healthChecks(List.of(new TtlCheck("web", "app", Duration.ofSeconds(5), true)))
                .build();
        assertEquals(List.of("app"), built.getServices().getFirst().checkIds(),
                "the configured checks are the single source of a service's declared checks");
    }

    @Test
    void appliesDefaultCheckTimingWhenOnlyTheTypeIsGiven() {
        ClientConfiguration config = ClientConfiguration.fromJson(minimalJson("[\"http://localhost:8080\"]", """
                "services": [{"id":"web","name":"web","address":"localhost","port":8080,"checks":[
                  {"id":"tcp","type":"tcp"},
                  {"id":"http","type":"http","url":"https://localhost:8443/ready"}
                ]}]
                """));

        assertEquals(List.of(
                new TcpCheck("web", "tcp", "localhost", 8080, Duration.ofSeconds(10),
                        Duration.ofSeconds(2), Duration.ofSeconds(30), true),
                new HttpCheck("web", "http", URI.create("https://localhost:8443/ready"),
                        Duration.ofSeconds(10), Duration.ofSeconds(2), Duration.ofSeconds(30), true)),
                config.getHealthChecks());
    }

    @Test
    void parsesAnOptionalPerCheckDeregistrationDelay() {
        ClientConfiguration config = ClientConfiguration.fromJson(minimalJson("[\"http://localhost:8080\"]", """
                "services": [{"id":"web","name":"web","address":"localhost","port":8080,"checks":[
                  {"id":"http","type":"http","url":"http://localhost:8080/health","deregisterAfterMs":60000},
                  {"id":"tcp","type":"tcp","deregisterAfterMs":0},
                  {"id":"app","type":"ttl","ttlMs":15000,"deregisterAfterMs":90000},
                  {"id":"plain","type":"ttl","ttlMs":15000}
                ]}]
                """));

        List<HealthCheckDefinition> checks = config.getHealthChecks();
        assertEquals(Duration.ofSeconds(60), checks.get(0).deregisterAfter());
        assertEquals(Duration.ZERO, checks.get(1).deregisterAfter());
        assertEquals(Duration.ofSeconds(90), checks.get(2).deregisterAfter());
        assertEquals(Duration.ZERO, checks.get(3).deregisterAfter(), "absent means never deregister");
        for (String invalid : List.of("-1", "\"60s\"", "1.5")) {
            String services = """
                    "services":[{"id":"web","name":"web","address":"localhost","port":8080,
                     "checks":[{"id":"c","type":"tcp","deregisterAfterMs":%s}]}]
                    """.formatted(invalid);
            assertThrows(IllegalArgumentException.class,
                    () -> ClientConfiguration.fromJson(minimalJson("[\"http://localhost:8080\"]", services)), invalid);
        }
    }

    @Test
    void parsesAnOptionalTcpSlowConnectionWarningThreshold() {
        ClientConfiguration config = ClientConfiguration.fromJson(minimalJson("[\"http://localhost:8080\"]", """
                "services": [{"id":"db","name":"db","address":"localhost","port":5432,"checks":[
                  {"id":"slow","type":"tcp","intervalMs":1000,"timeoutMs":500,"warnAfterMs":200},
                  {"id":"plain","type":"tcp","intervalMs":1000,"timeoutMs":500}
                ]}]
                """));

        assertEquals(List.of(
                new TcpCheck("db", "slow", "localhost", 5432, Duration.ofSeconds(1), Duration.ofMillis(500),
                        Duration.ofSeconds(3), true, Duration.ZERO, Duration.ofMillis(200)),
                new TcpCheck("db", "plain", "localhost", 5432, Duration.ofSeconds(1), Duration.ofMillis(500),
                        Duration.ofSeconds(3), true)),
                config.getHealthChecks());
    }

    @Test
    void rejectsInvalidHealthCheckDefinitions() {
        List<String> invalidChecks = List.of(
                "{}",
                "[\"tcp\"]",
                "[{\"type\":\"tcp\"}]",
                "[{\"id\":\" \",\"type\":\"tcp\"}]",
                "[{\"id\":\"c\"}]",
                "[{\"id\":\"c\",\"type\":\"script\"}]",
                "[{\"id\":\"c\",\"type\":\"tcp\"},{\"id\":\"c\",\"type\":\"ttl\",\"ttlMs\":1000}]",
                "[{\"id\":\"c\",\"type\":\"tcp\",\"url\":\"http://localhost\"}]",
                "[{\"id\":\"c\",\"type\":\"tcp\",\"port\":0}]",
                "[{\"id\":\"c\",\"type\":\"tcp\",\"address\":\"\"}]",
                "[{\"id\":\"c\",\"type\":\"http\"}]",
                "[{\"id\":\"c\",\"type\":\"http\",\"url\":\"ftp://localhost/health\"}]",
                "[{\"id\":\"c\",\"type\":\"http\",\"url\":\"http:///health\"}]",
                "[{\"id\":\"c\",\"type\":\"http\",\"url\":\"http://user@localhost/health\"}]",
                "[{\"id\":\"c\",\"type\":\"http\",\"url\":\"http://localhost/health\",\"address\":\"x\"}]",
                "[{\"id\":\"c\",\"type\":\"ttl\"}]",
                "[{\"id\":\"c\",\"type\":\"ttl\",\"ttlMs\":1000,\"intervalMs\":500}]",
                "[{\"id\":\"c\",\"type\":\"ttl\",\"ttlMs\":0}]",
                "[{\"id\":\"c\",\"type\":\"tcp\",\"intervalMs\":0}]",
                "[{\"id\":\"c\",\"type\":\"tcp\",\"intervalMs\":1000,\"timeoutMs\":0}]",
                "[{\"id\":\"c\",\"type\":\"tcp\",\"intervalMs\":1000,\"timeoutMs\":1001}]",
                "[{\"id\":\"c\",\"type\":\"tcp\",\"intervalMs\":1000,\"ttlMs\":1000}]",
                "[{\"id\":\"c\",\"type\":\"tcp\",\"intervalMs\":\"1000\"}]",
                "[{\"id\":\"c\",\"type\":\"tcp\",\"required\":\"yes\"}]",
                "[{\"id\":\"c\",\"type\":\"tcp\",\"intervalMs\":1000,\"timeoutMs\":500,\"warnAfterMs\":500}]",
                "[{\"id\":\"c\",\"type\":\"tcp\",\"warnAfterMs\":-1}]",
                "[{\"id\":\"c\",\"type\":\"tcp\",\"warnAfterMs\":\"100\"}]",
                "[{\"id\":\"c\",\"type\":\"http\",\"url\":\"http://localhost/health\",\"warnAfterMs\":100}]",
                "[{\"id\":\"c\",\"type\":\"ttl\",\"ttlMs\":1000,\"warnAfterMs\":100}]");

        for (String checks : invalidChecks) {
            String services = """
                    "services":[{"id":"web","name":"web","address":"localhost","port":8080,"checks":%s}]
                    """.formatted(checks);
            assertThrows(IllegalArgumentException.class,
                    () -> ClientConfiguration.fromJson(minimalJson("[\"http://localhost:8080\"]", services)),
                    checks);
        }
    }

    @Test
    void builderRejectsChecksForUnknownServicesAndDuplicateCheckIdentities() {
        ServiceDefinition web = new ServiceDefinition("web", "web", "localhost", 8080, List.of(), Map.of(), true);
        TtlCheck check = new TtlCheck("web", "app", Duration.ofSeconds(10), true);

        assertEquals(List.of(check), ClientConfiguration.builder().nodeName("client").dataDirectory(Path.of("data"))
                .serverUrl("http://localhost").services(List.of(web))
                .healthChecks(List.of(check)).build().getHealthChecks());
        assertThrows(IllegalArgumentException.class, () -> ClientConfiguration.builder().nodeName("client")
                .dataDirectory(Path.of("data")).serverUrl("http://localhost").services(List.of(web))
                .healthChecks(List.of(new TtlCheck("missing", "app", Duration.ofSeconds(10), true))).build());
        assertThrows(IllegalArgumentException.class, () -> ClientConfiguration.builder().nodeName("client")
                .dataDirectory(Path.of("data")).serverUrl("http://localhost").services(List.of(web))
                .healthChecks(List.of(check, new TtlCheck("web", "app", Duration.ofSeconds(20), true))).build());
    }

    @Test
    void aCheckIdIsUniqueAcrossTheClientsServicesAsConsulsIsPerAgent() {
        ServiceDefinition web = new ServiceDefinition("web", "web", "localhost", 8080, List.of(), Map.of(), true);
        ServiceDefinition db = new ServiceDefinition("db", "db", "localhost", 5432, List.of(), Map.of(), true);

        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class, () ->
                ClientConfiguration.builder().nodeName("client").dataDirectory(Path.of("data"))
                        .serverUrl("http://localhost").services(List.of(web, db))
                        .healthChecks(List.of(new TtlCheck("web", "app", Duration.ofSeconds(10), true),
                                new TtlCheck("db", "app", Duration.ofSeconds(10), true))).build());
        assertTrue(refused.getMessage().contains("app"), refused.getMessage());
    }

    private static String minimalJson(String urls, String catalogFields) {
        String separator = catalogFields.isBlank() ? "" : catalogFields;
        return """
                {"version":1,"client":{"nodeName":"client-a","dataDirectory":"data"},
                 "servers":{"urls":%s},"catalog":{%s}}
                """.formatted(urls, separator);
    }
}
