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

package dev.mars.qraft.testing.fault;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.IThrowableProxy;
import dev.mars.qraft.server.QraftServerService;

import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Test fault-definition fixture listing the errors the test suite causes on purpose.
 * Every error a test causes deliberately has an
 * entry here, and nowhere else.
 *
 * <ul>
 * <li>An {@link Kind#INJECTED_FAILURE} is a failure a test injects into production code by throwing an
 * {@link InjectedFaultFixture} that names the entry. A logged event is that failure when its exception, or any exception
 * in its cause or suppressed chain, is that {@link InjectedFaultFixture}.</li>
 * <li>An {@link Kind#INTENTIONAL_ERROR} is an error that production code logs because a test arranged the
 * situation, with no injected exception: a partitioned peer, a corrupted file, a refused configuration. It names
 * the exact logger, level, and complete message pattern, and, where the message alone is too broad, the exception
 * the event carries. It labels an event only during a test that declares it
 * with {@link IntentionalErrorsHelper#expect(IntentionalErrorFixture)}. A declared uncaught rethrow signature
 * also requires the exact failure to have been logged earlier in the same container output.</li>
 * </ul>
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2026-10-04
 * @version 1.0
 */
public enum IntentionalErrorFixture {

    /** Used only by the tests of this package, which test the labelling and checks themselves. */
    SELF_TEST_INJECTED_FAILURE,

    /** The first ACL expiry proposal throws before the proposer can return a future. */
    ACL_EXPIRY_SUBMISSION_FAILURE,

    /** The first session lapse fails synchronously, before a future is returned. */
    SESSION_LAPSE_SUBMISSION_FAILURE,

    /** A test transport's message handler fails while a delayed request is being delivered. */
    TRANSPORT_HANDLER_FAILURE,

    /** Test teardown interrupts a delayed in-memory delivery that is waiting for its target node. */
    TRANSPORT_DELIVERY_INTERRUPTED,

    /** A shutdown hook throws or completes with a failure supplied by its test. */
    SHUTDOWN_HOOK_FAILURE,

    /** A test storage implementation refuses a Raft metadata update. */
    RAFT_METADATA_PERSISTENCE_FAILURE,

    /** A test state machine refuses to apply a committed command. */
    RAFT_STATE_MACHINE_APPLY_FAILURE,

    /** A test transport fails during start or while serving an RPC. */
    RAFT_TRANSPORT_FAILURE,

    /** A test makes Raft transport or storage resource shutdown fail. */
    RAFT_RESOURCE_SHUTDOWN_FAILURE,

    /** A test storage fails a WAL mutation after or during its durable transition. */
    RAFT_WAL_TRANSITION_FAILURE,

    /** A test snapshot store or state machine fails snapshot publication, restoration, or compaction. */
    RAFT_SNAPSHOT_OPERATION_FAILURE,

    /** A test storage fails recovery while an installed snapshot is being reconciled with the WAL. */
    RAFT_RECOVERY_STORAGE_FAILURE,

    /**
     * A test starts the observability stack and stops it as soon as it answers, while two of Grafana 10.3.1's startup
     * writers still contend for its SQLite store: Grafana logs each retry at INFO with the error in a field. Seen four
     * times in Jenkins build 64, with WAL mode on, which still allows only one writer.
     */
    GRAFANA_SQLITE_LOCK_RETRY("grafana.sqlstore.transactions", Level.INFO,
            "logger=sqlstore\\.transactions t=\\S+ level=info msg=\"Database locked, sleeping then retrying\""
                    + " error=\"database is locked\" retry=\\d+ code=\"database is locked\""),

    /** The remaining voter answers the session proposal after the first reply caused a local apply fence. */
    SESSION_APPEND_REPLY_AFTER_FENCE("dev.mars.qraft.raft.RaftNode", Level.ERROR,
            "Failed to process AppendEntries response from three: Raft transition sequencer is fenced",
            null, "dev\\.mars\\.qraft\\.raft\\.RaftTransitionSequencer\\$FencedException: Raft transition sequencer is fenced"),

    /** A fresh Tempo 2.3.1 metrics WAL races its remote watcher; only accepted after matching replay recovery. */
    TEMPO_METRICS_WAL_STARTUP("grafana.tempo.metrics-generator", Level.ERROR,
            "ts=\\S+ caller=dedupe\\.go:\\d+ tenant=\\S+ component=remote level=error"
                    + " remote_name=\\S+ url=http://prometheus:9090/api/v1/write"
                    + " msg=\"error tailing WAL\" err=\"failed to find segment for index\""),

    /**
     * A test's client presents no certificate to a server that requires one, or trusts another CA than the server's,
     * so the TLS handshake fails; the client says so once per server and reason (transport security list, Phase 3).
     */
    CLIENT_TLS_REFUSED("dev.mars.qraft.client.catalog.HttpCatalogClient", Level.WARN,
            "TLS with server https://localhost:\\d+ failed, so the client cannot use that server until it is fixed: "
                    + ".+\\. Check client\\.tls and the server's certificate"),

    /** The election's HTTP peer refuses the first consistent ownership check after acquisition. */
    ELECTION_OWNERSHIP_READ_REFUSED("dev.mars.qraft.client.api.LeaderElection", Level.WARN,
            "The leader election on leader failed a call and will try again: Ownership check unavailable"),

    /** The leader keeps the session and retries the failed submission at the next scan. */
    SESSION_LAPSE_SUBMISSION_WARNING("dev.mars.qraft.server.session.SessionTtlExpiry", Level.WARN,
            "Lapsed session retry could not be destroyed, and is tried again at the next interval: "
                    + "First session lapse submission unavailable"),

    /** The proposal completes with a refusal instead of applying the lapse. */
    SESSION_LAPSE_REFUSED("dev.mars.qraft.server.session.SessionTtlExpiry", Level.WARN,
            "Lapsed session retry could not be destroyed, and is tried again at the next interval: "
                    + "Refused\\[code=not_leader, message=Session lapse refused\\]"),


    /** Expiry logs just the submission failure's message, without its throwable. */
    ACL_EXPIRY_SUBMISSION_WARNING("dev.mars.qraft.server.acl.AclTokenExpiry", Level.WARN,
            "Expired ACL tokens could not be deleted, and are tried again at the next interval: "
                    + "First ACL expiry submission unavailable"),

    /** The pending batch is refused after the old leadership ends. */
    ACL_EXPIRY_BATCH_REFUSED("dev.mars.qraft.server.acl.AclTokenExpiry", Level.WARN,
            "Expired ACL tokens could not be deleted, and are tried again at the next interval: "
                    + "Refused\\[code=not_leader, message=Old ACL expiry batch refused\\]"),

    /** The token file was replaced, but the test directory cannot be synced. */
    CLIENT_TOKEN_SYNC_FAILURE("dev.mars.qraft.client.service.LocalClientRoutes", Level.ERROR,
            "The default token was replaced but directory sync failed: "
                    + "dev\\.mars\\.qraft\\.common\\.storage\\.DurableFile\\$PublishedFileException: "
                    + "File replaced, but directory sync failed and durability is uncertain"),

    /** The service file was replaced, but the test directory cannot be synced. */
    CLIENT_REGISTRATION_SYNC_FAILURE("dev.mars.qraft.client.service.LocalRegistrationRoutes", Level.ERROR,
            "A registration changed but directory sync failed: "
                    + "dev\\.mars\\.qraft\\.common\\.storage\\.DurableFile\\$PublishedFileException: "
                    + "File replaced, but directory sync failed and durability is uncertain"),

    /** A test takes the name of the client's temporary file, so a local API registration cannot be kept. */
    CLIENT_REGISTRATION_NOT_KEPT("dev.mars.qraft.client.service.LocalRegistrationRoutes", Level.ERROR,
            "A registration could not be kept in the data directory: java\\.nio\\.file\\.\\w+: .*registrations\\.json\\.tmp.*"),

    /** Bootstrap refuses a peer whose advertised server list disagrees with the local list. */
    BOOTSTRAP_SERVER_LISTS_DISAGREE("dev.mars.qraft.raft.ClusterBootstrap", Level.ERROR,
            "Bootstrap refused: \\S+ answers as \\S+ and lists \\[.*], but this server lists \\[.*]"),

    /** A second WAL writer is deliberately opened against a directory whose lock is already held. */
    WAL_DIRECTORY_ALREADY_LOCKED("dev.mars.raftlog.storage.FileRaftStorage", Level.ERROR,
            "Cannot acquire exclusive lock at .*[\\\\/]raft\\.lock:"
                    + " (?:lock already held in this JVM|another process holds the lock)"),

    /** A single write into the test's full tmpfs fails in the WAL, fences the sequencer and fails the proposal. */
    WAL_DISK_FULL("dev.mars.raftlog.storage.FileRaftStorage", Level.ERROR,
            "Failed to append entries \\[(\\d+)-\\1] at /app/data: No space left on device", null,
            "java\\.io\\.IOException: No space left on device"),

    /** The sequencer fences after the isolated disk runs out of space. */
    WAL_DISK_FULL_FENCE("dev.mars.qraft.raft.RaftTransitionSequencer", Level.ERROR,
            "Raft transition sequencer fenced: dev\\.mars\\.raftlog\\.storage\\.FileRaftStorage\\$StorageException:"
                    + " Failed to append entries", null,
            "dev\\.mars\\.raftlog\\.storage\\.FileRaftStorage\\$StorageException: Failed to append entries"),

    /** The leader cannot confirm the in-flight proposal on a full disk. */
    WAL_DISK_FULL_PROPOSAL("dev.mars.qraft.raft.RaftNode", Level.ERROR,
            "Failed to persist command to WAL: Failed to append entries", null,
            "dev\\.mars\\.raftlog\\.storage\\.FileRaftStorage\\$StorageException: Failed to append entries"),

    /** A test corrupts a complete, acknowledged WAL record and verifies that replay fences the storage. */
    WAL_AMBIGUOUS_CORRUPTION("dev.mars.raftlog.storage.FileRaftStorage", Level.ERROR,
            "WAL contains ambiguous corruption: WAL .*[\\\\/]raft\\.log is corrupt at byte \\d+ of \\d+;"
                    + " \\d+ entries precede the damage\\. Not repaired: restore this node from its peers\\."
                    + " Storage instance is now fenced; close it and open a fresh instance"),

    /** A best-effort hook is deliberately left incomplete past its test's shutdown deadline. */
    BEST_EFFORT_SHUTDOWN_HOOK_TIMEOUT("dev.mars.qraft.server.lifecycle.ShutdownCoordinator", Level.ERROR,
            "Best-effort shutdown hook 'slow' timed out at the end of the 50 ms the drain may take"),

    /** A critical hook is deliberately left incomplete, producing its hook and overall-shutdown errors. */
    CRITICAL_SHUTDOWN_HOOK_TIMEOUT("dev.mars.qraft.server.lifecycle.ShutdownCoordinator", Level.ERROR,
            "(?:Critical shutdown hook 'node-stop' timed out at the end of the 50 ms the shutdown may take"
                    + "|Shutdown failed before resources could be closed safely: null)"),

    /**
     * A best-effort hook is left incomplete until it has spent the whole shutdown timeout, so the critical hook after
     * it has no time left, producing both timeouts and the overall-shutdown error (defects before release, item 2).
     */
    SHUTDOWN_TIMEOUT_SPENT("dev.mars.qraft.server.lifecycle.ShutdownCoordinator", Level.ERROR,
            "(?:Best-effort shutdown hook 'slow-service' timed out at the end of the 300 ms the shutdown may take"
                    + "|Critical shutdown hook 'node-stop' timed out: the 300 ms the shutdown may take were spent "
                    + "before it ran"
                    + "|Shutdown failed before resources could be closed safely: null)"),

    /** A drain hook is left incomplete until it has spent the whole drain timeout, leaving the next none. */
    DRAIN_TIMEOUT_SPENT("dev.mars.qraft.server.lifecycle.ShutdownCoordinator", Level.ERROR,
            "(?:Best-effort shutdown hook 'first-drain' timed out at the end of the 300 ms the drain may take"
                    + "|Best-effort shutdown hook 'second-drain' timed out: the 300 ms the drain may take were spent "
                    + "before it ran)"),

    /** Recovery refuses legacy Raft state that has no recorded cluster configuration. */
    RAFT_STATE_WITHOUT_CONFIGURATION("dev.mars.qraft.raft.RaftNode", Level.ERROR,
            "Failed to recover Raft state from storage: Node \\S+ holds Raft state but no cluster configuration:"
                    + " the data predates configurations in the log and is not upgraded; start it on an empty"
                    + " data directory"),

    /** Recovery refuses a log that is compacted further than the published snapshot reaches. */
    RAFT_RECOVERY_SNAPSHOT_MISSING("dev.mars.qraft.raft.RaftNode", Level.ERROR,
            "(?:Recovery failed|Failed to recover Raft state from storage): Node \\S+ cannot recover: its log is"
                    + " compacted through index \\d+ but its published snapshot reaches only index \\d+;"
                    + " a published snapshot is missing or older than the log\\. Preserve the storage directory"
                    + " for diagnosis and restore this node from its peers"),

    /** Valid snapshot framing around an unreadable application payload. */
    INVALID_INSTALLED_STATE("dev.mars.qraft.raft.RaftNode", Level.ERROR,
            "Failed to publish installed snapshot: Failed to restore server snapshot",
            null, "java\\.lang\\.IllegalStateException: Failed to restore server snapshot"),

    /** Recovery and startup each report the published snapshot whose payload the test damaged. */
    RAFT_RECOVERY_SNAPSHOT_CRC_MISMATCH("dev.mars.qraft.raft.RaftNode", Level.ERROR,
            "(?:Recovery failed|Failed to recover Raft state from storage): Corrupt snapshot\\.dat: CRC mismatch",
            null, "java\\.io\\.IOException: Corrupt snapshot\\.dat: CRC mismatch"),

    /** A follower refuses an append that would overwrite an entry it has already committed. */
    COMMITTED_ENTRY_REPLACEMENT("dev.mars.qraft.raft.RaftNode", Level.ERROR,
            "Refusing AppendEntries from leader \\S+: it would replace the committed entry at index \\d+"
                    + " \\(commit index \\d+\\)"),

    /** A stopped or partitioned Raft peer is deliberately made unreachable. */
    RAFT_PEER_UNREACHABLE("dev.mars.qraft.raft.RaftNode", Level.ERROR,
            "(?:Raft peer \\S+ became unreachable during AppendEntries"
                    + "|Failed to retrieve (?:pre-)?vote from \\S+)"),

    /**
     * A stopped or disconnected Docker peer's name no longer resolves, or a peer whose container a start script
     * has not started yet has no name. gRPC reports each failed lookup as a warning whose message holds the
     * lookup's stack trace.
     */
    RAFT_PEER_NAME_UNRESOLVED("io.grpc.internal.ManagedChannelImpl", Level.WARN,
            "\\[Channel<\\d+>: \\((?<host>[^:)]+):\\d+\\)] Failed to resolve name\\."
                    + " status=Status\\{code=UNAVAILABLE, description=Unable to resolve host \\k<host>,"
                    + " cause=java\\.lang\\.RuntimeException: java\\.net\\.UnknownHostException: \\k<host>(?:: .+)?"),

    /**
     * A test runs {@code operator raft remove-peer} with a wrong operator token, and the command writes the
     * server's refusal to its error output. A command's output has no logger, so the Docker audit gives such a line
     * the command's class name.
     */
    RAFT_OPERATOR_TOKEN_REFUSED("dev.mars.qraft.runtime.RaftOperatorCommand", Level.ERROR,
            "Error 403: permission_denied: The operator token is missing or wrong"),

    /**
     * A test issues two removals at once, so the leader refuses the one that meets the other's uncommitted change,
     * and the command writes the refusal to its error output before the test repeats it.
     */
    RAFT_OPERATOR_CHANGE_IN_PROGRESS("dev.mars.qraft.runtime.RaftOperatorCommand", Level.ERROR,
            "Error 409: refused: A configuration change is already in progress at index \\d+"),

    /**
     * A test has a gRPC server prepare an accepted connection in the instant it stops: after it has released
     * its shared resources and before it has marked itself terminated. Netty closes the connection with this
     * warning.
     */
    GRPC_CONNECTION_ACCEPTED_AS_SERVER_STOPS("io.netty.channel.ChannelInitializer", Level.WARN,
            "Failed to initialize a channel\\. Closing: \\[id: 0x[0-9a-f]+, L:\\S+ [-!] R:\\S+]"),

    /**
     * A test kills a server while a peer is answering one of its calls, so the stream is gone by the time the
     * answer is written. Netty reports the answer it could not write as a warning carrying this exception; any
     * other stream error stays undeclared.
     */
    GRPC_ANSWER_TO_KILLED_PEER("io.grpc.netty.NettyServerHandler", Level.WARN, "Stream Error", null,
            "io\\.netty\\.handler\\.codec\\.http2\\.Http2Exception\\$StreamException:"
                    + " Stream closed before write could take place"),

    /**
     * A stopped Docker peer interrupts an in-progress snapshot transfer: the connection is refused, the peer's name no
     * longer resolves, or, for a killed container, whose network goes without resetting the connection, the leader's
     * channel finds the peer gone when its keepalive ping is not answered.
     */
    RAFT_SNAPSHOT_TRANSFER_INTERRUPTED("dev.mars.qraft.raft.RaftNode", Level.ERROR,
            "Failed to send InstallSnapshot chunk \\d+/\\d+ to \\S+: UNAVAILABLE:"
                    + " (?:io exception|Unable to resolve host \\S+|Keepalive failed\\. The connection is likely gone)"),

    /**
     * A partitioned Docker peer leaves a snapshot chunk unanswered, so the chunk fails at its deadline and the
     * transfer is tried again after a backoff. A stopped peer usually refuses the connection instead (see above); but a
     * chunk sent on the connection a just-stopped container left without a reset waits out its deadline the same way,
     * as DockerAdminUiFailoverBrowserTest saw on 2026-12-14.
     */
    RAFT_SNAPSHOT_CHUNK_UNANSWERED("dev.mars.qraft.raft.RaftNode", Level.ERROR,
            "Failed to send InstallSnapshot chunk \\d+/\\d+ to \\S+: DEADLINE_EXCEEDED:"
                    + " CallOptions deadline exceeded after \\d+\\.\\d+s\\. .+"),

    /** A test deliberately fences the transition sequencer and then exercises a rejected operation. */
    RAFT_FENCED_OPERATION("dev.mars.qraft.raft.RaftNode", Level.ERROR,
            "(?:Failed to persist command to WAL|AppendEntries failed during durable transition"
                    + "|Failed to establish leadership no-op for term \\d+):"
                    + " Raft transition sequencer is fenced"),

    /**
     * A test's state machine refuses to take a snapshot, so the snapshot fails before publication and the storage read
     * records it (HttpApiServerOperatorReadsTest, UI-3 task list, Phase 1).
     */
    RAFT_SNAPSHOT_REFUSED_BY_TEST("dev.mars.qraft.raft.RaftNode", Level.ERROR,
            "Snapshot failed: the test's state machine refuses to take a snapshot", null,
            "java\\.lang\\.IllegalStateException: the test's state machine refuses to take a snapshot"),

    /** A test fills the bounded transition queue and verifies that client admission is rejected. */
    RAFT_TRANSITION_QUEUE_FULL("dev.mars.qraft.raft.RaftNode", Level.ERROR,
            "Failed to persist command to WAL: Raft transition queue capacity \\d+ has been reached"),

    /** Startup propagates a deliberately corrupted WAL failure through both recovery log sites. */
    RAFT_RECOVERY_AMBIGUOUS_CORRUPTION("dev.mars.qraft.raft.RaftNode", Level.ERROR,
            "(?:Recovery failed|Failed to recover Raft state from storage): WAL .* is corrupt at byte \\d+ of \\d+;"
                    + " \\d+ entries precede the damage\\. Not repaired: restore this node from its peers\\."),

    /**
     * Startup refuses, through both recovery log sites, a WAL holding on purpose an entry whose command a newer server
     * wrote and this one cannot read.
     */
    RAFT_RECOVERY_UNKNOWN_COMMAND("dev.mars.qraft.raft.RaftNode", Level.ERROR,
            "(?:Recovery failed|Failed to recover Raft state from storage): .*Log entry holds a command this server"
                    + " does not know, in field \\d+ of RaftCommandMessage.*"),

    /** The pre-precision server cannot replay the candidate's first precise node registration. */
    SERVER_UNKNOWN_LOCK_TIME(QraftServerService.class.getName(), Level.ERROR,
            "Raft recovery failed; node remains live but unready and will not participate\\."
                    + " Preserve the node directory for diagnosis, then replace it from a healthy peer and restart:"
                    + " Log entry holds a command this server does not know, in field 11 of RaftCommandMessage:"
                    + " a newer server wrote it, so upgrade this server before it applies the entry"),

    /** Server startup reports that deliberately corrupted storage left the node live but fenced. */
    SERVER_RECOVERY_AMBIGUOUS_CORRUPTION(QraftServerService.class.getName(), Level.ERROR,
            "Raft recovery failed; node remains live but unready and will not participate\\."
                    + " Preserve the node directory for diagnosis, then replace it from a healthy peer and restart:"
                    + " WAL .* is corrupt at byte \\d+ of \\d+; \\d+ entries precede the damage\\."
                    + " Not repaired: restore this node from its peers\\."),

    /** Server startup logs a deliberate cross-process WAL lock conflict, then rethrows it uncaught. */
    SERVER_STORAGE_ALREADY_LOCKED(QraftServerService.class.getName(), Level.ERROR,
            "Failed to initialize Raft storage: (?<failure>Cannot acquire exclusive lock on WAL directory: .*\\."
                    + " Another process may be using this storage\\.)",
            "java\\.util\\.concurrent\\.CompletionException:"
                    + " dev\\.mars\\.raftlog\\.storage\\.FileRaftStorage\\$StorageException:"
                    + " (?<failure>Cannot acquire exclusive lock on WAL directory: .*\\."
                    + " Another process may be using this storage\\.)"),

    /** Used only by the tests of this package, which test the labelling and checks themselves. */
    SELF_TEST_INTENTIONAL_ERROR("dev.mars.qraft.testing.fault.selftest", Level.ERROR,
            "Self-test intentional error \\d+");

    /** Whether a test injects the failure or arranges the situation that produces the error. */
    public enum Kind {
        INJECTED_FAILURE("INJECTED FAILURE", "injected by"),
        INTENTIONAL_ERROR("INTENTIONAL ERROR", "caused by");

        private final String title;
        private final String attribution;

        Kind(String title, String attribution) {
            this.title = title;
            this.attribution = attribution;
        }

        /** The label's opening words, for example {@code INJECTED FAILURE}. */
        public String title() {
            return title;
        }

        /** How the label names the test, for example {@code injected by}. */
        public String attribution() {
            return attribution;
        }
    }

    private final Kind kind;
    private final String loggerName;
    private final Level level;
    private final Pattern message;
    private final Pattern uncaughtException;
    private final Pattern exception;

    IntentionalErrorFixture() {
        this.kind = Kind.INJECTED_FAILURE;
        this.loggerName = null;
        this.level = null;
        this.message = null;
        this.uncaughtException = null;
        this.exception = null;
    }

    IntentionalErrorFixture(String loggerName, Level level, String messagePattern) {
        this(loggerName, level, messagePattern, null);
    }

    IntentionalErrorFixture(String loggerName, Level level, String messagePattern, String uncaughtExceptionPattern) {
        this(loggerName, level, messagePattern, uncaughtExceptionPattern, null);
    }

    /**
     * @param exceptionPattern the exception an event carries, as its trace's first line reads
     *     ({@code class: message}), or {@code null} when any exception will do
     */
    IntentionalErrorFixture(String loggerName, Level level, String messagePattern, String uncaughtExceptionPattern,
                            String exceptionPattern) {
        this.kind = Kind.INTENTIONAL_ERROR;
        this.loggerName = Objects.requireNonNull(loggerName, "loggerName");
        this.level = Objects.requireNonNull(level, "level");
        this.message = Pattern.compile(Objects.requireNonNull(messagePattern, "messagePattern"));
        this.uncaughtException = uncaughtExceptionPattern == null ? null : Pattern.compile(uncaughtExceptionPattern);
        this.exception = exceptionPattern == null ? null : Pattern.compile(exceptionPattern);
    }

    public Kind kind() {
        return kind;
    }

    /** The level an intentional error is logged at, or {@code null} for an injected failure. */
    Level level() {
        return level;
    }

    /**
     * Whether {@code event} is this intentional error: the same logger and level, and a formatted message that the
     * pattern matches completely. Always false for an injected failure, which is recognised by its exception.
     */
    boolean matches(ILoggingEvent event) {
        IThrowableProxy thrown = event.getThrowableProxy();
        return matches(event.getLoggerName(), event.getLevel(), event.getFormattedMessage(), thrown == null ? null
                : thrown.getMessage() == null ? thrown.getClassName() : thrown.getClassName() + ": " + thrown.getMessage());
    }

    /** Whether an externally captured log event without an exception has this intentional error's exact signature. */
    boolean matches(String eventLogger, Level eventLevel, String eventMessage) {
        return matches(eventLogger, eventLevel, eventMessage, null);
    }

    /**
     * Whether a log event has this intentional error's exact signature. {@code thrown} is the first line of the
     * exception the event carries ({@code class: message}, or empty when its trace has no such line), or
     * {@code null} when it carries none. An error that names an exception matches an event carrying any other
     * exception never, and an event carrying none on its message alone, as the capture reprints it.
     */
    boolean matches(String eventLogger, Level eventLevel, String eventMessage, String thrown) {
        return kind == Kind.INTENTIONAL_ERROR
                && loggerName.equals(eventLogger)
                && level.equals(eventLevel)
                && message.matcher(eventMessage).matches()
                && (exception == null || thrown == null || exception.matcher(thrown).matches());
    }

    /** Matches an uncaught rethrow only when its exact failure was already reported by this intentional error. */
    boolean matchesUncaughtException(String exceptionDescription, String reportedMessage) {
        if (uncaughtException == null) return false;
        var exceptionMatch = uncaughtException.matcher(exceptionDescription);
        var reportedMatch = message.matcher(reportedMessage);
        return exceptionMatch.matches() && reportedMatch.matches()
                && exceptionMatch.group("failure").equals(reportedMatch.group("failure"));
    }
}
