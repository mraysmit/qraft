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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import dev.mars.qraft.client.acl.ClientAclSettings;
import dev.mars.qraft.client.health.HealthCheckDefinition;
import dev.mars.qraft.common.ServiceDefinition;
import dev.mars.qraft.common.config.JsonSettings;

import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import dev.mars.qraft.common.tls.TlsSettings;
import java.util.Set;

import static dev.mars.qraft.client.config.DefinitionJson.optionalText;
import static dev.mars.qraft.client.config.DefinitionJson.requiredText;
import static dev.mars.qraft.client.config.DefinitionJson.stringList;
import static dev.mars.qraft.client.config.DefinitionJson.stringMap;
import static dev.mars.qraft.common.config.JsonSettings.optionalBoolean;
import static dev.mars.qraft.common.config.JsonSettings.optionalInt;
import static dev.mars.qraft.common.config.JsonSettings.optionalLong;
import static dev.mars.qraft.common.config.JsonSettings.optionalObject;
import static dev.mars.qraft.common.config.JsonSettings.rejectUnknown;
import static dev.mars.qraft.common.config.JsonSettings.requiredInt;
import static dev.mars.qraft.common.config.JsonSettings.requiredObject;

/**
 * Immutable, file-backed configuration for a Qraft discovery client.
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2026-03-15
 * @version 1.0
 */
public final class ClientConfiguration {

    private final String nodeName;
    private final Path dataDirectory;
    private final String address;
    private final int clientPort;
    private final InetAddress bindAddress;
    private final String region;
    private final String datacenter;
    private final List<URI> serverUrls;
    private final long heartbeatInterval;
    private final long shutdownTimeoutMs;
    private final int requestTimeoutMs;
    private final long registrationRetryMinMs;
    private final long registrationRetryMaxMs;
    private final long contactFreshnessMs;
    private final String tenant;
    private final String namespace;
    private final List<ServiceDefinition> services;
    private final List<HealthCheckDefinition> healthChecks;
    private final String loggingDirectory;
    private final ClientAclSettings acl;
    private final Map<String, Path> serviceTokenFiles;
    private final TlsSettings tls;
    private final dev.mars.qraft.common.dns.DnsSettings dns;

    private ClientConfiguration(Builder builder) {
        dns = builder.dns;
        acl = builder.acl;
        serviceTokenFiles = Map.copyOf(builder.serviceTokenFiles);
        tls = builder.tls;
        nodeName = builder.nodeName.trim();
        dataDirectory = builder.dataDirectory;
        address = builder.address.trim();
        clientPort = builder.clientPort;
        bindAddress = builder.bindAddress;
        region = builder.region.trim();
        datacenter = builder.datacenter.trim();
        serverUrls = List.copyOf(builder.serverUrls);
        heartbeatInterval = builder.heartbeatInterval;
        shutdownTimeoutMs = builder.shutdownTimeoutMs;
        requestTimeoutMs = builder.requestTimeoutMs;
        registrationRetryMinMs = builder.registrationRetryMinMs;
        registrationRetryMaxMs = builder.registrationRetryMaxMs;
        contactFreshnessMs = builder.contactFreshnessMs;
        tenant = builder.tenant.trim();
        namespace = builder.namespace.trim();
        healthChecks = List.copyOf(builder.healthChecks);
        // The configured checks are the single source of each service's declared check identifiers.
        services = builder.services.stream()
                .map(service -> service.withCheckIds(healthChecks.stream()
                        .filter(check -> check.serviceId().equals(service.id()))
                        .map(HealthCheckDefinition::checkId).toList()))
                .toList();
        loggingDirectory = builder.loggingDirectory.trim();
    }

    public static ClientConfiguration fromFile(Path path) {
        if (path == null) throw new IllegalArgumentException("configuration path is required");
        try {
            return fromJson(Files.readString(path));
        } catch (IOException error) {
            throw new IllegalArgumentException("Could not read client configuration " + path, error);
        }
    }

    /** Parses an injected document without consulting process-global configuration. */
    public static ClientConfiguration fromJson(String document) {
        JsonNode root = JsonSettings.readDocument(document, "Client");
        rejectUnknown(root, "root", "version", "client", "servers", "catalog", "logging");
        JsonSettings.requireFormatVersion(root);

        JsonNode client = requiredObject(root, "", "client");
        JsonNode servers = requiredObject(root, "", "servers");
        JsonNode catalog = optionalObject(root, "", "catalog");
        JsonNode logging = optionalObject(root, "", "logging");
        rejectUnknown(client, "client", "nodeName", "dataDirectory", "address", "bindAddress", "httpPort",
                "heartbeatIntervalMs", "shutdownTimeoutMs", "datacenter", "region", "acl", "tls", "dns");
        rejectUnknown(servers, "servers", "urls", "requestTimeoutMs");
        rejectUnknown(catalog, "catalog", "tenant", "namespace", "registrationRetryMinMs",
                "registrationRetryMaxMs", "contactFreshnessMs", "services");
        rejectUnknown(logging, "logging", "directory");
        List<HealthCheckDefinition> healthChecks = new ArrayList<>();
        Map<String, Path> serviceTokenFiles = new java.util.LinkedHashMap<>();
        List<ServiceDefinition> services = parseServices(catalog.get("services"), healthChecks, serviceTokenFiles);
        InetAddress bind = bindAddress(client.get("bindAddress"));
        // A client reads under its default token, so it takes no token file (DNS discovery list, decision 3).
        java.util.Optional<dev.mars.qraft.common.dns.DnsSettings> dns = dev.mars.qraft.common.dns.DnsSettings.parse(
                client.get("dns"), "client.dns", bind.getHostAddress(), false);
        return builder()
                .dns(dns.orElse(null))
                .acl(ClientAclSettings.parse(client.get("acl")))
                .tls(TlsSettings.parse(client.get("tls"), "client.tls").orElse(null))
                .serviceTokenFiles(serviceTokenFiles)
                .nodeName(setting(client, "client", "nodeName", null))
                .dataDirectory(dataDirectory(requiredSetting(client, "client", "dataDirectory")))
                .address(client.has("address") ? setting(client, "client", "address", null) : localAddress())
                .clientPort(optionalInt(client, "client", "httpPort", 8080))
                .bindAddress(bind)
                .heartbeatInterval(optionalLong(client, "client", "heartbeatIntervalMs", 30_000))
                .shutdownTimeoutMs(optionalLong(client, "client", "shutdownTimeoutMs", 30_000))
                .datacenter(setting(client, "client", "datacenter", "default"))
                .region(setting(client, "client", "region", "default"))
                .serverUrls(parseServerUrls(servers.get("urls")))
                .requestTimeoutMs(optionalInt(servers, "servers", "requestTimeoutMs", 5_000))
                .tenant(setting(catalog, "catalog", "tenant", "default"))
                .namespace(setting(catalog, "catalog", "namespace", "default"))
                .registrationRetryMinMs(optionalLong(catalog, "catalog", "registrationRetryMinMs", 250))
                .registrationRetryMaxMs(optionalLong(catalog, "catalog", "registrationRetryMaxMs", 30_000))
                .contactFreshnessMs(optionalLong(catalog, "catalog", "contactFreshnessMs", 90_000))
                .services(services)
                .healthChecks(healthChecks)
                .loggingDirectory(setting(logging, "logging", "directory", "./logs"))
                .build();
    }

    private static List<URI> parseServerUrls(JsonNode urls) {
        if (urls == null || !urls.isArray() || urls.isEmpty()) {
            throw new IllegalArgumentException("servers.urls must be a non-empty array");
        }
        Set<URI> unique = new LinkedHashSet<>();
        for (JsonNode value : urls) {
            if (!value.isTextual() || value.textValue().isBlank()) {
                throw new IllegalArgumentException("servers.urls entries must be non-blank strings");
            }
            try {
                URI uri = new URI(value.textValue().trim());
                unique.add(normalizeServerUrl(uri, value.textValue()));
            } catch (URISyntaxException error) {
                throw new IllegalArgumentException("Malformed server URL: " + value.textValue(), error);
            }
        }
        return List.copyOf(unique);
    }

    private static URI normalizeServerUrl(URI uri, String source) {
        if (!("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))
                || uri.getHost() == null) {
            throw new IllegalArgumentException("Server URL must use HTTP or HTTPS: " + source);
        }
        String path = uri.getRawPath();
        if ((path != null && !path.isEmpty() && !"/".equals(path))
                || uri.getRawQuery() != null || uri.getRawFragment() != null) {
            throw new IllegalArgumentException(
                    "Server URL must be an origin without a path, query, or fragment: " + source);
        }
        if (uri.getRawUserInfo() != null) {
            throw new IllegalArgumentException("Server URL must not contain user information: " + source);
        }
        try {
            return new URI(uri.getScheme().toLowerCase(Locale.ROOT), null,
                    uri.getHost().toLowerCase(Locale.ROOT), uri.getPort(), null, null, null);
        } catch (URISyntaxException impossible) {
            throw new IllegalArgumentException("Malformed server URL: " + source, impossible);
        }
    }

    private static List<URI> normalizeServerUrls(List<URI> urls) {
        if (urls == null) throw new IllegalArgumentException("servers.urls is required");
        Set<URI> unique = new LinkedHashSet<>();
        for (URI uri : urls) {
            if (uri == null) throw new IllegalArgumentException("servers.urls must not contain null");
            unique.add(normalizeServerUrl(uri, uri.toString()));
        }
        return List.copyOf(unique);
    }

    /**
     * The file's services; their checks go to {@code checks}, and a service's own {@code tokenFile} to {@code tokens}.
     * A service's definition is Consul's, which the local API shares, so a refusal in one is named by its place in
     * the list, such as {@code catalog.services[1]: port must be an integer} (defects before release, item 3).
     */
    private static List<ServiceDefinition> parseServices(JsonNode services, List<HealthCheckDefinition> checks,
                                                         Map<String, Path> tokens) {
        if (services == null) return List.of();
        if (!services.isArray()) throw new IllegalArgumentException("catalog.services must be an array");
        List<ServiceDefinition> definitions = new ArrayList<>();
        Set<String> ids = new LinkedHashSet<>();
        for (int index = 0; index < services.size(); index++) {
            String location = "catalog.services[" + index + "]";
            JsonNode service = services.get(index);
            if (!service.isObject()) throw new IllegalArgumentException(location + " must be an object");
            try {
                rejectUnknown(service, "catalog.services[]", "id", "name", "address", "port",
                        "tags", "metadata", "enabled", "checks", "tokenFile");
                String id = requiredText(service, "id");
                if (!ids.add(id)) throw new IllegalArgumentException("Duplicate catalog service id: " + id);
                String tokenFile = optionalText(service, "tokenFile", null);
                if (tokenFile != null) tokens.put(id, Path.of(tokenFile));
                ServiceDefinition definition = new ServiceDefinition(id, requiredText(service, "name"),
                        requiredText(service, "address"), requiredInt(service, "", "port"),
                        stringList(service.get("tags"), "tags"), stringMap(service.get("metadata")),
                        optionalBoolean(service, "", "enabled", true));
                definitions.add(definition);
                checks.addAll(DefinitionJson.parseChecks(service.get("checks"), definition,
                        "catalog.services[].checks"));
            } catch (IllegalArgumentException invalid) {
                throw new IllegalArgumentException(location + ": " + invalid.getMessage(), invalid);
            }
        }
        return List.copyOf(definitions);
    }

    /**
     * A text setting of the client at {@code location}: absent gives {@code fallback}; anything but a non-blank
     * string, {@code null} included, is refused by its full key (defects before release, items 3 and 4).
     */
    private static String setting(JsonNode parent, String location, String field, String fallback) {
        JsonNode value = parent.get(field);
        if (value == null) return fallback;
        if (!value.isTextual() || value.textValue().isBlank()) {
            throw new IllegalArgumentException(JsonSettings.key(location, field) + " must be a non-blank string");
        }
        return value.textValue().trim();
    }

    private static String requiredSetting(JsonNode parent, String location, String field) {
        String value = setting(parent, location, field, null);
        if (value == null) {
            throw new IllegalArgumentException(JsonSettings.key(location, field) + " must be a non-blank string");
        }
        return value;
    }

    /**
     * The local API's bind address: an IP address, as Consul's {@code client_addr} is, and the loopback address
     * when it is absent. A host name is refused rather than looked up, so the address never depends on DNS.
     */
    private static InetAddress bindAddress(JsonNode value) {
        if (value == null) return InetAddress.getLoopbackAddress();
        if (value.isTextual()) {
            try {
                return InetAddress.ofLiteral(value.textValue().trim());
            } catch (IllegalArgumentException notALiteral) {
                // Reported below with what is expected.
            }
        }
        throw new IllegalArgumentException("client.bindAddress must be an IP address, such as 127.0.0.1 or 0.0.0.0: "
                + value);
    }

    private static Path dataDirectory(String value) {
        try {
            return Path.of(value);
        } catch (InvalidPathException notAPath) {
            throw new IllegalArgumentException("client.dataDirectory is not a path: " + notAPath.getMessage(),
                    notAPath);
        }
    }

    /** The machine's host name, which a client is known by unless {@code client.nodeName} names it. */
    private static String hostName() {
        try {
            return InetAddress.getLocalHost().getHostName();
        } catch (UnknownHostException error) {
            throw new IllegalArgumentException("client.nodeName is not set and the host name cannot be read: "
                    + error.getMessage(), error);
        }
    }

    private static String localAddress() {
        try {
            return InetAddress.getLocalHost().getHostAddress();
        } catch (UnknownHostException error) {
            return "127.0.0.1";
        }
    }

    public static Builder builder() { return new Builder(); }
    public String getNodeName() { return nodeName; }
    public Path getDataDirectory() { return dataDirectory; }
    public String getAddress() { return address; }
    public int getClientPort() { return clientPort; }
    /** The address the local API listens on: the loopback address unless configured, as Consul's {@code client_addr}. */
    public InetAddress getBindAddress() { return bindAddress; }
    /** {@code client.dns}: the DNS interface's settings, or empty when it is off (DNS discovery list). */
    public java.util.Optional<dev.mars.qraft.common.dns.DnsSettings> getDns() { return java.util.Optional.ofNullable(dns); }
    public String getRegion() { return region; }
    public String getDatacenter() { return datacenter; }
    public String getServerUrl() { return serverUrls.getFirst().toString(); }
    public List<URI> getServerUrls() { return serverUrls; }
    public long getHeartbeatInterval() { return heartbeatInterval; }
    public long getShutdownTimeoutMs() { return shutdownTimeoutMs; }
    public int getRequestTimeoutMs() { return requestTimeoutMs; }
    public long getRegistrationRetryMinMs() { return registrationRetryMinMs; }
    public long getRegistrationRetryMaxMs() { return registrationRetryMaxMs; }
    public long getContactFreshnessMs() { return contactFreshnessMs; }
    public String getTenant() { return tenant; }
    public String getNamespace() { return namespace; }
    public List<ServiceDefinition> getServices() { return services; }
    public List<HealthCheckDefinition> getHealthChecks() { return healthChecks; }
    public String getLoggingDirectory() { return loggingDirectory; }
    /** {@code client.acl} (ACL list, proposal 13); disabled when the document has none. */
    public ClientAclSettings getAcl() { return acl; }
    /** The token file a configured service names for itself, by service ID. */
    public Map<String, Path> getServiceTokenFiles() { return serviceTokenFiles; }
    /** {@code client.tls}: the CA and certificate for calling the servers over HTTPS (transport security list). */
    public Optional<TlsSettings> getTls() { return Optional.ofNullable(tls); }

    public static final class Builder {
        private String nodeName;
        private Path dataDirectory;
        private String address = "127.0.0.1";
        private int clientPort = 8080;
        private InetAddress bindAddress = InetAddress.getLoopbackAddress();
        private String region = "default";
        private String datacenter = "default";
        private List<URI> serverUrls = List.of();
        private long heartbeatInterval = 30_000;
        private long shutdownTimeoutMs = 30_000;
        private int requestTimeoutMs = 5_000;
        private long registrationRetryMinMs = 250;
        private long registrationRetryMaxMs = 30_000;
        private long contactFreshnessMs = 90_000;
        private String tenant = "default";
        private String namespace = "default";
        private List<ServiceDefinition> services = List.of();
        private List<HealthCheckDefinition> healthChecks = List.of();
        private String loggingDirectory = "./logs";
        private ClientAclSettings acl = ClientAclSettings.DISABLED;
        private Map<String, Path> serviceTokenFiles = Map.of();
        private TlsSettings tls;
        private dev.mars.qraft.common.dns.DnsSettings dns;

        public Builder tls(TlsSettings value) { tls = value; return this; }
        /** {@code client.dns}; {@code null} leaves DNS off. */
        public Builder dns(dev.mars.qraft.common.dns.DnsSettings value) { dns = value; return this; }
        public Builder acl(ClientAclSettings value) { acl = java.util.Objects.requireNonNull(value, "acl"); return this; }
        public Builder serviceTokenFiles(Map<String, Path> value) { serviceTokenFiles = Map.copyOf(value); return this; }

        /** The node's name; unset, it is the machine's host name. */
        public Builder nodeName(String value) { nodeName = value; return this; }
        public Builder dataDirectory(Path value) { dataDirectory = value; return this; }
        public Builder address(String value) { address = value; return this; }
        public Builder clientPort(int value) { clientPort = value; return this; }
        public Builder bindAddress(InetAddress value) { bindAddress = value; return this; }
        public Builder region(String value) { region = value; return this; }
        public Builder datacenter(String value) { datacenter = value; return this; }
        public Builder serverUrl(String value) {
            return serverUrls(parseServerUrls(JsonNodeFactory.instance.arrayNode().add(value)));
        }
        public Builder serverUrls(List<URI> value) { serverUrls = normalizeServerUrls(value); return this; }
        public Builder heartbeatInterval(long value) { heartbeatInterval = value; return this; }
        public Builder shutdownTimeoutMs(long value) { shutdownTimeoutMs = value; return this; }
        public Builder requestTimeoutMs(int value) { requestTimeoutMs = value; return this; }
        public Builder registrationRetryMinMs(long value) { registrationRetryMinMs = value; return this; }
        public Builder registrationRetryMaxMs(long value) { registrationRetryMaxMs = value; return this; }
        public Builder contactFreshnessMs(long value) { contactFreshnessMs = value; return this; }
        public Builder tenant(String value) { tenant = value; return this; }
        public Builder namespace(String value) { namespace = value; return this; }
        public Builder services(List<ServiceDefinition> value) { services = List.copyOf(value); return this; }
        public Builder healthChecks(List<HealthCheckDefinition> value) { healthChecks = List.copyOf(value); return this; }
        public Builder loggingDirectory(String value) { loggingDirectory = value; return this; }

        private boolean overlapsDns() {
            if (dns == null || clientPort == 0 || dns.port() != clientPort) return false;
            if (bindAddress.isAnyLocalAddress()) return true;
            try {
                InetAddress address = InetAddress.ofLiteral(dns.host());
                return address.isAnyLocalAddress() || address.equals(bindAddress);
            } catch (IllegalArgumentException hostname) {
                // DNS names are resolved only at bind time.
                return false;
            }
        }

        public ClientConfiguration build() {
            if (dataDirectory == null) throw new IllegalArgumentException("client.dataDirectory is required");
            if (nodeName == null) nodeName = hostName();
            requireNonBlank("client.nodeName", nodeName);
            requireNonBlank("client.address", address);
            requireNonBlank("client.region", region);
            requireNonBlank("client.datacenter", datacenter);
            requireNonBlank("catalog.tenant", tenant);
            requireNonBlank("catalog.namespace", namespace);
            requireNonBlank("logging.directory", loggingDirectory);
            if (serverUrls.isEmpty()) throw new IllegalArgumentException("servers.urls is required");
            // Port 0 asks the system for any free port; the client registers the port it actually bound.
            if (clientPort < 0 || clientPort > 65_535) throw new IllegalArgumentException("client.httpPort is invalid");
            if (overlapsDns()) {
                throw new IllegalArgumentException("client.httpPort and client.dns.port share a listening address");
            }
            if (heartbeatInterval < 1) throw new IllegalArgumentException("client.heartbeatIntervalMs must be positive");
            if (shutdownTimeoutMs < 1) throw new IllegalArgumentException("client.shutdownTimeoutMs must be positive");
            if (requestTimeoutMs < 1) throw new IllegalArgumentException("servers.requestTimeoutMs must be positive");
            if (registrationRetryMinMs < 1 || registrationRetryMaxMs < 1) {
                throw new IllegalArgumentException("catalog retry intervals must be positive");
            }
            if (contactFreshnessMs < 1) {
                throw new IllegalArgumentException("catalog.contactFreshnessMs must be positive");
            }
            if (registrationRetryMinMs > registrationRetryMaxMs) {
                throw new IllegalArgumentException("catalog.registrationRetryMinMs must not exceed registrationRetryMaxMs");
            }
            Set<String> ids = new LinkedHashSet<>();
            for (ServiceDefinition service : services) {
                if (!ids.add(service.id())) throw new IllegalArgumentException("Duplicate catalog service id: " + service.id());
            }
            Set<String> checkIds = new LinkedHashSet<>();
            for (HealthCheckDefinition check : healthChecks) {
                if (!ids.contains(check.serviceId())) {
                    throw new IllegalArgumentException("Health check " + check.checkId()
                            + " refers to unknown catalog service " + check.serviceId());
                }
                if (!checkIds.add(check.checkId())) {
                    throw new IllegalArgumentException("Duplicate health check id " + check.checkId()
                            + ": a check ID is unique on a client, as Consul's is per agent");
                }
            }
            return new ClientConfiguration(this);
        }

        private static void requireNonBlank(String field, String value) {
            if (value == null || value.isBlank()) throw new IllegalArgumentException(field + " is required");
        }
    }
}
