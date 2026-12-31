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

import dev.mars.qraft.testing.LogCapturesHelper;
import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.netty.handler.codec.http2.Http2Error;
import io.netty.handler.codec.http2.Http2Exception;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests the Docker log audit without requiring Docker.
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2026-10-06
 * @version 1.0
 */
class DockerLogCaptureTest {
    @org.junit.jupiter.api.Test
    void outputAfterTheAuditWindowCannotBeSilentlyDiscarded() {
        var failure = org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
                () -> DockerLogCaptureHelper.capture("stopped-server", "server-final",
                        "2026-12-31 10:00:00.000 [shutdown] ERROR dev.mars.qraft.raft.RaftNode - final sync failed"));
        assertTrue(failure.getMessage().contains("server-final"), failure::getMessage);
    }

    private static final String TEMPO_WAL_ERROR = "ts=2026-10-13T10:54:54.903704224Z caller=dedupe.go:112"
            + " tenant=single-tenant component=remote level=error remote_name=5c925e"
            + " url=http://prometheus:9090/api/v1/write msg=\"error tailing WAL\""
            + " err=\"failed to find segment for index\"\n";
    private static final String TEMPO_WAL_RECOVERED = "ts=2026-10-13T10:55:14.903724947Z caller=dedupe.go:112"
            + " tenant=single-tenant component=remote level=info remote_name=5c925e"
            + " url=http://prometheus:9090/api/v1/write msg=\"Done replaying WAL\" duration=15s\n";

    @Test
    void nativeErrorFormatsFailWithoutAnExplicitDeclaration() {
        String output = TEMPO_WAL_ERROR + TEMPO_WAL_RECOVERED
                + "level=error msg=\"another native error\"\n"
                + "2026-10-13T10:55:15Z\terror\texporter failed\n";
        DockerLogCaptureHelper.Audit audit = DockerLogCaptureHelper.audit(output, Set.of(), "DockerClass");
        assertEquals(3, audit.problems().size());
        assertEquals(output, audit.archivedOutput());
    }

    @Test
    void aSocatTransferErrorFailsTheAuditEvenAfterTheBrowserClosesItsSocket() {
        String eof = "2026/12/24 14:07:51 socat[11] N socket 1 (fd 6) is at EOF\n";
        String broken = "2026/12/24 14:07:51 socat[11] E write(6, 0x7fadaeb24000, 522): Broken pipe";
        String fatal = "2026/12/24 14:07:52 socat[12] F terminating";
        String output = eof + broken + "\n2026/12/24 14:07:51 socat[11] N exit(1)\n" + fatal + "\n";
        DockerLogCaptureHelper.Audit audit = DockerLogCaptureHelper.audit(output, Set.of(), "DockerClass");
        assertEquals(java.util.List.of("undeclared native container ERROR: " + broken,
                "undeclared native container ERROR: " + fatal), audit.problems());
        assertEquals(output, audit.archivedOutput());
    }

    @Test
    void declaredTempoStartupErrorIsFlaggedAndPreservedAfterMatchingRecovery() {
        DockerLogCaptureHelper.Audit audit = DockerLogCaptureHelper.audit(TEMPO_WAL_ERROR + TEMPO_WAL_RECOVERED,
                Set.of(IntentionalErrorFixture.TEMPO_METRICS_WAL_STARTUP), "DockerClass");
        assertTrue(audit.problems().isEmpty());
        assertEquals(1, audit.recognised().size());
        assertEquals(TEMPO_WAL_ERROR.replace("level=error ",
                "level=error *** INTENTIONAL ERROR: TEMPO_METRICS_WAL_STARTUP, caused by DockerClass *** ")
                + TEMPO_WAL_RECOVERED, audit.archivedOutput());
    }

    @Test
    void tempoStartupAllowanceRequiresOneErrorAndLaterRecoveryOfTheSameRemote() {
        for (String output : java.util.List.of(TEMPO_WAL_ERROR,
                TEMPO_WAL_ERROR + TEMPO_WAL_RECOVERED.replace("remote_name=5c925e", "remote_name=other"),
                TEMPO_WAL_ERROR + TEMPO_WAL_RECOVERED.replace("tenant=single-tenant", "tenant=other"),
                TEMPO_WAL_ERROR + TEMPO_WAL_RECOVERED.replace("/api/v1/write", "/another-endpoint"),
                TEMPO_WAL_RECOVERED + TEMPO_WAL_ERROR,
                TEMPO_WAL_ERROR + TEMPO_WAL_ERROR + TEMPO_WAL_RECOVERED)) {
            DockerLogCaptureHelper.Audit audit = DockerLogCaptureHelper.audit(output,
                    Set.of(IntentionalErrorFixture.TEMPO_METRICS_WAL_STARTUP), "DockerClass");
            assertTrue(!audit.problems().isEmpty(), output);
            assertEquals(output, audit.archivedOutput(), "an invalid allowance must not label the error");
        }
    }

    @Test
    void classCaptureFlagsAndReprintsTheRecoveredTempoError() throws Exception {
        DockerLogCaptureHelper.beginClass("RecoveredTempoDockerClass",
                Set.of(IntentionalErrorFixture.TEMPO_METRICS_WAL_STARTUP));
        DockerLogCaptureHelper.capture("tempo-startup-source", "tempo", TEMPO_WAL_ERROR + TEMPO_WAL_RECOVERED);
        assertTrue(DockerLogCaptureHelper.finishClass(directory).isEmpty());
        assertEquals(TEMPO_WAL_ERROR.replace("level=error ",
                "level=error *** INTENTIONAL ERROR: TEMPO_METRICS_WAL_STARTUP, caused by RecoveredTempoDockerClass *** ")
                + TEMPO_WAL_RECOVERED, Files.readString(directory.resolve("RecoveredTempoDockerClass/tempo.log")));
    }

    private static final String LOCK_FAILURE = "Cannot acquire exclusive lock on WAL directory: /app/data."
            + " Another process may be using this storage.";
    private static final String SERVER_LOCK_ERROR = "2026-10-06 14:00:00.000 [wal-executor] ERROR "
            + "dev.mars.qraft.server.QraftServerService - Failed to initialize Raft storage: " + LOCK_FAILURE;
    private static final String UNCAUGHT_LOCK_FAILURE = "Exception in thread \"main\" "
            + "java.util.concurrent.CompletionException: dev.mars.raftlog.storage.FileRaftStorage$StorageException: "
            + LOCK_FAILURE;
    private static final String UNRESOLVED_PEER = "2026-10-10 06:03:32.783 [grpc-default-executor-2] WARN  "
            + "io.grpc.internal.ManagedChannelImpl - [Channel<10>: (server3:9080)] Failed to resolve name. "
            + "status=Status{code=UNAVAILABLE, description=Unable to resolve host server3, "
            + "cause=java.lang.RuntimeException: java.net.UnknownHostException: server3: Try again";
    private static final String LOOKUP_TRACE =
            "\n\tat io.grpc.internal.DnsNameResolver.resolveAddresses(DnsNameResolver.java:224)"
            + "\nCaused by: java.net.UnknownHostException: server3: Try again"
            + "\n\tat java.base/java.net.Inet6AddressImpl.lookupAllHostAddr(Native Method)"
            + "\n\t... 5 more\n}\n";

    @TempDir
    Path directory;

    @Test
    void declaredContainerErrorIsRecognisedAndAnExceptionContinuationIsNotASecondEvent() {
        String log = """
                2026-10-06 14:00:00.000 [qraft-state-loop] ERROR dev.mars.qraft.raft.RaftNode [n1] - Raft peer n2 became unreachable during AppendEntries
                java.net.ConnectException: connection refused
                \tat example.Trace.call(Trace.java:1)
                """;

        DockerLogCaptureHelper.Audit audit = DockerLogCaptureHelper.audit(
                log, Set.of(IntentionalErrorFixture.RAFT_PEER_UNREACHABLE));

        assertEquals(1, audit.recognised().size());
        assertEquals(IntentionalErrorFixture.RAFT_PEER_UNREACHABLE, audit.recognised().getFirst().error());
        assertTrue(audit.problems().isEmpty());
    }

    @Test
    void archivesFlagDeclaredErrorsAndPreserveOtherLinesAndStackTraces() {
        String prefix = "2026-10-06 14:00:00.000 [qraft-state-loop] ERROR "
                + "dev.mars.qraft.raft.RaftNode [n1] [LEADER] [term=2] - ";
        String message = "Raft peer n2 became unreachable during AppendEntries";
        String continuation = "\r\njava.net.ConnectException: connection refused\r\n"
                + "\tat example.Trace.call(Trace.java:1)\r\n";
        String unexpected = "2026-10-06 14:00:01.000 [main] ERROR example.Container - unexpected failure\n";
        String info = "2026-10-06 14:00:02.000 [main] INFO  example.Container - stopping\n";
        String unparseable = "12:00:00 | ERROR | runtime failed before Logback started";
        DockerLogCaptureHelper.Audit audit = DockerLogCaptureHelper.audit(
                prefix + message + continuation + unexpected + info + unparseable,
                Set.of(IntentionalErrorFixture.RAFT_PEER_UNREACHABLE), "DockerClass");

        assertEquals(prefix.replace("ERROR ", "ERROR *** INTENTIONAL ERROR: RAFT_PEER_UNREACHABLE, "
                        + "caused by DockerClass *** ")
                + message + continuation + unexpected + info + unparseable, audit.archivedOutput());
        assertEquals(1, audit.recognised().size());
        assertEquals(2, audit.problems().size());
        assertTrue(audit.problems().getFirst().startsWith("undeclared container "));
        assertTrue(audit.problems().getLast().startsWith("unparseable container ERROR: "));
    }

    @Test
    void archiveLabellingPreservesAnsiSequencesWithoutLosingTheIntentionalFlag() {
        String line = "2026-10-06 14:00:00.000 [main] \u001B[31mERROR\u001B[0m "
                + "dev.mars.qraft.raft.RaftNode - "
                + "Raft peer n2 became unreachable during AppendEntries\n";
        DockerLogCaptureHelper.Audit audit = DockerLogCaptureHelper.audit(line,
                Set.of(IntentionalErrorFixture.RAFT_PEER_UNREACHABLE), "DockerClass");
        assertTrue(audit.problems().isEmpty());
        assertEquals(line.replace("\u001B[0m ", "\u001B[0m *** INTENTIONAL ERROR: RAFT_PEER_UNREACHABLE, "
                + "caused by DockerClass *** "), audit.archivedOutput());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void aShutdownOnlyFailureFailsTheAuditAndRetainsItsTrace(boolean drainedEarlier) throws Exception {
        String source = "final-sync-" + drainedEarlier;
        String ready = "2026-12-31 10:00:00.000 [main] INFO example.Container - ready\n";
        String error = "2026-12-31 10:00:05.000 [shutdown] ERROR example.Container - final sync failed " + source;
        String complete = ready + error + "\njava.io.IOException: final sync " + source
                + "\n\tat example.Container.sync(Container.java:41)\n";
        DockerLogCaptureHelper.beginClass("ShutdownDockerClass", Set.of());
        if (drainedEarlier) DockerLogCaptureHelper.capture(source, "server", ready);
        DockerLogCaptureHelper.capture(source, "server", complete);
        var violations = DockerLogCaptureHelper.finishClass(directory);
        assertTrue(violations.contains("server: undeclared container " + error), violations::toString);
        assertEquals(complete, Files.readString(directory.resolve("ShutdownDockerClass/server.log")));
    }

    @Test
    void onlyFailedVotesToTheDeliberatelyStoppedLeaderAreAttributed() throws Exception {
        String log = "2026-12-31 09:05:20.018 [qraft-state-loop] ERROR dev.mars.qraft.raft.RaftNode [server1] "
                + "[FOLLOWER/1] [AppendEntries] - ";
        String election = log + "Failed to retrieve pre-vote from server3\n"
                + log + "Failed to retrieve vote from server3\n";
        String otherPeer = log + "Failed to retrieve vote from server2";
        DockerLogCaptureHelper.beginClass("StoppedVoterDockerClass", Set.of());
        DockerLogCaptureHelper.expectVotesToStoppedLeader("server3");
        DockerLogCaptureHelper.capture("voter-failure", "server1", election + otherPeer + "\n");
        assertEquals(java.util.List.of("server1: undeclared container " + otherPeer),
                DockerLogCaptureHelper.finishClass(directory));
        String label = "*** INTENTIONAL ERROR: RAFT_PEER_UNREACHABLE, caused by StoppedVoterDockerClass *** ";
        assertEquals(election.replace("ERROR ", "ERROR " + label) + otherPeer + "\n",
                Files.readString(directory.resolve("StoppedVoterDockerClass/server1.log")));
    }

    @Test
    void anUndeclaredErrorIsArchivedUnflaggedAndFailsTheClassAudit() throws Exception {
        String error = "2026-10-06 14:00:00.000 [main] ERROR example.Container - unexpected failure\n";
        DockerLogCaptureHelper.beginClass("UnexpectedDockerClass", Set.of());
        DockerLogCaptureHelper.capture("unexpected-container", "server1", error);
        assertEquals(java.util.List.of("server1: undeclared container " + error.stripTrailing()),
                DockerLogCaptureHelper.finishClass(directory));
        assertEquals(error, Files.readString(directory.resolve("UnexpectedDockerClass/server1.log")));
    }

    @Test
    void undeclaredContainerErrorIsReportedWithItsOriginalLine() {
        String line = "2026-10-06 14:00:00.000 [main] ERROR example.Container - unexpected failure";

        DockerLogCaptureHelper.Audit audit = DockerLogCaptureHelper.audit(line, Set.of());

        assertTrue(audit.recognised().isEmpty());
        assertEquals(java.util.List.of("undeclared container " + line), audit.problems());
    }

    @Test
    void aCommandLineErrorFailsWithoutADeclaration() {
        String output = "Error 403: permission_denied: The operator token is missing or wrong\n";

        DockerLogCaptureHelper.Audit audit = DockerLogCaptureHelper.audit(output, Set.of(), "DockerClass");

        assertTrue(audit.recognised().isEmpty());
        assertEquals(java.util.List.of("undeclared command-line error: " + output.stripTrailing()), audit.problems());
        assertEquals(output, audit.archivedOutput());
    }

    @Test
    void aDeclaredCommandLineErrorIsFlaggedAndRecognisedUnderTheCommandsName() {
        String refused = "Error 403: permission_denied: The operator token is missing or wrong\n";
        String removed = "Removed server1 (18496cd9-6902-4627-a1c7-6a5e08491a68)\n";

        DockerLogCaptureHelper.Audit audit = DockerLogCaptureHelper.audit(refused + removed,
                Set.of(IntentionalErrorFixture.RAFT_OPERATOR_TOKEN_REFUSED), "DockerClass");

        assertTrue(audit.problems().isEmpty(), audit.problems().toString());
        assertEquals(1, audit.recognised().size());
        assertEquals("dev.mars.qraft.runtime.RaftOperatorCommand", audit.recognised().getFirst().logger());
        assertEquals("*** INTENTIONAL ERROR: RAFT_OPERATOR_TOKEN_REFUSED, caused by DockerClass *** " + refused
                + removed, audit.archivedOutput());
    }

    private static final String GRAFANA_LOCK_RETRY = "logger=sqlstore.transactions t=2026-11-07T07:53:15.763442549Z"
            + " level=info msg=\"Database locked, sleeping then retrying\" error=\"database is locked\" retry=0"
            + " code=\"database is locked\"\n";
    private static final String LOKI_NO_ERROR = "level=info ts=2026-11-07T07:53:39.943315499Z caller=manager.go:85"
            + " component=tsdb-manager msg=\"loaded leftover local indices\" err=null successful=true\n";

    @Test
    void anErrorFieldOnAContainerLineBelowErrorLevelFailsWithoutADeclaration() {
        DockerLogCaptureHelper.Audit audit = DockerLogCaptureHelper.audit(GRAFANA_LOCK_RETRY + LOKI_NO_ERROR,
                Set.of(), "DockerClass");

        assertEquals(1, audit.problems().size(), audit.problems().toString());
        assertTrue(audit.problems().getFirst().contains("Database locked"), "err=null is no error");
    }

    @Test
    void aDeclaredGrafanaLockRetryIsFlaggedAfterItsLevel() {
        DockerLogCaptureHelper.Audit audit = DockerLogCaptureHelper.audit(GRAFANA_LOCK_RETRY,
                Set.of(IntentionalErrorFixture.GRAFANA_SQLITE_LOCK_RETRY), "DockerClass");

        assertTrue(audit.problems().isEmpty(), audit.problems().toString());
        assertEquals(1, audit.recognised().size());
        assertEquals(GRAFANA_LOCK_RETRY.replace("level=info ",
                "level=info *** INTENTIONAL ERROR: GRAFANA_SQLITE_LOCK_RETRY, caused by DockerClass *** "),
                audit.archivedOutput());
    }

    @Test
    void aDeclaredGrafanaLockRetryCannotExcuseAnotherErrorField() {
        String other = "logger=sqlstore t=2026-11-07T07:53:15Z level=info msg=\"Migration failed\""
                + " error=\"no such table\"\n";
        DockerLogCaptureHelper.Audit audit = DockerLogCaptureHelper.audit(other,
                Set.of(IntentionalErrorFixture.GRAFANA_SQLITE_LOCK_RETRY), "DockerClass");

        assertTrue(audit.recognised().isEmpty());
        assertEquals(1, audit.problems().size());
        assertEquals(other, audit.archivedOutput());
    }

    @Test
    void aRemovalRefusedForAChangeInProgressMatchesAtAnyIndex() {
        DockerLogCaptureHelper.Audit audit = DockerLogCaptureHelper.audit(
                "Error 409: refused: A configuration change is already in progress at index 79\n",
                Set.of(IntentionalErrorFixture.RAFT_OPERATOR_CHANGE_IN_PROGRESS), "DockerClass");

        assertTrue(audit.problems().isEmpty(), audit.problems().toString());
        assertEquals(1, audit.recognised().size());
    }

    @Test
    void aDeclaredCommandLineErrorCannotExcuseAnother() {
        DockerLogCaptureHelper.Audit audit = DockerLogCaptureHelper.audit(
                "Error 404: peer_not_found: No server is named server9\n",
                Set.of(IntentionalErrorFixture.RAFT_OPERATOR_TOKEN_REFUSED), "DockerClass");

        assertTrue(audit.recognised().isEmpty());
        assertEquals(1, audit.problems().size());
    }

    @Test
    void anErrorShapedLineThatCannotBeParsedIsNeverSilentlyIgnored() {
        DockerLogCaptureHelper.Audit audit = DockerLogCaptureHelper.audit(
                "12:00:00 | ERROR | runtime failed before Logback started", Set.of());

        assertEquals(1, audit.problems().size());
        assertTrue(audit.problems().getFirst().contains("unparseable container ERROR"));
    }

    @Test
    void theDeclaredLockConflictRethrownAfterCleanupIsFlaggedWithItsStackTracePreserved() {
        String cleanup = "2026-10-06 14:00:01.000 [main] INFO  "
                + "dev.mars.qraft.server.QraftServerService - QraftServerService stopped successfully (immediate)";
        String trace = "\r\n\tat java.base/java.util.concurrent.CompletableFuture.encodeThrowable(Unknown Source)"
                + "\r\nCaused by: dev.mars.raftlog.storage.FileRaftStorage$StorageException: " + LOCK_FAILURE
                + "\r\n\tat dev.mars.raftlog.storage.FileRaftStorage.acquireExclusiveLock(FileRaftStorage.java:1879)\r\n";
        String output = SERVER_LOCK_ERROR + "\r\n" + cleanup + "\r\n" + UNCAUGHT_LOCK_FAILURE + trace;

        DockerLogCaptureHelper.Audit audit = DockerLogCaptureHelper.audit(output,
                Set.of(IntentionalErrorFixture.SERVER_STORAGE_ALREADY_LOCKED), "LockConflictDockerClass");

        String label = "*** INTENTIONAL ERROR: SERVER_STORAGE_ALREADY_LOCKED, caused by LockConflictDockerClass *** ";
        assertTrue(audit.problems().isEmpty(), audit.problems().toString());
        assertEquals(1, audit.recognised().size(), "the uncaught rethrow must not replay the same error twice");
        assertEquals(SERVER_LOCK_ERROR.replace("ERROR ", "ERROR " + label)
                + "\r\n" + cleanup + "\r\n"
                + UNCAUGHT_LOCK_FAILURE.replace("Exception in thread \"main\" ", "Exception in thread \"main\" " + label)
                + trace, audit.archivedOutput());
    }

    @Test
    void anUncaughtExceptionOrErrorWithoutAnErrorLogIsStillAProblem() {
        for (String line : java.util.List.of(
                "Exception in thread \"worker\" java.lang.NullPointerException: unexpected failure",
                "Exception in thread \"main\" java.lang.AssertionError: unexpected failure")) {
            DockerLogCaptureHelper.Audit audit = DockerLogCaptureHelper.audit(line, Set.of(), "DockerClass");
            assertEquals(java.util.List.of("undeclared container uncaught exception: " + line), audit.problems());
            assertTrue(audit.recognised().isEmpty());
            assertEquals(line, audit.archivedOutput());
        }
    }

    @Test
    void anUncaughtLockFailureNeedsADeclaredMatchingError() {
        DockerLogCaptureHelper.Audit undeclared = DockerLogCaptureHelper.audit(
                SERVER_LOCK_ERROR + "\n" + UNCAUGHT_LOCK_FAILURE, Set.of(), "DockerClass");
        assertEquals(2, undeclared.problems().size());
        assertEquals(SERVER_LOCK_ERROR + "\n" + UNCAUGHT_LOCK_FAILURE, undeclared.archivedOutput());

        DockerLogCaptureHelper.Audit unmatched = DockerLogCaptureHelper.audit(UNCAUGHT_LOCK_FAILURE,
                Set.of(IntentionalErrorFixture.SERVER_STORAGE_ALREADY_LOCKED), "DockerClass");
        assertEquals(java.util.List.of("undeclared container uncaught exception: " + UNCAUGHT_LOCK_FAILURE),
                unmatched.problems());
        assertEquals(UNCAUGHT_LOCK_FAILURE, unmatched.archivedOutput());
    }

    @Test
    void anUncaughtRethrowBeforeItsErrorIsFlaggedWithoutReorderingTheOutput() {
        String output = UNCAUGHT_LOCK_FAILURE + "\r\n" + SERVER_LOCK_ERROR + "\r\n";
        DockerLogCaptureHelper.Audit audit = DockerLogCaptureHelper.audit(output,
                Set.of(IntentionalErrorFixture.SERVER_STORAGE_ALREADY_LOCKED), "DockerClass");
        String label = "*** INTENTIONAL ERROR: SERVER_STORAGE_ALREADY_LOCKED, caused by DockerClass *** ";

        assertEquals(java.util.List.of(), audit.problems());
        assertEquals(1, audit.recognised().size());
        assertEquals(UNCAUGHT_LOCK_FAILURE.replace("Exception in thread \"main\" ",
                        "Exception in thread \"main\" " + label) + "\r\n"
                        + SERVER_LOCK_ERROR.replace("ERROR ", "ERROR " + label) + "\r\n",
                audit.archivedOutput());
    }

    @Test
    void prefixedUncaughtExceptionsCannotEscapeTheAudit() {
        for (String prefix : java.util.List.of("server1 | ", "2026-10-08T16:00:00Z ",
                "server1 | 2026-10-08T16:00:00Z ")) {
            String line = prefix + "Exception in thread \"main\" java.lang.AssertionError: unexpected failure";
            DockerLogCaptureHelper.Audit audit = DockerLogCaptureHelper.audit(line, Set.of(), "DockerClass");
            assertEquals(java.util.List.of("undeclared container uncaught exception: " + line), audit.problems());
            assertEquals(line, audit.archivedOutput());

            String malformed = prefix + "Exception in thread main java.lang.AssertionError: missing quotes";
            assertEquals(java.util.List.of("unparseable container uncaught exception: " + malformed),
                    DockerLogCaptureHelper.audit(malformed, Set.of(), "DockerClass").problems());
        }
    }

    @Test
    void aPrefixedDeclaredRethrowKeepsItsPrefixAndStackTrace() {
        String header = "server1 | 2026-10-08T16:00:00Z " + UNCAUGHT_LOCK_FAILURE;
        String trace = "\nserver1 | \tat example.Trace.call(Trace.java:1)\n";
        DockerLogCaptureHelper.Audit audit = DockerLogCaptureHelper.audit(
                SERVER_LOCK_ERROR + "\n" + header + trace,
                Set.of(IntentionalErrorFixture.SERVER_STORAGE_ALREADY_LOCKED), "DockerClass");
        String label = "*** INTENTIONAL ERROR: SERVER_STORAGE_ALREADY_LOCKED, caused by DockerClass *** ";

        assertEquals(java.util.List.of(), audit.problems());
        assertEquals(SERVER_LOCK_ERROR.replace("ERROR ", "ERROR " + label) + "\n"
                        + header.replace("Exception in thread \"main\" ", "Exception in thread \"main\" " + label)
                        + trace, audit.archivedOutput());
    }

    @Test
    void aRethrowMatchesAnErrorPreviouslyDrainedFromTheSameSource() throws Exception {
        Set<IntentionalErrorFixture> expected = Set.of(IntentionalErrorFixture.SERVER_STORAGE_ALREADY_LOCKED);
        String source = "split-lock-rethrow-container";
        DockerLogCaptureHelper.beginClass("FirstDrainDockerClass", expected);
        DockerLogCaptureHelper.capture(source, "lock-contender", SERVER_LOCK_ERROR + "\n");
        assertEquals(java.util.List.of(), DockerLogCaptureHelper.finishClass(directory));

        DockerLogCaptureHelper.beginClass("SecondDrainDockerClass", expected);
        DockerLogCaptureHelper.capture(source, "lock-contender",
                SERVER_LOCK_ERROR + "\n" + UNCAUGHT_LOCK_FAILURE + "\n");
        assertEquals(java.util.List.of(), DockerLogCaptureHelper.finishClass(directory));

        String label = "*** INTENTIONAL ERROR: SERVER_STORAGE_ALREADY_LOCKED, caused by SecondDrainDockerClass *** ";
        assertEquals(UNCAUGHT_LOCK_FAILURE.replace("Exception in thread \"main\" ",
                        "Exception in thread \"main\" " + label) + "\n",
                Files.readString(directory.resolve("SecondDrainDockerClass/lock-contender.log")));
    }

    @Test
    void anErrorDrainedFromAnotherSourceCannotExcuseARethrow() throws Exception {
        Set<IntentionalErrorFixture> expected = Set.of(IntentionalErrorFixture.SERVER_STORAGE_ALREADY_LOCKED);
        DockerLogCaptureHelper.beginClass("OtherSourceFirstDrainDockerClass", expected);
        DockerLogCaptureHelper.capture("original-lock-container", "lock-contender", SERVER_LOCK_ERROR + "\n");
        assertEquals(java.util.List.of(), DockerLogCaptureHelper.finishClass(directory));

        DockerLogCaptureHelper.beginClass("OtherSourceRethrowDockerClass", expected);
        DockerLogCaptureHelper.capture("different-lock-container", "lock-contender", UNCAUGHT_LOCK_FAILURE + "\n");
        assertEquals(java.util.List.of("lock-contender: undeclared container uncaught exception: "
                        + UNCAUGHT_LOCK_FAILURE), DockerLogCaptureHelper.finishClass(directory));
        assertEquals(UNCAUGHT_LOCK_FAILURE + "\n",
                Files.readString(directory.resolve("OtherSourceRethrowDockerClass/lock-contender.log")));
    }

    @Test
    void aDeclaredLockErrorCannotExcuseAnUncaughtFailureWithAnotherCauseOrDirectory() {
        for (String line : java.util.List.of(
                UNCAUGHT_LOCK_FAILURE.replace("/app/data", "/app/other-data"),
                UNCAUGHT_LOCK_FAILURE.replace("FileRaftStorage$StorageException", "FileRaftStorage$OtherException"),
                UNCAUGHT_LOCK_FAILURE.replace("java.util.concurrent.CompletionException", "java.lang.IllegalStateException"),
                UNCAUGHT_LOCK_FAILURE + " and an unrelated failure",
                "Exception in thread \"main\" java.lang.NullPointerException: shutdown failed")) {
            DockerLogCaptureHelper.Audit audit = DockerLogCaptureHelper.audit(SERVER_LOCK_ERROR + "\n" + line,
                    Set.of(IntentionalErrorFixture.SERVER_STORAGE_ALREADY_LOCKED), "DockerClass");
            assertEquals(java.util.List.of("undeclared container uncaught exception: " + line), audit.problems());
            assertTrue(audit.archivedOutput().endsWith("\n" + line));
        }
    }

    @Test
    void aMalformedUncaughtExceptionHeaderIsNeverSilentlyIgnored() {
        for (String line : java.util.List.of(
                "Exception in thread main java.lang.NullPointerException: missing thread quotes",
                "Exception in thread")) {
            DockerLogCaptureHelper.Audit audit = DockerLogCaptureHelper.audit(line, Set.of(), "DockerClass");
            assertEquals(java.util.List.of("unparseable container uncaught exception: " + line), audit.problems());
            assertEquals(line, audit.archivedOutput());
        }
    }

    @Test
    void classCaptureArchivesTheDeclaredUncaughtLockExceptionWithItsFlag() throws Exception {
        String output = SERVER_LOCK_ERROR + "\n" + UNCAUGHT_LOCK_FAILURE + "\n";
        DockerLogCaptureHelper.beginClass("UncaughtLockDockerClass",
                Set.of(IntentionalErrorFixture.SERVER_STORAGE_ALREADY_LOCKED));
        DockerLogCaptureHelper.capture("lock-contender-container", "lock-contender", output);
        assertTrue(DockerLogCaptureHelper.finishClass(directory).isEmpty());

        String label = "*** INTENTIONAL ERROR: SERVER_STORAGE_ALREADY_LOCKED, caused by UncaughtLockDockerClass *** ";
        assertEquals(SERVER_LOCK_ERROR.replace("ERROR ", "ERROR " + label) + "\n"
                        + UNCAUGHT_LOCK_FAILURE.replace("Exception in thread \"main\" ", "Exception in thread \"main\" " + label)
                        + "\n",
                Files.readString(directory.resolve("UncaughtLockDockerClass/lock-contender.log")));
    }

    @Test
    void classCaptureArchivesAnUnexpectedUncaughtExceptionUnflaggedAndFailsItsAudit() throws Exception {
        String line = "Exception in thread \"main\" java.lang.NullPointerException: unexpected startup failure\n";
        DockerLogCaptureHelper.beginClass("UnexpectedUncaughtDockerClass", Set.of());
        DockerLogCaptureHelper.capture("unexpected-startup-container", "server1", line);
        assertEquals(java.util.List.of("server1: undeclared container uncaught exception: " + line.stripTrailing()),
                DockerLogCaptureHelper.finishClass(directory));
        assertEquals(line, Files.readString(directory.resolve("UnexpectedUncaughtDockerClass/server1.log")));
    }

    @Test
    void dockerRecoveryErrorsHaveNarrowIntentionalSignatures() {
        String log = """
                2026-10-06 14:00:00.000 [qraft-state-loop] ERROR dev.mars.qraft.raft.RaftNode [n1] - Failed to send InstallSnapshot chunk 1/1 to n2: UNAVAILABLE: io exception
                2026-10-06 14:00:02.000 [wal-executor] ERROR dev.mars.qraft.server.QraftServerService - Raft recovery failed; node remains live but unready and will not participate. Preserve the node directory for diagnosis, then replace it from a healthy peer and restart: WAL /app/data/raft.log is corrupt at byte 0 of 510; 0 entries precede the damage. Not repaired: restore this node from its peers.
                2026-10-06 14:00:03.000 [wal-executor] ERROR dev.mars.raftlog.storage.FileRaftStorage - Cannot acquire exclusive lock at /app/data/raft.lock: another process holds the lock
                2026-10-06 14:00:04.000 [main] ERROR dev.mars.qraft.server.QraftServerService - Failed to initialize Raft storage: Cannot acquire exclusive lock on WAL directory: /app/data. Another process may be using this storage.
                """;

        DockerLogCaptureHelper.Audit audit = DockerLogCaptureHelper.audit(log, Set.of(
                IntentionalErrorFixture.RAFT_SNAPSHOT_TRANSFER_INTERRUPTED,
                IntentionalErrorFixture.SERVER_RECOVERY_AMBIGUOUS_CORRUPTION,
                IntentionalErrorFixture.WAL_DIRECTORY_ALREADY_LOCKED,
                IntentionalErrorFixture.SERVER_STORAGE_ALREADY_LOCKED));

        assertEquals(4, audit.recognised().size());
        assertTrue(audit.problems().isEmpty());
    }

    @Test
    void aSnapshotToAKilledPeerWhoseConnectionFailsItsKeepaliveIsAnInterruptedTransfer() {
        // A killed container's network goes without resetting the connection, so the leader's channel learns that the
        // peer is gone when its keepalive ping times out, rather than from a refused connect or a name not resolved.
        String keepalive = "2026-11-08 11:14:19.619 [qraft-state-loop] ERROR dev.mars.qraft.raft.RaftNode [server3] "
                + "[LEADER/3] [5f4c42cb-a56e-41e7-812c-e817112f4b59] - Failed to send InstallSnapshot chunk 1/1 to server1: "
                + "UNAVAILABLE: Keepalive failed. The connection is likely gone";
        DockerLogCaptureHelper.Audit audit = DockerLogCaptureHelper.audit(keepalive + "\n",
                Set.of(IntentionalErrorFixture.RAFT_SNAPSHOT_TRANSFER_INTERRUPTED), "DockerClass");
        assertEquals(java.util.List.of(), audit.problems());
        assertEquals(1, audit.recognised().size());

        String otherReason = keepalive.replace("Keepalive failed. The connection is likely gone",
                "Channel shutdown invoked");
        assertEquals(java.util.List.of("undeclared container " + otherReason), DockerLogCaptureHelper.audit(otherReason
                + "\n", Set.of(IntentionalErrorFixture.RAFT_SNAPSHOT_TRANSFER_INTERRUPTED), "DockerClass").problems(),
                "another reason the transfer failed is not the killed peer's");
    }

    @Test
    void aFailedPreVoteRequestIsAnUnreachablePeerLikeAFailedVoteRequest() {
        String log = """
                2026-10-24 12:00:00.000 [qraft-state-loop] ERROR dev.mars.qraft.raft.RaftNode [n1] - Failed to retrieve pre-vote from n2
                2026-10-24 12:00:00.100 [qraft-state-loop] ERROR dev.mars.qraft.raft.RaftNode [n1] - Failed to retrieve vote from n2
                2026-10-24 12:00:00.200 [qraft-state-loop] ERROR dev.mars.qraft.raft.RaftNode [n1] - Failed to retrieve pre-vote
                """;

        DockerLogCaptureHelper.Audit audit = DockerLogCaptureHelper.audit(log,
                Set.of(IntentionalErrorFixture.RAFT_PEER_UNREACHABLE));

        assertEquals(2, audit.recognised().size(), "both requests name the peer they could not reach");
        assertEquals(1, audit.problems().size(), "a line that names no peer is not the declared error");
    }

    @Test
    void aDrainRefusalLoggedAsAnErrorIsAProblemNoDeclarationExcuses() {
        String log = """
                2026-10-24 12:15:50.470 [qraft-state-loop] ERROR dev.mars.qraft.raft.RaftNode [n1] - Failed to process InstallSnapshot response from n2: Raft transition sequencer is draining
                2026-10-24 12:15:50.480 [qraft-state-loop] ERROR dev.mars.qraft.raft.RaftNode [n1] - Failed to process vote response for election term 2: Raft transition sequencer is draining
                """;

        DockerLogCaptureHelper.Audit audit = DockerLogCaptureHelper.audit(log, Set.of(
                IntentionalErrorFixture.RAFT_SNAPSHOT_TRANSFER_INTERRUPTED, IntentionalErrorFixture.RAFT_PEER_UNREACHABLE));

        assertTrue(audit.recognised().isEmpty(), "a refusal at admission is logged at debug, so no error excuses it");
        assertEquals(2, audit.problems().size());
    }

    @Test
    void aDeclaredWarningThatCarriesAStackTraceIsFlaggedWithItsTracePreserved() {
        String cached = UNRESOLVED_PEER.replace(": Try again", "");
        String info = "2026-10-10 06:03:33.000 [main] INFO  example.Container - still serving\n";
        DockerLogCaptureHelper.Audit audit = DockerLogCaptureHelper.audit(
                UNRESOLVED_PEER + LOOKUP_TRACE + info + cached + LOOKUP_TRACE,
                Set.of(IntentionalErrorFixture.RAFT_PEER_NAME_UNRESOLVED), "DockerClass");

        String label = "*** INTENTIONAL ERROR: RAFT_PEER_NAME_UNRESOLVED, caused by DockerClass *** ";
        assertEquals(java.util.List.of(), audit.problems());
        assertEquals(2, audit.recognised().size());
        assertEquals(UNRESOLVED_PEER.replace("WARN  ", "WARN  " + label) + LOOKUP_TRACE + info
                + cached.replace("WARN  ", "WARN  " + label) + LOOKUP_TRACE, audit.archivedOutput());
    }

    @Test
    void anUndeclaredEventBelowErrorThatCarriesAStackTraceIsAProblem() {
        for (String level : java.util.List.of("WARN ", "INFO ", "DEBUG")) {
            String line = "2026-10-10 06:03:32.783 [worker] " + level + " example.Container - lookup failed";
            String output = line + "\njava.net.UnknownHostException: server3\n\tat example.Trace.call(Trace.java:1)\n";
            DockerLogCaptureHelper.Audit audit = DockerLogCaptureHelper.audit(output, Set.of(), "DockerClass");
            assertEquals(java.util.List.of("undeclared container event with a stack trace: " + line),
                    audit.problems());
            assertEquals(output, audit.archivedOutput());
            assertTrue(audit.recognised().isEmpty());
        }
        DockerLogCaptureHelper.Audit undeclared = DockerLogCaptureHelper.audit(UNRESOLVED_PEER + LOOKUP_TRACE,
                Set.of(IntentionalErrorFixture.RAFT_PEER_UNREACHABLE), "DockerClass");
        assertEquals(java.util.List.of("undeclared container event with a stack trace: " + UNRESOLVED_PEER),
                undeclared.problems());
        assertEquals(UNRESOLVED_PEER + LOOKUP_TRACE, undeclared.archivedOutput());
    }

    @Test
    void anEventBelowErrorWithoutAStackTraceIsNotAProblem() {
        String output = """
                2026-10-10 06:03:32.000 [qraft-state-loop] ERROR dev.mars.qraft.raft.RaftNode [n1] - Raft peer n2 became unreachable during AppendEntries
                java.net.ConnectException: connection refused
                \tat example.Trace.call(Trace.java:1)
                2026-10-10 06:03:32.500 [main] WARN  example.Container - retrying at the next interval
                2026-10-10 06:03:33.000 [main] INFO  example.Container - recovered at index 12 (term 3)
                """;

        DockerLogCaptureHelper.Audit audit = DockerLogCaptureHelper.audit(
                output, Set.of(IntentionalErrorFixture.RAFT_PEER_UNREACHABLE));

        assertEquals(java.util.List.of(), audit.problems());
        assertEquals(1, audit.recognised().size());
    }

    @Test
    void framesAfterAnUncaughtExceptionBelongToItEvenWhenDockerMergesAnEventIntoItsTrace() {
        String cleanup = "2026-10-06 14:00:01.000 [main] INFO  "
                + "dev.mars.qraft.server.QraftServerService - QraftServerService stopped successfully (immediate)";
        String output = SERVER_LOCK_ERROR + "\n" + UNCAUGHT_LOCK_FAILURE
                + "\n\tat java.base/java.util.concurrent.CompletableFuture.encodeThrowable(Unknown Source)\n"
                + cleanup
                + "\nCaused by: dev.mars.raftlog.storage.FileRaftStorage$StorageException: " + LOCK_FAILURE
                + "\n\tat dev.mars.raftlog.storage.FileRaftStorage.acquireExclusiveLock(FileRaftStorage.java:1879)\n";

        DockerLogCaptureHelper.Audit audit = DockerLogCaptureHelper.audit(output,
                Set.of(IntentionalErrorFixture.SERVER_STORAGE_ALREADY_LOCKED), "DockerClass");

        assertEquals(java.util.List.of(), audit.problems());
    }

    @Test
    void theUnresolvedPeerWarningHasANarrowSignature() {
        Set<IntentionalErrorFixture> expected = Set.of(IntentionalErrorFixture.RAFT_PEER_NAME_UNRESOLVED);
        for (String line : java.util.List.of(
                UNRESOLVED_PEER.replace("UnknownHostException: server3", "UnknownHostException: server1"),
                UNRESOLVED_PEER.replace("Unable to resolve host server3", "Unable to resolve host server1"),
                UNRESOLVED_PEER.replace("code=UNAVAILABLE", "code=INTERNAL"),
                UNRESOLVED_PEER.replace("java.net.UnknownHostException", "java.lang.IllegalStateException"),
                UNRESOLVED_PEER.replace("Failed to resolve name", "Failed to update the load balancer"),
                UNRESOLVED_PEER.replace("io.grpc.internal.ManagedChannelImpl", "io.grpc.internal.OtherChannel"))) {
            DockerLogCaptureHelper.Audit audit = DockerLogCaptureHelper.audit(
                    line + LOOKUP_TRACE, expected, "DockerClass");
            assertEquals(java.util.List.of("undeclared container event with a stack trace: " + line),
                    audit.problems());
            assertEquals(line + LOOKUP_TRACE, audit.archivedOutput());
        }
        String atErrorLevel = UNRESOLVED_PEER.replace("WARN  ", "ERROR ");
        assertEquals(java.util.List.of("undeclared container " + atErrorLevel),
                DockerLogCaptureHelper.audit(atErrorLevel + LOOKUP_TRACE, expected, "DockerClass").problems());
    }

    @Test
    void classCaptureArchivesADeclaredWarningWithItsFlagAndReprintsItAtItsOwnLevel() throws Exception {
        Logger grpc = (Logger) LoggerFactory.getLogger("io.grpc.internal.ManagedChannelImpl");
        ListAppender<ILoggingEvent> reprinted = new ListAppender<>();
        reprinted.start();
        grpc.addAppender(reprinted);
        try {
            DockerLogCaptureHelper.beginClass("UnresolvedPeerDockerClass",
                    Set.of(IntentionalErrorFixture.RAFT_PEER_NAME_UNRESOLVED));
            DockerLogCaptureHelper.capture("unresolved-peer-container", "server1", UNRESOLVED_PEER + LOOKUP_TRACE);
            assertEquals(java.util.List.of(), DockerLogCaptureHelper.finishClass(directory));
        } finally {
            grpc.detachAppender(reprinted);
        }

        assertEquals(UNRESOLVED_PEER.replace("WARN  ", "WARN  *** INTENTIONAL ERROR: RAFT_PEER_NAME_UNRESOLVED, "
                        + "caused by UnresolvedPeerDockerClass *** ") + LOOKUP_TRACE,
                Files.readString(directory.resolve("UnresolvedPeerDockerClass/server1.log")));
        assertEquals(java.util.List.of(Level.WARN),
                LogCapturesHelper.snapshot(reprinted).stream().map(ILoggingEvent::getLevel).toList());
    }

    @Test
    void everyDockerClassThatMakesAPeerUnreachableDeclaresThatItsNameMayNotResolve() throws Exception {
        int checked = 0;
        try (var sources = Files.list(Path.of("src/test/java/dev/mars/qraft/raft"))) {
            for (Path source : sources.filter(path ->
                    path.getFileName().toString().matches("Docker\\w+Test\\.java")).toList()) {
                Class<?> type = Class.forName("dev.mars.qraft.raft."
                        + source.getFileName().toString().replace(".java", ""), false, getClass().getClassLoader());
                ExpectedDockerErrorsHelper declared = type.getAnnotation(ExpectedDockerErrorsHelper.class);
                if (declared == null
                        || !Set.of(declared.value()).contains(IntentionalErrorFixture.RAFT_PEER_UNREACHABLE)) {
                    continue;
                }
                assertTrue(Set.of(declared.value()).contains(IntentionalErrorFixture.RAFT_PEER_NAME_UNRESOLVED),
                        type.getSimpleName() + " stops or disconnects a server, so a surviving server may fail to"
                                + " resolve that server's name");
                checked++;
            }
        }
        assertTrue(checked > 0, "no Docker class that makes a peer unreachable was found");
    }

    @Test
    void classCaptureArchivesOnlyTheUndrainedSuffixAndReprintsItsDeclaredError() throws Exception {
        String first = "2026-10-06 14:00:00.000 [main] INFO  example.Container - started\n";
        String error = "2026-10-06 14:00:01.000 [main] ERROR dev.mars.qraft.raft.RaftNode - Raft peer n2 became unreachable during AppendEntries\n";
        DockerLogCaptureHelper.beginClass("FirstDockerClass", Set.of());
        DockerLogCaptureHelper.capture("container-1", "server1", first);
        assertTrue(DockerLogCaptureHelper.finishClass(directory).isEmpty());

        DockerLogCaptureHelper.beginClass("SecondDockerClass", Set.of(IntentionalErrorFixture.RAFT_PEER_UNREACHABLE));
        DockerLogCaptureHelper.capture("container-1", "server1", first + error);
        assertTrue(DockerLogCaptureHelper.finishClass(directory).isEmpty());

        assertEquals(error.replace("ERROR ", "ERROR *** INTENTIONAL ERROR: RAFT_PEER_UNREACHABLE, "
                        + "caused by SecondDockerClass *** "),
                Files.readString(directory.resolve("SecondDockerClass/server1.log")));

        DockerLogCaptureHelper.beginClass("QuietDockerClass", Set.of());
        DockerLogCaptureHelper.capture("container-1", "server1", first + error);
        assertTrue(DockerLogCaptureHelper.finishClass(directory).isEmpty());
        assertEquals("", Files.readString(directory.resolve("QuietDockerClass/server1.log")));
    }

    private static final String STREAM_ERROR = "2026-10-28 06:39:42.847 [grpc-nio-worker-ELG-3-1] WARN  "
            + "io.grpc.netty.NettyServerHandler - Stream Error";
    private static final String STREAM_CLOSED = "\nio.netty.handler.codec.http2.Http2Exception$StreamException:"
            + " Stream closed before write could take place";
    private static final String STREAM_TRACE =
            "\n\tat io.netty.handler.codec.http2.Http2Exception.streamError(Http2Exception.java:171)"
            + "\n\tat io.netty.handler.codec.http2.DefaultHttp2RemoteFlowController$FlowState.cancel("
            + "DefaultHttp2RemoteFlowController.java:479)\n";

    private static final String UNANSWERED_CHUNK = "2026-10-28 08:54:21.017 [qraft-state-loop] ERROR "
            + "dev.mars.qraft.raft.RaftNode [server1] [LEADER/3] - Failed to send InstallSnapshot chunk 1/1 to server2: "
            + "DEADLINE_EXCEEDED: CallOptions deadline exceeded after 9.999886174s. Name resolution delay 0.000000000 "
            + "seconds. [closed=[], open=[[buffered_nanos=10001685872, waiting_for_connection]]]";

    @Test
    void aSnapshotChunkAPartitionedPeerLeavesUnansweredIsRecognisedOnlyByItsOwnSignature() {
        Set<IntentionalErrorFixture> expected = Set.of(IntentionalErrorFixture.RAFT_SNAPSHOT_CHUNK_UNANSWERED);
        DockerLogCaptureHelper.Audit audit = DockerLogCaptureHelper.audit(UNANSWERED_CHUNK + "\n", expected, "DockerClass");
        assertEquals(java.util.List.of(), audit.problems());
        assertEquals(1, audit.recognised().size());

        for (String line : java.util.List.of(
                UNANSWERED_CHUNK.replace("DEADLINE_EXCEEDED", "CANCELLED"),
                UNANSWERED_CHUNK.replace("CallOptions deadline exceeded", "Deadline exceeded"),
                UNANSWERED_CHUNK.replace("chunk 1/1", "chunk 1"),
                UNANSWERED_CHUNK.replace("Failed to send InstallSnapshot", "Failed to load InstallSnapshot"))) {
            assertEquals(java.util.List.of("undeclared container " + line),
                    DockerLogCaptureHelper.audit(line + "\n", expected, "DockerClass").problems());
        }
        assertEquals(java.util.List.of("undeclared container " + UNANSWERED_CHUNK),
                DockerLogCaptureHelper.audit(UNANSWERED_CHUNK + "\n",
                        Set.of(IntentionalErrorFixture.RAFT_SNAPSHOT_TRANSFER_INTERRUPTED), "DockerClass").problems(),
                "a stopped peer's definition does not excuse an unanswered chunk");
    }

    @Test
    void anAnswerToAKilledPeerIsRecognisedByTheExceptionUnderItsWarning() {
        DockerLogCaptureHelper.Audit audit = DockerLogCaptureHelper.audit(STREAM_ERROR + STREAM_CLOSED + STREAM_TRACE,
                Set.of(IntentionalErrorFixture.GRPC_ANSWER_TO_KILLED_PEER), "DockerClass");

        assertEquals(java.util.List.of(), audit.problems());
        assertEquals(1, audit.recognised().size());
        assertEquals(STREAM_ERROR.replace("WARN  ", "WARN  *** INTENTIONAL ERROR: GRPC_ANSWER_TO_KILLED_PEER, "
                + "caused by DockerClass *** ") + STREAM_CLOSED + STREAM_TRACE, audit.archivedOutput());
    }

    @Test
    void theAnswerToAKilledPeerExcusesNoOtherStreamError() {
        Set<IntentionalErrorFixture> expected = Set.of(IntentionalErrorFixture.GRPC_ANSWER_TO_KILLED_PEER);
        for (String exception : java.util.List.of(
                "\nio.netty.handler.codec.http2.Http2Exception$StreamException: Received DATA frame for an unknown"
                        + " stream 3",
                STREAM_CLOSED.replace("Http2Exception$StreamException", "Http2Exception"),
                STREAM_CLOSED + " now",
                "")) {
            String output = STREAM_ERROR + exception + STREAM_TRACE;
            DockerLogCaptureHelper.Audit audit = DockerLogCaptureHelper.audit(output, expected, "DockerClass");
            assertEquals(java.util.List.of("undeclared container event with a stack trace: " + STREAM_ERROR),
                    audit.problems(), exception);
            assertEquals(output, audit.archivedOutput());
        }
    }

    @Test
    void anEventInThisJvmMatchesAnExceptionSignatureOnlyWithThatException() {
        IntentionalErrorFixture answer = IntentionalErrorFixture.GRPC_ANSWER_TO_KILLED_PEER;
        assertTrue(answer.matches(nettyWarning(Http2Exception.streamError(
                3, Http2Error.STREAM_CLOSED, "Stream closed before write could take place"))));
        assertFalse(answer.matches(nettyWarning(Http2Exception.streamError(
                3, Http2Error.STREAM_CLOSED, "Received DATA frame for an unknown stream 3"))));
        assertFalse(answer.matches(nettyWarning(new IllegalStateException(
                "Stream closed before write could take place"))));
        assertTrue(answer.matches(nettyWarning(null)),
                "a warning without an exception, as the capture reprints it, is matched on its message");
    }

    private static ILoggingEvent nettyWarning(Throwable exception) {
        Logger netty = (Logger) LoggerFactory.getLogger("io.grpc.netty.NettyServerHandler");
        return new ch.qos.logback.classic.spi.LoggingEvent(
                Logger.class.getName(), netty, Level.WARN, "Stream Error", exception, null);
    }
}
