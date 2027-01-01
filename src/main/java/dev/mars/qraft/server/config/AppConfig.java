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

package dev.mars.qraft.server.config;

import com.fasterxml.jackson.databind.JsonNode;
import dev.mars.qraft.common.acl.AclDefaultPolicy;
import dev.mars.qraft.common.config.JsonSettings;
import dev.mars.qraft.common.tls.TlsSettings;
import dev.mars.qraft.raft.RaftAddress;
import dev.mars.qraft.state.acl.AclSecrets;
import dev.mars.qraft.server.ui.AdminUiConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.StringJoiner;

import static dev.mars.qraft.common.config.JsonSettings.optionalBoolean;
import static dev.mars.qraft.common.config.JsonSettings.optionalInt;
import static dev.mars.qraft.common.config.JsonSettings.optionalLong;
import static dev.mars.qraft.common.config.JsonSettings.optionalObject;
import static dev.mars.qraft.common.config.JsonSettings.rejectUnknown;
import static dev.mars.qraft.common.config.JsonSettings.requiredObject;

/**
 * Immutable server configuration, read from a versioned JSON document and from nothing else. There is no
 * default document and no process-wide instance: whoever starts a server reads its document and passes the
 * configuration on.
 *
 * <p>The settings are held as records that follow the document's own structure.
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2026-03-15
 * @version 2.3
 */
public final class AppConfig {
    /** Loading and parsing configuration must not initialize Logback before its directory is selected. */
    private static final class Logging {
        private static final Logger LOGGER = LoggerFactory.getLogger(AppConfig.class);
    }
    /** An unreachable node is reaped with its services after 72 hours, the reconnect window Consul uses. */
    private static final long DEFAULT_NODE_REAP_AFTER_MS = 72L * 60 * 60 * 1000;
    private static final int MIN_OPERATOR_TOKEN_LENGTH = 16;

    /** The settings whose value is a whole object, answered as one setting rather than one per field. */
    private static final Set<String> SINGLE_SETTINGS = Set.of("server.raft.nodes");

    private final Settings settings;
    /** The keys of the settings the document gave, such as {@code server.http.port}. */
    private final Set<String> configured;
    /** The file the document was read from, or {@code null} when it was given as text. */
    private final Path source;
    private volatile String resolvedNodeId;
    private volatile String managementSecret;

    private AppConfig(Settings settings, Set<String> configured, Path source) {
        this.settings = settings;
        this.configured = Set.copyOf(configured);
        this.source = source;
    }

    /** The {@code server} object of the document, with {@code logging.directory} beside it. */
    private record Settings(String id, Http http, Raft raft, String operatorToken,
                            Telemetry telemetry, Shutdown shutdown, Health health, AdminUiConfig ui,
                            Acl acl, SecurityProfile profile, String loggingDirectory, Tls tls, Audit audit,
                            Optional<dev.mars.qraft.common.dns.DnsSettings> dns) { }

    /** {@code server.audit}: the file's path, empty for none, and when it is rotated. */
    private record Audit(String path, AuditRotation rotation) { }

    /**
     * {@code server.tls}: the material, or {@code null} when the document has none, and each listener's switch
     * (transport security list, decisions 1 to 4).
     */
    private record Tls(TlsSettings material, Listener https, boolean raftEnabled, boolean raftVerifyServerHostname) {
        static final Tls NONE = new Tls(null, Listener.OFF, false, true);
    }

    /** A listener's TLS switch, and whether it requires a client certificate. */
    private record Listener(boolean enabled, boolean verifyIncoming) {
        static final Listener OFF = new Listener(false, true);
    }

    /** {@code server.acl}; {@code defaultPolicy} is {@code null} when the document leaves it out. */
    private record Acl(boolean enabled, AclDefaultPolicy defaultPolicy, String initialManagementTokenFile) { }

    private record Http(String host, int port) { }

    /** {@code nodes} maps each listed member's name to its Raft address, in the document's order. */
    private record Raft(int port, Map<String, String> nodes, long electionTimeoutMs, long heartbeatIntervalMs,
                        Storage storage, Snapshot snapshot, long logHardLimit, Io io, Membership membership) { }

    private record Storage(String type, String path, boolean fsync) { }

    private record Snapshot(boolean enabled, long threshold, long checkIntervalMs) { }

    private record Io(int poolSize, int queueSize) { }

    private record Membership(long promotionStabilizationMs, long promotionMaxTrailingEntries, Cleanup cleanup) { }

    private record Cleanup(boolean enabled, long failureTimeoutMs, long intervalMs, int minVoters) { }

    private record Telemetry(boolean enabled, String otlpEndpoint, String prometheusHost, int prometheusPort,
                             String serviceName) { }

    private record Shutdown(long drainTimeoutMs, long timeoutMs) { }

    private record Health(long expiryIntervalMs, long nodeTtlMs, long nodeReapAfterMs) { }

    public static AppConfig fromFile(Path path) {
        if (path == null) throw new IllegalArgumentException("configuration path is required");
        String document;
        try {
            document = Files.readString(path);
        } catch (IOException error) {
            throw new IllegalArgumentException("Could not read server configuration " + path, error);
        }
        return parse(document, path);
    }

    public static AppConfig fromJson(String document) {
        return parse(document, null);
    }

    private static AppConfig parse(String document, Path source) {
        JsonNode root = JsonSettings.readDocument(document, "Server");
        rejectUnknown(root, "root", "version", "server", "logging");
        JsonSettings.requireFormatVersion(root);

        JsonNode server = requiredObject(root, "", "server");
        JsonNode http = optionalObject(server, "server", "http");
        JsonNode raft = optionalObject(server, "server", "raft");
        JsonNode storage = optionalObject(raft, "server.raft", "storage");
        JsonNode snapshot = optionalObject(raft, "server.raft", "snapshot");
        JsonNode io = optionalObject(raft, "server.raft", "io");
        JsonNode telemetry = optionalObject(server, "server", "telemetry");
        JsonNode shutdown = optionalObject(server, "server", "shutdown");
        JsonNode health = optionalObject(server, "server", "health");
        JsonNode ui = optionalObject(server, "server", "ui");
        JsonNode operator = optionalObject(server, "server", "operator");
        JsonNode acl = optionalObject(server, "server", "acl");
        JsonNode security = optionalObject(server, "server", "security");
        JsonNode logging = optionalObject(root, "", "logging");
        rejectUnknown(server, "server", "id", "http",
                "raft", "telemetry", "shutdown", "health", "ui", "operator", "acl", "security", "tls", "audit", "dns");
        JsonNode audit = optionalObject(server, "server", "audit");
        rejectUnknown(audit, "server.audit", "path", "rotateBytes", "maxFiles");
        // Consul's audit file sink example: 24 MiB a file and 15 files kept (open-items task list, decision 4).
        AuditRotation auditRotation = new AuditRotation(optionalLong(audit, "server.audit", "rotateBytes", 25_165_824),
                optionalInt(audit, "server.audit", "maxFiles", 15));
        if (auditRotation.rotateBytes() <= 0) {
            throw new IllegalArgumentException("server.audit.rotateBytes must be positive");
        }
        if (auditRotation.maxFiles() < 0) {
            throw new IllegalArgumentException("server.audit.maxFiles must be zero or more");
        }
        rejectUnknown(http, "server.http", "host", "port");
        rejectUnknown(raft, "server.raft", "port", "nodes", "electionTimeoutMs",
                "heartbeatIntervalMs", "storage", "snapshot", "logHardLimit", "io", "membership");
        rejectUnknown(storage, "server.raft.storage", "type", "path", "fsync");
        rejectUnknown(snapshot, "server.raft.snapshot", "enabled", "threshold", "checkIntervalMs");
        rejectUnknown(io, "server.raft.io", "poolSize", "queueSize");
        rejectUnknown(telemetry, "server.telemetry", "enabled", "otlpEndpoint",
                "prometheusHost", "prometheusPort", "serviceName");
        rejectUnknown(shutdown, "server.shutdown", "drainTimeoutMs", "timeoutMs");
        rejectUnknown(health, "server.health", "expiryIntervalMs", "nodeTtlMs", "nodeReapAfterMs");
        rejectUnknown(ui, "server.ui", "enabled", "path", "devAssetsDirectory");
        rejectUnknown(operator, "server.operator", "token");
        rejectUnknown(acl, "server.acl", "enabled", "defaultPolicy", "initialManagementTokenFile");
        rejectUnknown(security, "server.security", "profile");
        rejectUnknown(logging, "logging", "directory");

        // The settings are read in one fixed order, so that a document with several faults always reports
        // the same one first.
        String id = optionalText(server, "server", "id", "");
        Http httpSettings = new Http(optionalText(http, "server.http", "host", "0.0.0.0"),
                optionalInt(http, "server.http", "port", 8080));
        int raftPort = optionalInt(raft, "server.raft", "port", 9080);
        Map<String, String> nodes = parseNodes(raft.get("nodes"));
        long electionTimeoutMs = optionalLong(raft, "server.raft", "electionTimeoutMs", 5000);
        long heartbeatIntervalMs = optionalLong(raft, "server.raft", "heartbeatIntervalMs", 1000);
        Membership membershipSettings = parseMembership(raft, electionTimeoutMs, heartbeatIntervalMs);
        Storage storageSettings = new Storage(optionalText(storage, "server.raft.storage", "type", "raftlog"),
                optionalText(storage, "server.raft.storage", "path", ""),
                optionalBoolean(storage, "server.raft.storage", "fsync", true));
        Snapshot snapshotSettings = new Snapshot(optionalBoolean(snapshot, "server.raft.snapshot", "enabled", true),
                optionalLong(snapshot, "server.raft.snapshot", "threshold", 10_000),
                optionalLong(snapshot, "server.raft.snapshot", "checkIntervalMs", 60_000));
        long logHardLimit = optionalLong(raft, "server.raft", "logHardLimit", 100_000);
        String operatorToken = optionalText(operator, "server.operator", "token", "");
        Io ioSettings = new Io(optionalInt(io, "server.raft.io", "poolSize", 10),
                optionalInt(io, "server.raft.io", "queueSize", 1000));
        Telemetry telemetrySettings = new Telemetry(optionalBoolean(telemetry, "server.telemetry", "enabled", true),
                optionalText(telemetry, "server.telemetry", "otlpEndpoint", "http://localhost:4317"),
                optionalText(telemetry, "server.telemetry", "prometheusHost", "127.0.0.1"),
                optionalInt(telemetry, "server.telemetry", "prometheusPort", 9464),
                optionalText(telemetry, "server.telemetry", "serviceName", "qraft-server"));
        Shutdown shutdownSettings = new Shutdown(optionalLong(shutdown, "server.shutdown", "drainTimeoutMs", 5000),
                optionalLong(shutdown, "server.shutdown", "timeoutMs", 30_000));
        long expiryIntervalMs = optionalLong(health, "server.health", "expiryIntervalMs", 1_000);
        if (expiryIntervalMs < 1) throw new IllegalArgumentException("server.health.expiryIntervalMs must be positive");
        long nodeTtlMs = optionalLong(health, "server.health", "nodeTtlMs", 90_000);
        if (nodeTtlMs < 1) throw new IllegalArgumentException("server.health.nodeTtlMs must be positive");
        long nodeReapAfterMs = optionalLong(health, "server.health", "nodeReapAfterMs", DEFAULT_NODE_REAP_AFTER_MS);
        if (nodeReapAfterMs < 0) throw new IllegalArgumentException("server.health.nodeReapAfterMs must not be negative");
        AdminUiConfig adminUi = parseAdminUi(ui);
        Acl aclSettings = new Acl(optionalBoolean(acl, "server.acl", "enabled", false), defaultPolicy(acl),
                optionalText(acl, "server.acl", "initialManagementTokenFile", ""));
        SecurityProfile profile = securityProfile(security);
        Tls tlsSettings = parseTls(server.get("tls"));
        String loggingDirectory = optionalText(logging, "logging", "directory", "./logs");
        Optional<dev.mars.qraft.common.dns.DnsSettings> dns = dev.mars.qraft.common.dns.DnsSettings.parse(
                server.get("dns"), "server.dns", httpSettings.host(), true);

        Set<String> configured = new HashSet<>();
        collectKeys(server, "server", configured);
        collectKeys(logging, "logging", configured);
        return new AppConfig(new Settings(id, httpSettings,
                new Raft(raftPort, nodes, electionTimeoutMs, heartbeatIntervalMs, storageSettings, snapshotSettings,
                        logHardLimit, ioSettings, membershipSettings),
                operatorToken, telemetrySettings, shutdownSettings,
                new Health(expiryIntervalMs, nodeTtlMs, nodeReapAfterMs), adminUi, aclSettings, profile,
                loggingDirectory, tlsSettings,
                new Audit(optionalText(audit, "server.audit", "path", ""), auditRotation), dns), configured, source);
    }

    /** Adds to {@code keys} the key of each setting {@code node}, at {@code key}, holds. */
    private static void collectKeys(JsonNode node, String key, Set<String> keys) {
        if (node == null || node.isNull() || node.isMissingNode()) return;
        if (node.isObject() && !SINGLE_SETTINGS.contains(key)) {
            node.fieldNames().forEachRemaining(name -> collectKeys(node.get(name), key + "." + name, keys));
        } else {
            keys.add(key);
        }
    }

    /**
     * Every setting in force, in the document's order, with whether the document gave it (UI-4 list, decision 3). A
     * secret is never answered: the operator token is withheld, and the telemetry endpoint is given without its user
     * information or query. A file's path is given, never what the file holds.
     */
    public EffectiveConfiguration effective() {
        List<EffectiveSetting> list = new ArrayList<>();
        java.util.function.BiConsumer<String, Object> add = (key, value) ->
                list.add(new EffectiveSetting(key, value, configured.contains(key), false));
        add.accept("server.id", getNodeId());
        add.accept("server.http.host", getHttpHost());
        add.accept("server.http.port", getHttpPort());
        add.accept("server.raft.port", getRaftPort());
        add.accept("server.raft.nodes", new LinkedHashMap<>(getClusterMembers()));
        add.accept("server.raft.electionTimeoutMs", getElectionTimeoutMs());
        add.accept("server.raft.heartbeatIntervalMs", getHeartbeatIntervalMs());
        add.accept("server.raft.logHardLimit", getLogHardLimit());
        add.accept("server.raft.storage.type", getRaftStorageType());
        add.accept("server.raft.storage.path", getRaftStoragePath());
        add.accept("server.raft.storage.fsync", getRaftStorageFsync());
        add.accept("server.raft.snapshot.enabled", isSnapshotEnabled());
        add.accept("server.raft.snapshot.threshold", getSnapshotThreshold());
        add.accept("server.raft.snapshot.checkIntervalMs", getSnapshotCheckIntervalMs());
        add.accept("server.raft.io.poolSize", getRaftIoPoolSize());
        add.accept("server.raft.io.queueSize", getRaftIoQueueSize());
        add.accept("server.raft.membership.promotionStabilizationMs", getPromotionStabilizationMs());
        add.accept("server.raft.membership.promotionMaxTrailingEntries", getPromotionMaxTrailingEntries());
        add.accept("server.raft.membership.cleanup.enabled", isRaftCleanupEnabled());
        add.accept("server.raft.membership.cleanup.failureTimeoutMs", getRaftCleanupFailureTimeoutMs());
        add.accept("server.raft.membership.cleanup.intervalMs", getRaftCleanupIntervalMs());
        add.accept("server.raft.membership.cleanup.minVoters", getRaftCleanupMinVoters());
        add.accept("server.telemetry.enabled", isTelemetryEnabled());
        String endpoint = getRedactedOtlpEndpoint();
        list.add(new EffectiveSetting("server.telemetry.otlpEndpoint", endpoint,
                configured.contains("server.telemetry.otlpEndpoint"), !endpoint.equals(getOtlpEndpoint())));
        add.accept("server.telemetry.prometheusHost", getPrometheusHost());
        add.accept("server.telemetry.prometheusPort", getPrometheusPort());
        add.accept("server.telemetry.serviceName", getServiceName());
        add.accept("server.shutdown.drainTimeoutMs", getShutdownDrainTimeoutMs());
        add.accept("server.shutdown.timeoutMs", getShutdownTimeoutMs());
        add.accept("server.health.expiryIntervalMs", getHealthExpiryIntervalMs());
        add.accept("server.health.nodeTtlMs", getNodeTtlMs());
        add.accept("server.health.nodeReapAfterMs", getNodeReapAfterMs());
        add.accept("server.ui.enabled", getAdminUi().enabled());
        add.accept("server.ui.path", getAdminUi().path());
        add.accept("server.ui.devAssetsDirectory", getAdminUi().devAssetsDirectory().map(Path::toString).orElse(null));
        boolean token = !settings.operatorToken().isBlank();
        list.add(new EffectiveSetting("server.operator.token", token ? null : "",
                configured.contains("server.operator.token"), token));
        add.accept("server.acl.enabled", isAclEnabled());
        add.accept("server.acl.defaultPolicy",
                getAclDefaultPolicy().map(policy -> policy.name().toLowerCase(Locale.ROOT)).orElse(null));
        String managementFile = settings.acl().initialManagementTokenFile();
        add.accept("server.acl.initialManagementTokenFile", managementFile.isBlank() ? null : managementFile);
        add.accept("server.security.profile", getSecurityProfile().name().toLowerCase(Locale.ROOT));
        TlsSettings material = settings.tls().material();
        add.accept("server.tls.caFile", material == null ? null : material.caFile().toString());
        add.accept("server.tls.certFile", material == null ? null
                : material.certFile().map(Path::toString).orElse(null));
        add.accept("server.tls.keyFile", material == null ? null
                : material.keyFile().map(Path::toString).orElse(null));
        add.accept("server.tls.minVersion", material == null ? null
                : material.protocols().contains("TLSv1.2") ? "TLSv1.2" : "TLSv1.3");
        add.accept("server.tls.https.enabled", isHttpsEnabled());
        add.accept("server.tls.https.verifyIncoming", isHttpsVerifyIncoming());
        add.accept("server.tls.raft.enabled", isRaftTlsEnabled());
        add.accept("server.tls.raft.verifyServerHostname", isRaftVerifyServerHostname());
        add.accept("server.audit.path", getAuditPath().map(Path::toString).orElse(null));
        add.accept("server.audit.rotateBytes", getAuditRotation().rotateBytes());
        add.accept("server.audit.maxFiles", getAuditRotation().maxFiles());
        if (settings.dns().isEmpty()) {
            add.accept("server.dns", null);
        } else {
            dev.mars.qraft.common.dns.DnsSettings dns = settings.dns().get();
            add.accept("server.dns.host", dns.host());
            add.accept("server.dns.port", dns.port());
            add.accept("server.dns.domain", dns.domain());
            add.accept("server.dns.ttlSeconds", dns.ttlSeconds());
            add.accept("server.dns.onlyPassing", dns.onlyPassing());
            add.accept("server.dns.tokenFile", dns.tokenFile().map(Path::toString).orElse(null));
        }
        add.accept("logging.directory", getLoggingDirectory());
        return new EffectiveConfiguration(Optional.ofNullable(source), list);
    }

    private static Tls parseTls(JsonNode tls) {
        Optional<TlsSettings> material = TlsSettings.parse(tls, "server.tls", "https", "raft");
        if (material.isEmpty()) return Tls.NONE;
        JsonNode https = optionalObject(tls, "server.tls", "https");
        JsonNode raft = optionalObject(tls, "server.tls", "raft");
        rejectUnknown(https, "server.tls.https", "enabled", "verifyIncoming");
        rejectUnknown(raft, "server.tls.raft", "enabled", "verifyServerHostname");
        Listener httpsListener = new Listener(optionalBoolean(https, "server.tls.https", "enabled", false),
                optionalBoolean(https, "server.tls.https", "verifyIncoming", true));
        boolean raftEnabled = optionalBoolean(raft, "server.tls.raft", "enabled", false);
        boolean[] enabled = {httpsListener.enabled(), raftEnabled};
        String[] names = {"https", "raft"};
        for (int index = 0; index < names.length; index++) {
            if (enabled[index] && material.get().certFile().isEmpty()) {
                throw new IllegalArgumentException("server.tls.certFile and server.tls.keyFile are required for "
                        + "server.tls." + names[index]);
            }
        }
        return new Tls(material.get(), httpsListener, raftEnabled,
                optionalBoolean(raft, "server.tls.raft", "verifyServerHostname", true));
    }

    public synchronized String getNodeId() {
        if (resolvedNodeId != null) return resolvedNodeId;
        String nodeId = settings.id();
        if (nodeId.isBlank()) {
            if (isMultiNodeCluster()) {
                throw new IllegalStateException("server.id is required for a multi-node cluster");
            }
            nodeId = deriveNodeIdFromHostname();
            Logging.LOGGER.warn("Using hostname '{}' as node ID. Set server.id explicitly for production.", nodeId);
        }
        resolvedNodeId = nodeId;
        return nodeId;
    }

    private boolean isMultiNodeCluster() {
        return settings.raft().nodes().size() > 1;
    }

    private String deriveNodeIdFromHostname() {
        try {
            return InetAddress.getLocalHost().getHostName();
        } catch (UnknownHostException error) {
            return "node-" + ProcessHandle.current().pid();
        }
    }

    public int getHttpPort() { return settings.http().port(); }
    public String getHttpHost() { return settings.http().host(); }
    /** {@code server.dns}: the DNS interface's settings, or empty when it is off (DNS discovery list). */
    public Optional<dev.mars.qraft.common.dns.DnsSettings> getDns() { return settings.dns(); }
    public int getRaftPort() { return settings.raft().port(); }
    public long getElectionTimeoutMs() { return settings.raft().electionTimeoutMs(); }
    public long getHeartbeatIntervalMs() { return settings.raft().heartbeatIntervalMs(); }

    /** Configured continuous health period before a non-voter may be promoted, in milliseconds. */
    public long getPromotionStabilizationMs() { return settings.raft().membership().promotionStabilizationMs(); }
    /** Configured maximum log lag of a non-voter eligible for promotion, in entries. */
    public long getPromotionMaxTrailingEntries() { return settings.raft().membership().promotionMaxTrailingEntries(); }
    /** Whether the configured membership policy enables automatic failed-voter cleanup. */
    public boolean isRaftCleanupEnabled() { return settings.raft().membership().cleanup().enabled(); }
    /** Configured continuous absence before a failed voter becomes eligible for cleanup, in milliseconds. */
    public long getRaftCleanupFailureTimeoutMs() { return settings.raft().membership().cleanup().failureTimeoutMs(); }
    /** Configured periodic cleanup cadence, in milliseconds. */
    public long getRaftCleanupIntervalMs() { return settings.raft().membership().cleanup().intervalMs(); }
    /** Minimum voter count that the configured automatic cleanup policy must preserve. */
    public int getRaftCleanupMinVoters() { return settings.raft().membership().cleanup().minVoters(); }

    /**
     * The cluster's members: each name with its Raft address, in the document's order. A document that lists
     * none describes a cluster of this server alone, at {@code localhost} and its own Raft port.
     */
    public Map<String, String> getClusterMembers() {
        Map<String, String> nodes = settings.raft().nodes();
        return nodes.isEmpty() ? Map.of(getNodeId(), "localhost:" + getRaftPort()) : nodes;
    }

    /** The cluster's members in the form {@code name=address,name=address}, for display. */
    public String getClusterNodes() {
        StringJoiner joined = new StringJoiner(",");
        getClusterMembers().forEach((name, address) -> joined.add(name + "=" + address));
        return joined.toString();
    }

    public String getRaftStorageType() { return settings.raft().storage().type(); }
    public String getRaftStoragePath() {
        String path = settings.raft().storage().path();
        return path.isBlank() ? "./data/raft/" + getNodeId() : path;
    }
    public boolean getRaftStorageFsync() { return settings.raft().storage().fsync(); }
    public boolean isSnapshotEnabled() { return settings.raft().snapshot().enabled(); }
    public long getSnapshotThreshold() { return settings.raft().snapshot().threshold(); }
    public long getSnapshotCheckIntervalMs() { return settings.raft().snapshot().checkIntervalMs(); }
    public long getLogHardLimit() { return settings.raft().logHardLimit(); }
    /** How often the leader evaluates health-check deadlines, unless a check falls due sooner. */
    public long getHealthExpiryIntervalMs() { return settings.health().expiryIntervalMs(); }
    /** How long a node may go without a heartbeat before the leader marks it unreachable. */
    public long getNodeTtlMs() { return settings.health().nodeTtlMs(); }
    /** How long an unreachable node is kept before it and its services are reaped; zero never reaps. */
    public long getNodeReapAfterMs() { return settings.health().nodeReapAfterMs(); }
    /** {@code server.audit.path}: the file audit events are written to, if any (authentication list, Phase 3). */
    public Optional<java.nio.file.Path> getAuditPath() {
        String path = settings.audit().path();
        return path.isEmpty() ? Optional.empty() : Optional.of(java.nio.file.Path.of(path));
    }

    /**
     * {@code server.audit.rotateBytes} and {@code server.audit.maxFiles}: the size past which the audit file is moved
     * aside for a new one, and how many moved files are kept (open-items task list, decision 4).
     */
    public record AuditRotation(long rotateBytes, int maxFiles) { }

    public AuditRotation getAuditRotation() {
        return settings.audit().rotation();
    }
    public boolean isTelemetryEnabled() { return settings.telemetry().enabled(); }
    public String getOtlpEndpoint() { return settings.telemetry().otlpEndpoint(); }
    public String getRedactedOtlpEndpoint() {
        try {
            URI endpoint = URI.create(getOtlpEndpoint());
            return new URI(endpoint.getScheme(), null, endpoint.getHost(), endpoint.getPort(),
                    endpoint.getPath(), null, null).toString();
        } catch (Exception ignored) {
            return "<invalid endpoint>";
        }
    }
    public String getPrometheusHost() { return settings.telemetry().prometheusHost(); }
    public int getPrometheusPort() { return settings.telemetry().prometheusPort(); }
    public String getServiceName() { return settings.telemetry().serviceName(); }
    /**
     * The token a Raft operator's removal of a server must carry (see {@code MembershipService}); empty when
     * none is configured, and then every removal is refused. Never logged.
     */
    public Optional<String> getOperatorToken() {
        String token = settings.operatorToken();
        return token.isBlank() ? Optional.empty() : Optional.of(token);
    }

    /** The material {@code server.tls} names, if the document has it; it enables no listener by itself. */
    public Optional<TlsSettings> getTlsSettings() { return Optional.ofNullable(settings.tls().material()); }
    /** Whether the HTTP listener serves HTTPS only ({@code server.tls.https.enabled}, decision 2). */
    public boolean isHttpsEnabled() { return settings.tls().https().enabled(); }
    /** Whether HTTPS requires a client certificate; {@code true} by default (decision 3). */
    public boolean isHttpsVerifyIncoming() { return settings.tls().https().verifyIncoming(); }
    /** Whether the Raft port uses mutual TLS ({@code server.tls.raft.enabled}, decision 4). */
    public boolean isRaftTlsEnabled() { return settings.tls().raftEnabled(); }
    /** Whether a peer's certificate must name the host this server dialled; {@code true} by default. */
    public boolean isRaftVerifyServerHostname() { return settings.tls().raftVerifyServerHostname(); }

    /** Whether ACLs are enforced ({@code server.acl.enabled}); off by default, as in Consul. */
    public boolean isAclEnabled() { return settings.acl().enabled(); }
    /** {@code server.acl.defaultPolicy}, which has no default (ACL list, proposal 12). */
    public Optional<AclDefaultPolicy> getAclDefaultPolicy() { return Optional.ofNullable(settings.acl().defaultPolicy()); }
    public SecurityProfile getSecurityProfile() { return settings.profile(); }

    /**
     * The first management token's secret, read from {@code server.acl.initialManagementTokenFile} and trimmed;
     * empty when no file is configured. It is read once, when first asked for, which {@link #validate} does before
     * any resource opens. Never logged, and never put in a message.
     */
    public Optional<String> getInitialManagementSecret() {
        String file = settings.acl().initialManagementTokenFile();
        if (file.isBlank()) return Optional.empty();
        String secret = managementSecret;
        if (secret == null) {
            secret = readManagementSecret(Path.of(file));
            managementSecret = secret;
        }
        return Optional.of(secret);
    }

    public int getRaftIoPoolSize() { return settings.raft().io().poolSize(); }
    public int getRaftIoQueueSize() { return settings.raft().io().queueSize(); }
    /** How long a stopping server drains the requests it already has. */
    public long getShutdownDrainTimeoutMs() { return settings.shutdown().drainTimeoutMs(); }
    /** How long a stopping server may take in all. */
    public long getShutdownTimeoutMs() { return settings.shutdown().timeoutMs(); }
    public String getLoggingDirectory() { return settings.loggingDirectory(); }
    /** The validated {@code server.ui} settings; parsing already rejected any invalid combination. */
    public AdminUiConfig getAdminUi() { return settings.ui(); }

    /** Parses and validates membership settings before any runtime resource is opened. */
    private static Membership parseMembership(JsonNode raft, long electionTimeoutMs, long heartbeatIntervalMs) {
        // An omitted object uses defaults; an explicit null is refused, as for every setting.
        JsonNode membership = optionalObject(raft, "server.raft", "membership");
        rejectUnknown(membership, "server.raft.membership",
                "promotionStabilizationMs", "promotionMaxTrailingEntries", "cleanup");
        JsonNode cleanup = optionalObject(membership, "server.raft.membership", "cleanup");
        rejectUnknown(cleanup, "server.raft.membership.cleanup",
                "enabled", "failureTimeoutMs", "intervalMs", "minVoters");

        String at = "server.raft.membership";
        long stabilizationMs = optionalLong(membership, at, "promotionStabilizationMs", 10_000);
        long trailingEntries = optionalLong(membership, at, "promotionMaxTrailingEntries", 250);
        at = "server.raft.membership.cleanup";
        boolean enabled = optionalBoolean(cleanup, at, "enabled", true);
        long failureTimeoutMs = optionalLong(cleanup, at, "failureTimeoutMs", Math.max(60_000, electionTimeoutMs));
        long intervalMs = optionalLong(cleanup, at, "intervalMs", Math.max(10_000, heartbeatIntervalMs));
        int minVoters = optionalInt(cleanup, at, "minVoters", 3);
        if (stabilizationMs < 0) {
            throw new IllegalArgumentException("server.raft.membership.promotionStabilizationMs must not be negative");
        }
        if (trailingEntries < 0) {
            throw new IllegalArgumentException("server.raft.membership.promotionMaxTrailingEntries must not be negative");
        }
        if (failureTimeoutMs < 1) {
            throw new IllegalArgumentException("server.raft.membership.cleanup.failureTimeoutMs must be positive");
        }
        if (intervalMs < 1) {
            throw new IllegalArgumentException("server.raft.membership.cleanup.intervalMs must be positive");
        }
        if (minVoters < 1) {
            throw new IllegalArgumentException("server.raft.membership.cleanup.minVoters must be positive");
        }
        if (failureTimeoutMs < electionTimeoutMs) {
            throw new IllegalArgumentException("server.raft.membership.cleanup.failureTimeoutMs must be at least "
                    + "server.raft.electionTimeoutMs");
        }
        if (intervalMs < heartbeatIntervalMs) {
            throw new IllegalArgumentException("server.raft.membership.cleanup.intervalMs must be at least "
                    + "server.raft.heartbeatIntervalMs");
        }
        return new Membership(stabilizationMs, trailingEntries,
                new Cleanup(enabled, failureTimeoutMs, intervalMs, minVoters));
    }

    /** Validates {@code server.ui} while the file is parsed, before any listener or file is opened. */
    private static AdminUiConfig parseAdminUi(JsonNode ui) {
        JsonNode directory = ui.get("devAssetsDirectory");
        if (directory != null && (!directory.isTextual() || directory.textValue().isBlank())) {
            throw new IllegalArgumentException("server.ui.devAssetsDirectory must be a non-blank path");
        }
        return new AdminUiConfig(optionalBoolean(ui, "server.ui", "enabled", true),
                optionalText(ui, "server.ui", "path", AdminUiConfig.DEFAULT_PATH),
                directory == null ? Optional.empty() : Optional.of(Path.of(directory.textValue().trim())));
    }

    public void validate() {
        if (getOperatorToken().filter(token -> token.length() < MIN_OPERATOR_TOKEN_LENGTH).isPresent()) {
            throw new IllegalStateException("server.operator.token must be at least " + MIN_OPERATOR_TOKEN_LENGTH
                    + " characters");
        }
        validateAcl();
        validateListeningPort("server.http.port", getHttpPort());
        validateListeningPort("server.raft.port", getRaftPort());
        validatePort("server.telemetry.prometheusPort", getPrometheusPort());
        if (getRaftPort() == 0 && hasPeers()) {
            throw new IllegalStateException("server.raft.port may be 0 only on a cluster's sole member: "
                    + "peers dial the configured Raft address");
        }
        getClusterMembers().forEach((name, address) -> {
            if ((hasPeers() || !name.equals(getNodeId())) && RaftAddress.parse(address).port() == 0) {
                throw new IllegalStateException("server.raft.nodes." + name + " requires an assigned port");
            }
        });
        validateDistinctPorts();
        if (getRaftIoPoolSize() < 1 || getRaftIoPoolSize() > 100) {
            throw new IllegalStateException("Raft I/O pool size must be between 1 and 100");
        }
        if (getRaftIoQueueSize() < 10 || getRaftIoQueueSize() > 100_000) {
            throw new IllegalStateException("Raft I/O queue size must be between 10 and 100000");
        }
        if (getElectionTimeoutMs() < 1 || getHeartbeatIntervalMs() < 1) {
            throw new IllegalStateException("Raft timing intervals must be positive");
        }
        // A leader must be heard within a follower's election timeout, or followers campaign against it (code
        // defects list, item 15); hashicorp/raft's ValidateConfig makes the same demand of its timeouts.
        if (getHeartbeatIntervalMs() >= getElectionTimeoutMs()) {
            throw new IllegalStateException("server.raft.heartbeatIntervalMs (" + getHeartbeatIntervalMs()
                    + ") must be less than server.raft.electionTimeoutMs (" + getElectionTimeoutMs() + ")");
        }
        if (getLogHardLimit() < 1) {
            throw new IllegalStateException("server.raft.logHardLimit must be positive, got: " + getLogHardLimit());
        }
        // The in-memory log always has a boundary entry that does not count towards compaction.
        if (getLogHardLimit() == 1 || isSnapshotEnabled() && getLogHardLimit() <= getSnapshotThreshold()) {
            throw new IllegalStateException("server.raft.logHardLimit must exceed one and, with snapshots enabled, "
                    + "server.raft.snapshot.threshold");
        }
        if (getShutdownDrainTimeoutMs() < 0) {
            throw new IllegalStateException("server.shutdown.drainTimeoutMs must not be negative, got: "
                    + getShutdownDrainTimeoutMs());
        }
        if (getShutdownTimeoutMs() < 0) {
            throw new IllegalStateException("server.shutdown.timeoutMs must not be negative, got: "
                    + getShutdownTimeoutMs());
        }
        if (getSnapshotThreshold() < 1 || getSnapshotCheckIntervalMs() < 1000) {
            throw new IllegalStateException("Snapshot threshold must be positive and check interval at least 1000ms");
        }
        if (!getRaftStorageType().equalsIgnoreCase("raftlog")) {
            throw new IllegalStateException("Raft storage type must be 'raftlog'");
        }
        if (!getRaftStorageFsync()) throw new IllegalStateException("Raft WAL fsync must be enabled for durability");
        String self = getNodeId();
        // A server's own entry is the Raft address it advertises; without one every listed server is a peer.
        Map<String, String> nodes = settings.raft().nodes();
        if (!nodes.isEmpty() && !nodes.containsKey(self)) {
            throw new IllegalStateException("server.id '" + self + "' is not a key of server.raft.nodes, which lists: "
                    + String.join(", ", nodes.keySet()));
        }
    }

    /**
     * Refuses two listeners on one nonzero port, naming both settings: HTTP and Raft, the Prometheus listener while
     * telemetry is on, and the DNS listener, which serves TCP as well as UDP (code defects list, item 15). Consul's
     * configuration builder likewise refuses an address two of its listeners share.
     */
    private void validateDistinctPorts() {
        Map<String, Integer> listeners = new LinkedHashMap<>();
        listeners.put("server.http.port", getHttpPort());
        listeners.put("server.raft.port", getRaftPort());
        if (isTelemetryEnabled()) listeners.put("server.telemetry.prometheusPort", getPrometheusPort());
        getDns().ifPresent(dns -> listeners.put("server.dns.port", dns.port()));
        List<Map.Entry<String, Integer>> ports = List.copyOf(listeners.entrySet());
        for (int first = 0; first < ports.size(); first++) {
            for (int second = first + 1; second < ports.size(); second++) {
                if (clash(ports.get(first).getValue(), ports.get(second).getValue())) {
                    throw new IllegalStateException(ports.get(first).getKey() + " and " + ports.get(second).getKey()
                            + " are both " + ports.get(first).getValue() + ": each listener needs its own port");
                }
            }
        }
    }

    /**
     * The ACL and security-profile rules of the ACL list's proposals 12 and 16, checked before any resource opens:
     * enabled ACLs need a default policy and exclude the operator token, which {@code operator:write} replaces; the
     * management file needs ACLs enabled, which Consul would ignore, and must hold a UUID outside the reserved range;
     * and the {@code production} profile refuses to run without ACLs or with {@code allow}.
     */
    private void validateAcl() {
        boolean enabled = isAclEnabled();
        Optional<AclDefaultPolicy> defaultPolicy = getAclDefaultPolicy();
        if (enabled && defaultPolicy.isEmpty()) {
            throw new IllegalStateException("server.acl.defaultPolicy must be set when ACLs are enabled: allow or deny");
        }
        if (enabled && getOperatorToken().isPresent()) {
            throw new IllegalStateException("server.operator.token cannot be used with server.acl.enabled: "
                    + "operator:write replaces it");
        }
        if (!settings.acl().initialManagementTokenFile().isBlank()) {
            if (!enabled) {
                throw new IllegalStateException("server.acl.initialManagementTokenFile needs server.acl.enabled");
            }
            getInitialManagementSecret();
        }
        if (getSecurityProfile() == SecurityProfile.PRODUCTION) {
            if (!enabled) {
                throw new IllegalStateException("server.security.profile: the production profile needs "
                        + "server.acl.enabled");
            }
            if (defaultPolicy.orElseThrow() != AclDefaultPolicy.DENY) {
                throw new IllegalStateException("server.security.profile: the production profile needs "
                        + "server.acl.defaultPolicy deny");
            }
        }
    }

    /** Logs the settings an operator looks for first. Call it once the log directory has been selected. */
    public void logConfiguration() {
        Logging.LOGGER.info("Server configuration: nodeId={}, http={}:{}, raftPort={}, "
                        + "clusterNodes={}, storagePath={}, telemetryEnabled={}",
                getNodeId(), getHttpHost(), getHttpPort(), getRaftPort(),
                getClusterNodes(), getRaftStoragePath(), isTelemetryEnabled());
        String file = settings.acl().initialManagementTokenFile();
        Logging.LOGGER.info("ACL configuration: enabled={}, defaultPolicy={}, initialManagementTokenFile={}, "
                        + "securityProfile={}", isAclEnabled(),
                getAclDefaultPolicy().map(policy -> policy.name().toLowerCase(Locale.ROOT)).orElse("none"),
                file.isBlank() ? "none" : Path.of(file), getSecurityProfile().name().toLowerCase(Locale.ROOT));
        logSecurityWarning();
    }

    /** {@code words} as a phrase: "a", "a and b", "a, b and c". */
    private static String inWords(List<String> words) {
        if (words.size() == 1) return words.getFirst();
        return String.join(", ", words.subList(0, words.size() - 1)) + " and " + words.getLast();
    }

    /**
     * The one startup warning a server's ACL settings call for, or none (ACL list, proposals 12, 14 and 16). With ACLs
     * disabled, every call is allowed: a {@code deny} default policy then says so as a critical warning, and otherwise
     * the development profile does. With ACLs enabled, a warning names each listener that does not use TLS, since
     * tokens sent to it cross the network unencrypted: HTTP, and Raft too, since it carries forwarded writes.
     */
    private void logSecurityWarning() {
        if (isAclEnabled()) {
            // A follower forwards a write with its token over the Raft port, so it carries tokens too (code defects
            // list, item 5).
            List<String> plain = new ArrayList<>();
            List<String> settings = new ArrayList<>();
            if (!isHttpsEnabled()) {
                plain.add("HTTP");
                settings.add("server.tls.https");
            }
            if (!isRaftTlsEnabled()) {
                plain.add("Raft");
                settings.add("server.tls.raft");
            }
            if (plain.size() == 2) {
                Logging.LOGGER.warn("ACLs are enabled, but no listener uses TLS: tokens cross the network "
                        + "unencrypted. Set {}", inWords(settings));
            } else if (!plain.isEmpty()) {
                boolean one = plain.size() == 1;
                Logging.LOGGER.warn("ACLs are enabled, but the {} {} not use TLS: tokens sent to {} cross the network "
                                + "unencrypted. Set {}", inWords(plain) + (one ? " listener" : " listeners"),
                        one ? "does" : "do", one ? "it" : "them", inWords(settings));
            }
        } else if (getAclDefaultPolicy().orElse(null) == AclDefaultPolicy.DENY) {
            Logging.LOGGER.warn("CRITICAL ACL_DENY_NOT_ENFORCED: server.acl.defaultPolicy is deny, but ACLs are "
                    + "disabled, so nothing is denied and every call is allowed. Set server.acl.enabled to enforce it");
        } else {
            Logging.LOGGER.warn("Security profile development with ACLs disabled: every call is allowed, and there "
                    + "is no access control. A deployment that needs it sets server.security.profile to production "
                    + "and enables ACLs");
        }
    }

    private static String readManagementSecret(Path file) {
        String secret;
        try {
            secret = Files.readString(file).strip();
        } catch (IOException e) {
            throw new IllegalStateException("server.acl.initialManagementTokenFile cannot be read: " + file, e);
        }
        if (!AclSecrets.isUuid(secret)) {
            throw new IllegalStateException("server.acl.initialManagementTokenFile must hold a UUID: " + file);
        }
        if (AclSecrets.isReserved(secret)) {
            throw new IllegalStateException("server.acl.initialManagementTokenFile holds a UUID in the range kept for "
                    + "built-ins: " + file);
        }
        return secret;
    }

    private static AclDefaultPolicy defaultPolicy(JsonNode acl) {
        JsonNode value = acl.get("defaultPolicy");
        if (value == null) return null;
        return switch (value.isTextual() ? value.textValue() : "") {
            case "allow" -> AclDefaultPolicy.ALLOW;
            case "deny" -> AclDefaultPolicy.DENY;
            default -> throw new IllegalArgumentException("server.acl.defaultPolicy must be allow or deny");
        };
    }

    private static SecurityProfile securityProfile(JsonNode security) {
        JsonNode value = security.get("profile");
        if (value == null) return SecurityProfile.DEVELOPMENT;
        return switch (value.isTextual() ? value.textValue() : "") {
            case "production" -> SecurityProfile.PRODUCTION;
            case "development" -> SecurityProfile.DEVELOPMENT;
            default -> throw new IllegalArgumentException("server.security.profile must be production or development");
        };
    }

    /** A port this server listens on: 0 asks the system for any free port. */
    private static void validateListeningPort(String name, int port) {
        if (port < 0 || port > 65_535) {
            throw new IllegalStateException(name + " must be between 0 and 65535, got: " + port);
        }
    }

    /** Two zeros never clash: each asks the system for its own free port. */
    private static boolean clash(int first, int second) {
        return first != 0 && first == second;
    }

    private boolean hasPeers() {
        String self = getNodeId();
        return getClusterMembers().keySet().stream().anyMatch(member -> !member.equals(self));
    }

    private static void validatePort(String name, int port) {
        if (port < 1 || port > 65_535) {
            throw new IllegalStateException(name + " must be between 1 and 65535, got: " + port);
        }
    }

    /** Reads {@code server.raft.nodes}: each member's name, trimmed, with its address, in the document's order. */
    private static Map<String, String> parseNodes(JsonNode nodes) {
        if (nodes == null) return Map.of();
        if (!nodes.isObject()) throw new IllegalArgumentException("server.raft.nodes must be an object");
        Map<String, String> result = new LinkedHashMap<>();
        Iterator<Map.Entry<String, JsonNode>> fields = nodes.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> entry = fields.next();
            if (entry.getKey().isBlank() || !entry.getValue().isTextual()
                    || entry.getValue().textValue().isBlank()) {
                throw new IllegalArgumentException("server.raft.nodes must map non-blank IDs to addresses");
            }
            String name = entry.getKey().trim();
            String address = entry.getValue().textValue().trim();
            if (name.contains("=") || result.putIfAbsent(name, address) != null) {
                throw new IllegalArgumentException("Invalid or duplicate server.raft.nodes member " + name);
            }
            try {
                RaftAddress.parse(address);
            } catch (IllegalArgumentException invalid) {
                throw new IllegalArgumentException("Invalid server.raft.nodes." + name + " address " + address,
                        invalid);
            }
        }
        return Collections.unmodifiableMap(result);
    }

    /**
     * A text setting of the server, at {@code location}. A blank value is refused unless the setting may be left
     * empty, and {@code null} always (defects before release, item 4).
     */
    private static String optionalText(JsonNode parent, String location, String field, String fallback) {
        JsonNode value = parent.get(field);
        if (value == null) return fallback;
        if (!value.isTextual() || (value.textValue().isBlank() && !fallback.isEmpty())) {
            throw new IllegalArgumentException(JsonSettings.key(location, field) + " must be a string");
        }
        return value.textValue().trim();
    }
}
