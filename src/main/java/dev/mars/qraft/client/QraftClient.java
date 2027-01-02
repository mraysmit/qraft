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

package dev.mars.qraft.client;

import dev.mars.qraft.common.tls.TlsMaterial;
import dev.mars.qraft.common.Node;
import dev.mars.qraft.common.QraftVersion;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.mars.qraft.client.acl.ClientAclResolver;
import dev.mars.qraft.client.acl.ClientAclSettings;
import dev.mars.qraft.client.acl.ClientAuthorizer;
import dev.mars.qraft.client.acl.ClientTokens;
import dev.mars.qraft.client.acl.TokenKind;
import dev.mars.qraft.client.catalog.ServerContactTracker;
import dev.mars.qraft.client.catalog.ServerRetryPolicy;
import dev.mars.qraft.client.catalog.HttpCatalogClient;
import dev.mars.qraft.client.catalog.ServiceReconciler;
import dev.mars.qraft.client.config.ClientConfiguration;
import dev.mars.qraft.client.health.ExecutorCheckScheduler;
import dev.mars.qraft.client.health.HealthCheckDefinition;
import dev.mars.qraft.client.health.HealthPublisher;
import dev.mars.qraft.client.health.LocalHealthChecks;
import dev.mars.qraft.client.health.LocalStatusReporter;
import dev.mars.qraft.client.health.RequiredCheckReadiness;
import dev.mars.qraft.client.health.SocketTcpConnector;
import dev.mars.qraft.common.concurrent.Deadlines;
import dev.mars.qraft.client.service.RegistrationClient;
import dev.mars.qraft.client.service.RegistrationStore;
import dev.mars.qraft.client.service.LocalApiServer;
import dev.mars.qraft.client.service.LocalClientRoutes;
import dev.mars.qraft.client.service.LocalDiscoveryRoutes;
import dev.mars.qraft.client.service.LocalDefinitions;
import dev.mars.qraft.client.service.LocalRegistrationRoutes;
import dev.mars.qraft.client.service.HeartbeatService;
import dev.mars.qraft.client.service.ReadinessPolicy;
import dev.mars.qraft.client.service.ServiceTokens;
import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.instrumentation.logback.appender.v1_0.OpenTelemetryAppender;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.http.HttpClient;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

/**
 * Pure Java discovery client lifecycle.
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2026-03-15
 * @version 1.0
 */
public final class QraftClient implements AutoCloseable {
    private static final class Logging {
        private static final Logger LOGGER = LoggerFactory.getLogger(QraftClient.class);
    }

    private final ClientConfiguration config;
    private final HttpCatalogClient serverClient;
    private final RegistrationClient registrationClient;
    private final HeartbeatService heartbeatService;
    private final LocalApiServer localApi;
    /** The reads the DNS interface answers from: forwarded to the servers under the default token. */
    private final dev.mars.qraft.common.dns.DnsReads dnsReads;
    /** The DNS interface, while the client runs with {@code client.dns} set (DNS discovery list). */
    private volatile dev.mars.qraft.common.dns.DnsServer dnsServer;
    private final ServerRetryPolicy retryPolicy;
    private final ServiceReconciler serviceReconciler;
    private final ReadinessPolicy readinessPolicy;
    private final ScheduledExecutorService scheduler;
    private final ScheduledExecutorService checkScheduler;
    private final ClientDataDirectory dataDirectory;
    private final LocalDefinitions definitions;
    private final HttpClient checkHttpClient;
    private final HttpClient serverHttpClient;
    /** How often {@code client.tls}'s files are checked for a change (certificate reloading list, decision 2). */
    private volatile java.time.Duration tlsReloadInterval = dev.mars.qraft.common.tls.TlsReloader.INTERVAL;
    /** {@code client.tls}'s material, which the calls to the servers use, when the document has one. */
    private final java.util.Optional<TlsMaterial> tlsMaterial;
    /** Reloads that material when its files change, from start until shutdown. */
    private volatile dev.mars.qraft.common.tls.TlsReloader tlsReloader;
    private final LocalHealthChecks localChecks;
    private final HealthPublisher healthPublisher;
    private final AtomicBoolean running = new AtomicBoolean();
    private final AtomicBoolean heartbeatScheduled = new AtomicBoolean();
    private final AtomicBoolean reconciliationScheduled = new AtomicBoolean();
    private final AtomicBoolean registrationRetryScheduled = new AtomicBoolean();
    private final AtomicInteger registrationRetryNumber = new AtomicInteger();
    private final AtomicReference<CompletableFuture<Void>> pendingRetryDelay = new AtomicReference<>();
    private final CompletableFuture<Void> left = new CompletableFuture<>();
    private final java.util.function.LongSupplier nanoTime;
    private long shutdownDeadline;
    private CompletableFuture<Boolean> departure;
    private CompletableFuture<Boolean> shutdownFuture;

    public QraftClient(ClientConfiguration config) {
        this(config, new ServerRetryPolicy(config.getRegistrationRetryMinMs(),
                config.getRegistrationRetryMaxMs(), () -> ThreadLocalRandom.current().nextDouble()),
                Clock.systemUTC());
    }

    QraftClient(ClientConfiguration config, ServerRetryPolicy retryPolicy) {
        this(config, retryPolicy, Clock.systemUTC());
    }

    QraftClient(ClientConfiguration config, ServerRetryPolicy retryPolicy, Clock clock) {
        this(config, retryPolicy, clock, Executors.newSingleThreadScheduledExecutor(),
                Executors.newSingleThreadScheduledExecutor(), System::nanoTime);
    }

    /**
     * Creates a client on the given executors. The client owns both and shuts them down with itself.
     *
     * <p>The client holds its data directory from here until its shutdown completes. The directory is opened
     * after TLS validation, so a client refused it, or unable to read what it keeps, opens no HTTP client or listener.
     *
     * @param scheduler      runs registration retry delays, heartbeats, and periodic reconciliation
     * @param checkScheduler runs local health checks and publication retries
     * @throws IllegalStateException if another client holds the data directory, or its node ID or the registrations
     *                               it keeps cannot be read
     */
    QraftClient(ClientConfiguration config, ServerRetryPolicy retryPolicy, Clock clock,
               ScheduledExecutorService scheduler, ScheduledExecutorService checkScheduler) {
        this(config, retryPolicy, clock, scheduler, checkScheduler, () -> TimeUnit.MILLISECONDS.toNanos(clock.millis()));
    }

    private QraftClient(ClientConfiguration config, ServerRetryPolicy retryPolicy, Clock clock,
                        ScheduledExecutorService scheduler, ScheduledExecutorService checkScheduler,
                        java.util.function.LongSupplier nanoTime) {
        this.nanoTime = nanoTime;
        this.config = config;
        this.retryPolicy = retryPolicy;
        this.scheduler = Objects.requireNonNull(scheduler, "scheduler");
        this.checkScheduler = Objects.requireNonNull(checkScheduler, "checkScheduler");
        try {
            this.tlsMaterial = config.getTls().map(TlsMaterial::load);
            this.dataDirectory = openDataDirectory(config.getDataDirectory());
        } catch (RuntimeException refused) {
            scheduler.shutdownNow();
            checkScheduler.shutdownNow();
            throw refused;
        }
        ClientTokens tokens;
        Map<String, String> fileServiceTokens;
        try {
            // Refuse missing token files before the merge can replace any persisted registration.
            tokens = ClientTokens.load(config.getAcl(), config.getDataDirectory());
            fileServiceTokens = ClientTokens.readServiceTokens(config.getServiceTokenFiles());
            this.definitions = loadDefinitions(config, dataDirectory);
        } catch (RuntimeException refused) {
            scheduler.shutdownNow();
            checkScheduler.shutdownNow();
            dataDirectory.close();
            throw refused;
        }
        logAclSettings(config.getAcl());
        this.checkHttpClient = HttpClient.newHttpClient();
        // An https server URL is called with client.tls's CA and certificate when the document has them
        // (transport security list, Phase 3).
        this.serverHttpClient = tlsMaterial
                .map(material -> HttpClient.newBuilder().sslContext(material.clientContext())
                        .sslParameters(material.clientParameters(true)).build())
                .orElseGet(HttpClient::newHttpClient);
        ServerContactTracker contactTracker = new ServerContactTracker(clock);
        this.serverClient = new HttpCatalogClient(serverHttpClient, new ObjectMapper(),
                config.getServerUrls(), config.getNodeName(), dataDirectory.nodeId(), config.getTenant(),
                config.getNamespace(), config.getDatacenter(), config.getRegion(),
                Duration.ofMillis(config.getRequestTimeoutMs()), contactTracker);
        serverClient.useTokens(new ServiceTokens(tokens, definitions, fileServiceTokens));
        // DNS reads go to the servers as the local API's discovery reads do, under the client's default token, as
        // Consul's agent reads with no dns token (DNS discovery list, decisions 2 and 3).
        this.dnsReads = (pathAndQuery, scope) -> {
            Map<String, String> headers = new java.util.LinkedHashMap<>(scope);
            tokens.defaultToken().ifPresent(token -> headers.put("X-Qraft-Token", token));
            return serverClient.forwardDnsRead(pathAndQuery, java.util.UUID.randomUUID().toString(), headers)
                    .thenApply(read -> read.map(answer -> new dev.mars.qraft.common.dns.DnsReads.Read(answer.status(),
                            answer.body())));
        };
        ClientAuthorizer acl = new ClientAuthorizer(new ClientAclResolver(config.getAcl(), config.getNodeName(), tokens,
                serverClient::resolveAcl, clock), tokens, config.getNodeName(), config.getTenant(),
                config.getNamespace());
        this.registrationClient = new RegistrationClient(serverClient);
        this.heartbeatService = new HeartbeatService(registrationClient);
        this.serviceReconciler = new ServiceReconciler(serverClient, definitions::services, clock,
                registrationClient::isRegistered);
        List<HealthCheckDefinition> checks = definitions.checks();
        RequiredCheckReadiness checkReadiness = new RequiredCheckReadiness(checks);
        ExecutorCheckScheduler checkTimer = new ExecutorCheckScheduler(checkScheduler);
        this.healthPublisher = new HealthPublisher(serverClient, checkTimer, clock, retryPolicy::delayMillis);
        this.localChecks = new LocalHealthChecks(checks, checkHttpClient, new SocketTcpConnector(), checkTimer,
                clock, (check, result) -> {
                    checkReadiness.onResult(check, result);
                    healthPublisher.onResult(check, result);
                });
        this.readinessPolicy = new ReadinessPolicy(running::get, registrationClient::isRegistered,
                serviceReconciler::isConverged, checkReadiness::isSatisfied, contactTracker,
                Duration.ofMillis(config.getContactFreshnessMs()), clock);
        this.localApi = new LocalApiServer(config, readinessPolicy::isReady);
        new LocalRegistrationRoutes(definitions, localChecks::latest, localChecks::reporter, config.getAddress(), acl)
                .install(localApi);
        new LocalClientRoutes(config, dataDirectory.nodeId(), readinessPolicy::conditions, contactTracker,
                serverClient::forwardRead, this::depart, this::finishLeaving, acl).install(localApi);
        new LocalDiscoveryRoutes(serverClient::forwardRead, acl).install(localApi);
        // The client's metrics, at /v1/client/metrics (observability list, Phase 2).
        dev.mars.qraft.client.service.ClientMetrics metrics = new dev.mars.qraft.client.service.ClientMetrics(
                localApi::isReady, serviceReconciler::lastSuccessfulContact, serverClient::preferredServer, clock);
        serviceReconciler.onPass(metrics::pass);
        metrics.install(localApi, acl);
        new dev.mars.qraft.client.service.LocalKvRoutes(serverClient::forward, acl, config.getNodeName())
                .install(localApi);
        definitions.listen(new LocalDefinitions.Listener() {
            @Override public void checkAdded(HealthCheckDefinition check) {
                // Readiness counts the check before it can report, so its first result is not missed.
                checkReadiness.add(check);
                localChecks.add(check);
            }

            @Override public void checkRemoved(HealthCheckDefinition check) {
                localChecks.remove(check);
                checkReadiness.remove(check);
                healthPublisher.forget(check);
            }

            @Override public void changed() {
                serviceReconciler.definitionsChanged();
            }
        });
    }

    /** Logs the ACL settings without a token, and the one warning they call for, as a server does its own. */
    private static void logAclSettings(ClientAclSettings acl) {
        Logging.LOGGER.info("Client ACL configuration: enabled={}, defaultPolicy={}, downPolicy={}, tokens={}, "
                        + "enableTokenPersistence={}", acl.enabled(),
                acl.defaultPolicy() == null ? "none" : acl.defaultPolicy().name().toLowerCase(java.util.Locale.ROOT),
                acl.downPolicy().setting(), acl.tokenFiles().keySet().stream().map(TokenKind::apiName).sorted()
                        .toList(), acl.enableTokenPersistence());
        acl.startupWarning().ifPresent(Logging.LOGGER::warn);
    }

    private static LocalDefinitions loadDefinitions(ClientConfiguration config, ClientDataDirectory directory) {
        try {
            return LocalDefinitions.load(config.getServices(), config.getHealthChecks(),
                    new RegistrationStore(directory.path()));
        } catch (IOException failure) {
            throw new UncheckedIOException("Could not update the registrations kept in " + directory.path(), failure);
        }
    }

    private static ClientDataDirectory openDataDirectory(Path directory) {
        try {
            return ClientDataDirectory.open(directory);
        } catch (IOException failure) {
            throw new UncheckedIOException("Could not open the client data directory " + directory, failure);
        }
    }

    /**
     * Checks {@code client.tls}'s files every {@code interval} rather than every 30 seconds; given before
     * {@link #start()}, for tests.
     */
    public void useTlsReloadInterval(java.time.Duration interval) {
        this.tlsReloadInterval = java.util.Objects.requireNonNull(interval, "interval");
    }

    public CompletableFuture<Boolean> start() {
        if (!running.compareAndSet(false, true)) {
            return CompletableFuture.completedFuture(registrationClient.isRegistered());
        }
        localApi.start();
        startDns();
        // The calls to the servers take up a renewed certificate or CA (certificate reloading list, decision 2).
        tlsMaterial.ifPresent(material -> tlsReloader =
                dev.mars.qraft.common.tls.TlsReloader.start(material, tlsReloadInterval));
        // A node is a name, an address, and where it is; the version of the client's build travels in its metadata.
        Node client = Node.of(config.getNodeName(), config.getAddress(), config.getDatacenter(), config.getRegion(),
                java.util.Map.of(Node.VERSION_METADATA_KEY, QraftVersion.current()));
        return registrationClient.register(client).thenApply(registered -> {
            if (registered) activateHeartbeat(client);
            else if (registrationClient.shouldRetryRegistration()) scheduleRegistrationRetry(client);
            return registered;
        });
    }

    /** Serves DNS from the servers when {@code client.dns} is set (DNS discovery list, decision 1). */
    private void startDns() {
        java.util.Optional<dev.mars.qraft.common.dns.DnsSettings> settings = config.getDns();
        if (settings.isEmpty()) return;
        dev.mars.qraft.common.dns.DnsSettings dns = settings.get();
        dev.mars.qraft.common.dns.DnsResolver resolver = new dev.mars.qraft.common.dns.DnsResolver(dnsReads,
                dns.domain(), dns.ttlSeconds(), dns.onlyPassing(),
                Duration.ofMillis(config.getRequestTimeoutMs()), new java.util.Random());
        try {
            dnsServer = dev.mars.qraft.common.dns.DnsServer.start(dns.host(), dns.port(), resolver);
        } catch (java.io.IOException failed) {
            throw new java.io.UncheckedIOException(failed);
        }
    }

    private void scheduleRegistrationRetry(Node client) {
        if (!running.get() || registrationClient.isRegistered()) return;
        if (!registrationRetryScheduled.compareAndSet(false, true)) return;
        try {
            CompletableFuture<Void> delay = retryPolicy.delay(
                    scheduler, registrationRetryNumber.getAndIncrement());
            pendingRetryDelay.set(delay);
            delay.thenRun(() -> registrationClient.register(client).whenComplete((registered, error) -> {
                registrationRetryScheduled.set(false);
                pendingRetryDelay.set(null);
                if (!running.get()) return;
                if (error == null && Boolean.TRUE.equals(registered)) activateHeartbeat(client);
                else if (registrationClient.shouldRetryRegistration()) scheduleRegistrationRetry(client);
            }));
        } catch (RejectedExecutionException ignored) {
            registrationRetryScheduled.set(false);
            // Shutdown won the race with a registration callback.
        }
    }

    private void activateHeartbeat(Node client) {
        if (!running.get()) return;
        registrationRetryNumber.set(0);
        serviceReconciler.trigger();
        localChecks.start();
        try {
            schedulePeriodicWork(client);
        } catch (RejectedExecutionException ignored) {
            // Shutdown stopped the scheduler after the running check; there is nothing left to schedule.
        }
    }

    private void schedulePeriodicWork(Node client) {
        if (reconciliationScheduled.compareAndSet(false, true)) {
            scheduler.scheduleAtFixedRate(() -> {
                        if (running.get()) serviceReconciler.trigger();
                    },
                    config.getHeartbeatInterval(), config.getHeartbeatInterval(), TimeUnit.MILLISECONDS);
        }
        if (heartbeatScheduled.compareAndSet(false, true)) {
            scheduler.scheduleAtFixedRate(() -> {
                        if (!running.get()) return;
                        heartbeatService.sendHeartbeat()
                            .whenComplete((accepted, error) -> {
                                if (running.get() && !registrationClient.isRegistered()) {
                                    scheduleRegistrationRetry(client);
                                }
                            });
                    },
                    config.getHeartbeatInterval(), config.getHeartbeatInterval(), TimeUnit.MILLISECONDS);
        }
    }

    public synchronized CompletableFuture<Boolean> shutdown() {
        if (shutdownFuture != null) return shutdownFuture;
        shutdownFuture = depart().thenApply(succeeded -> {
            finishShutdown();
            return succeeded;
        }).thenCompose(succeeded -> awaitQuiescence().thenApply(quiet -> succeeded && quiet))
                // A caller can cancel its view without cancelling the directory release callback.
                .whenComplete((succeeded, failure) -> releaseDirectoryAfterTermination()).copy();
        return shutdownFuture;
    }

    /**
     * Withdraws the client and leaves the catalog, within the shutdown bound, once however often it is asked. The local
     * API can wait for this, where it cannot wait for {@link #shutdown()}, which stops the local API.
     */
    private synchronized CompletableFuture<Boolean> depart() {
        if (departure != null) return departure;
        long budget = TimeUnit.MILLISECONDS.toNanos(config.getShutdownTimeoutMs());
        shutdownDeadline = nanoTime.getAsLong() + budget;

        running.set(false);
        // Applications' writes stop first, so that nothing is registered behind the deregistration below.
        localApi.beginShutdown();
        // Checks and publications stop, and in-flight publications finish, before deregistration begins.
        localChecks.stop();
        CompletableFuture<Void> publicationsStopped = healthPublisher.stop();
        stopScheduledWork();
        CompletableFuture<ServiceReconciler.ShutdownResult> serviceShutdown =
                publicationsStopped.thenCompose(ignored -> serviceReconciler.beginShutdown());

        CompletableFuture<Boolean> graceful = serviceShutdown.thenCompose(services -> {
            CompletableFuture<Boolean> nodeShutdown =
                    registrationClient.beginShutdownAndDeregister();
            return nodeShutdown.handle((nodeRemoved, failure) ->
                    services.complete() && failure == null && Boolean.TRUE.equals(nodeRemoved));
        });
        // Leave a tenth of the budget for cancelling outstanding HTTP calls and joining their workers.
        long gracefulBudget = Math.max(0, shutdownDeadline - nanoTime.getAsLong() - budget / 10);
        CompletableFuture<Boolean> bounded = Deadlines.bound(graceful, gracefulBudget, TimeUnit.NANOSECONDS);
        departure = bounded.handle((complete, failure) -> {
            boolean succeeded = failure == null && Boolean.TRUE.equals(complete);
            if (failure != null) {
                Logging.LOGGER.warn("Client shutdown incomplete within deadline={}ms; automatic expiry may be required",
                        config.getShutdownTimeoutMs());
            } else if (!Boolean.TRUE.equals(complete)) {
                Logging.LOGGER.warn("Client shutdown incomplete because one or more deregistration attempts failed; "
                        + "automatic expiry may be required");
            }
            return succeeded;
        });
        return departure;
    }

    /**
     * Finishes what a leave through the local API began. It runs on no thread of the local API's, because the shutdown
     * stops the local API and waits for its handlers, and the one that asked for this is still returning.
     */
    private void finishLeaving() {
        Thread.ofVirtual().name("qraft-client-leave").start(() -> shutdown().whenComplete(
                (succeeded, failure) -> left.complete(null)));
    }

    private void stopScheduledWork() {
        CompletableFuture<Void> delay = pendingRetryDelay.getAndSet(null);
        if (delay != null) delay.cancel(false);
        scheduler.shutdownNow();
    }

    /**
     * Completes once no client-owned thread or client can still run: a scheduled task that was mid-run
     * at shutdown has returned, so nothing is sent after shutdown completes.
     */
    private CompletableFuture<Boolean> awaitQuiescence() {
        return Quiescence.shutdownNowAndAwait(List.of(scheduler, checkScheduler),
                        List.of(checkHttpClient, serverHttpClient),
                        Duration.ofNanos(Math.max(0, shutdownDeadline - nanoTime.getAsLong())))
                .thenApply(quiet -> {
                    if (!quiet) {
                        Logging.LOGGER.warn("Client threads did not terminate within {}ms of shutdown",
                                config.getShutdownTimeoutMs());
                    }
                    return quiet;
                });
    }

    private void releaseDirectoryAfterTermination() {
        if (isTerminated()) {
            dataDirectory.close();
            return;
        }
        // A missed deadline is reported to the caller immediately. An interrupted task may still
        // have access to persisted state, so the next writer must wait for actual termination.
        Thread.ofVirtual().name("qraft-client-directory-release").start(() -> {
            scheduler.close();
            checkScheduler.close();
            checkHttpClient.close();
            serverHttpClient.close();
            dataDirectory.close();
        });
    }

    private void finishShutdown() {
        dev.mars.qraft.common.tls.TlsReloader reloader = tlsReloader;
        if (reloader != null) reloader.close();
        checkScheduler.shutdownNow();
        checkHttpClient.shutdownNow();
        dev.mars.qraft.common.dns.DnsServer dns = dnsServer;
        if (dns != null) dns.close();
        // Local handlers can be waiting for a long blocking read on the outbound client.
        serverClient.closeNow();
        localApi.shutdown();
    }

    public boolean isRunning() { return running.get(); }
    /** The node ID kept in the client's data directory. */
    public String nodeId() { return dataDirectory.nodeId(); }
    public LocalApiServer localApi() { return localApi; }
    /** The port the DNS interface listens on while the client runs, when {@code client.dns} is set. */
    public java.util.OptionalInt dnsPort() {
        dev.mars.qraft.common.dns.DnsServer dns = dnsServer;
        return dns == null ? java.util.OptionalInt.empty() : java.util.OptionalInt.of(dns.port());
    }

    /** Returns the process-local status input for a running TTL check, or empty for any other check. */
    public Optional<LocalStatusReporter> statusReporter(String serviceId, String checkId) {
        return localChecks.reporter(serviceId, checkId);
    }
    ServiceReconciler serviceReconciler() { return serviceReconciler; }
    /** Completes once a client told to leave through its local API has shut down. A client that is not told never does. */
    public CompletableFuture<Void> left() { return left; }
    /** True once shutdown has completed and every client-owned thread, client, and listener has stopped. */
    public boolean isTerminated() {
        return scheduler.isTerminated() && checkScheduler.isTerminated() && checkHttpClient.isTerminated()
                && serverHttpClient.isTerminated() && serverClient.isClosed() && !localApi.isHealthy();
    }
    @Override public void close() { shutdown().join(); }

    public static QraftClient launch(Path configPath) {
        return launch(configPath, QraftClient::new, QraftClient::start, QraftClient::shutdown);
    }

    static <T> T launch(Path configPath,
                        Function<ClientConfiguration, T> resourceFactory,
                        Function<T, CompletableFuture<?>> starter,
                        Function<T, CompletableFuture<?>> shutdown) {
        ClientConfiguration configuration = ClientConfiguration.fromFile(configPath);
        System.setProperty("qraft.log.mode", "client");
        System.setProperty("qraft.log.dir", configuration.getLoggingDirectory());
        // Client mode has no SDK startup step. Release the appender's startup queue after
        // choosing the log directory, without registering a global provider.
        OpenTelemetryAppender.install(GlobalOpenTelemetry.getOrNoop());
        Logging.LOGGER.info("Qraft {} starting in client mode", QraftVersion.current());
        T resource = resourceFactory.apply(configuration);
        try {
            starter.apply(resource).join();
            return resource;
        } catch (RuntimeException | Error startupFailure) {
            try {
                shutdown.apply(resource).join();
            } catch (Throwable cleanupFailure) {
                startupFailure.addSuppressed(cleanupFailure);
            }
            throw startupFailure;
        }
    }
}
