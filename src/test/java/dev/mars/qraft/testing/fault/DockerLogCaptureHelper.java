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
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Test logging helper used by {@link DockerLogExtensionHelper} to capture, archive,
 * audit, label, and reprint container output while a Docker test class is running.
 * Reports unexpected errors so the extension can fail the calling test class.
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2026-10-06
 * @version 1.0
 */
public final class DockerLogCaptureHelper {
    private static final Object LOCK = new Object();
    private static final Pattern ANSI = Pattern.compile("\\u001B\\[[;\\d]*m");
    private static final Pattern EVENT = Pattern.compile(
            "^\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}\\.\\d{3} \\[[^]]+] "
                    + "(?<level>TRACE|DEBUG|INFO|WARN|ERROR)\\s+"
                    + "(?<logger>\\S+?)(?: \\[[^]]*])*(?: \\[[^]]*])? - (?<message>.*)$");
    private static final Pattern ERROR_TOKEN = Pattern.compile("(?:^|[|\\s-])ERROR(?:[|:\\s-]|$)");
    // socat labels its transfer errors and fatal events with one letter, even if the listener stays up.
    private static final Pattern NATIVE_ERROR = Pattern.compile(
            "\\blevel=(?:error|fatal)\\b|\\t(?:error|fatal)\\t|\\bsocat\\[\\d+]\\s+[EF]\\s",
            Pattern.CASE_INSENSITIVE);
    /**
     * An error carried in a logfmt field below error level, as Grafana logs a retried transaction at INFO with
     * {@code error="database is locked"}; Loki's {@code err=null} reports none.
     */
    private static final Pattern ERROR_FIELD = Pattern.compile("(?:^|\\s)(?:error|err)=(?!null(?:\\s|$))\\S");
    private static final Pattern LOGFMT_LOGGER = Pattern.compile("(?:^|\\s)logger=(\\S+)");
    private static final Pattern LOGFMT_LEVEL = Pattern.compile("(?:^|\\s)level=(\\w+) ?");
    private static final Pattern UNCAUGHT_EXCEPTION = Pattern.compile(
            "(?:^|\\s)Exception in thread \"[^\"]+\" (?<exception>.+)$");
    /** A command line's error output, such as {@code Error 403: <code>: <message>} from an operator command. */
    private static final Pattern COMMAND_ERROR = Pattern.compile("^(?:\\S+ \\| )?(?<message>Error\\b.*)$");
    /** The name a command line's error is audited under, since its output has no logger. */
    private static final String COMMAND_LOGGER = "dev.mars.qraft.runtime.RaftOperatorCommand";
    private static final Pattern STACK_TRACE_LINE = Pattern.compile(
            "^(?:\\S+ \\| )?(?:\\s+at \\S+\\(.*\\)|Caused by: \\S.*|\\s+\\.\\.\\. \\d+ (?:more|common frames omitted))$");
    private static final Map<String, String> PREVIOUS_OUTPUT = new HashMap<>();
    private static final Map<String, List<ExternalError>> PREVIOUS_ERRORS = new HashMap<>();

    private static String owner;
    private static String stoppedLeader;
    private static Set<IntentionalErrorFixture> declared = Set.of();
    private static final Map<String, StringBuilder> captured = new LinkedHashMap<>();
    private static final Map<String, String> sourceNames = new HashMap<>();
    private static final Map<String, List<ExternalError>> precedingErrors = new HashMap<>();

    private DockerLogCaptureHelper() {
    }

    /** Starts collection for one Docker test class. Previously drained container output remains remembered. */
    public static void beginClass(String classOwner, Set<IntentionalErrorFixture> expected) {
        synchronized (LOCK) {
            if (owner != null) throw new IllegalStateException("Docker log capture already belongs to " + owner);
            owner = safeName(classOwner);
            declared = expected.isEmpty() ? Set.of() : EnumSet.copyOf(expected);
            for (IntentionalErrorFixture error : declared) {
                if (error.kind() != IntentionalErrorFixture.Kind.INTENTIONAL_ERROR) {
                    throw new IllegalArgumentException("Docker logs cannot declare injected failure " + error);
                }
            }
            captured.clear();
            sourceNames.clear();
            precedingErrors.clear();
        }
    }

    /** Attribute the surviving voters' failed election calls only to the specific leader the test stopped. */
    public static void expectVotesToStoppedLeader(String peer) {
        synchronized (LOCK) {
            if (owner == null || stoppedLeader != null) throw new IllegalStateException("No unique leader stop");
            stoppedLeader = java.util.Objects.requireNonNull(peer);
        }
    }

    /** Captures only output not already drained from this container or detached process. */
    public static void capture(String sourceId, String sourceName, String completeOutput) {
        synchronized (LOCK) {
            if (owner == null) throw new IllegalStateException("No Docker class owns output from " + sourceName);
            if (completeOutput == null) throw new IllegalStateException("No Docker output for " + sourceName);
            String previous = PREVIOUS_OUTPUT.getOrDefault(sourceId, "");
            boolean continued = completeOutput.startsWith(previous);
            String addition = continued
                    ? completeOutput.substring(previous.length()) : completeOutput;
            if (!continued) {
                PREVIOUS_ERRORS.remove(sourceId);
                precedingErrors.remove(sourceId);
            }
            precedingErrors.putIfAbsent(sourceId, PREVIOUS_ERRORS.getOrDefault(sourceId, List.of()));
            PREVIOUS_OUTPUT.put(sourceId, completeOutput);
            sourceNames.put(sourceId, safeName(sourceName));
            StringBuilder destination = captured.computeIfAbsent(
                    sourceId, ignored -> new StringBuilder());
            if (!addition.isEmpty()) {
                destination.append(addition);
                if (!addition.endsWith("\n")) destination.append(System.lineSeparator());
            }
        }
    }

    /** Checks a live container's complete output using this class's declarations, before it is archived. */
    public static void requireNoErrors(String sourceName, String completeOutput) {
        synchronized (LOCK) {
            if (owner == null) throw new IllegalStateException("No Docker class owns the log audit");
            Audit audit = audit(completeOutput, declared, owner);
            if (!audit.problems().isEmpty()) {
                throw new AssertionError(sourceName + ": " + String.join("\n", audit.problems()));
            }
        }
    }

    /** Archives and checks everything captured for the current class, returning violations. */
    public static List<String> finishClass(Path logRoot) {
        synchronized (LOCK) {
            if (owner == null) return List.of("Docker log capture ended without a running Docker class");
            List<String> problems = new ArrayList<>();
            Set<IntentionalErrorFixture> observed = EnumSet.noneOf(IntentionalErrorFixture.class);
            List<ExternalError> recognised = new ArrayList<>();
            Map<String, StringBuilder> archives = new LinkedHashMap<>();
            Map<String, List<ExternalError>> history = new HashMap<>();
            Path classDirectory = logRoot.resolve(owner);
            try {
                Files.createDirectories(classDirectory);
                for (Map.Entry<String, StringBuilder> entry : captured.entrySet()) {
                    String output = entry.getValue().toString();
                    String sourceName = sourceNames.get(entry.getKey());
                    List<ExternalError> previous = precedingErrors.getOrDefault(entry.getKey(), List.of());
                    Audit audit = audit(output, declared, owner, previous, stoppedLeader);
                    archives.computeIfAbsent(sourceName, ignored -> new StringBuilder()).append(audit.archivedOutput());
                    List<ExternalError> sourceHistory = new ArrayList<>(previous);
                    sourceHistory.addAll(audit.recognised());
                    history.put(entry.getKey(), List.copyOf(sourceHistory));
                    recognised.addAll(audit.recognised());
                    problems.addAll(audit.problems().stream()
                            .map(problem -> sourceName + ": " + problem).toList());
                    audit.recognised().forEach(event -> observed.add(event.error()));
                }
                for (Map.Entry<String, StringBuilder> archive : archives.entrySet()) {
                    Files.writeString(classDirectory.resolve(archive.getKey() + ".log"), archive.getValue(),
                            StandardCharsets.UTF_8, StandardOpenOption.CREATE,
                            StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
                }
                PREVIOUS_ERRORS.putAll(history);
                observed.forEach(IntentionalErrorsHelper::expect);
                recognised.forEach(event -> LoggerFactory.getLogger(event.logger())
                        .atLevel(org.slf4j.event.Level.valueOf(event.error().level().toString()))
                        .log(event.message()));
            } catch (IOException error) {
                problems.add("could not archive Docker logs for " + owner + ": " + error.getMessage());
            } finally {
                owner = null;
                stoppedLeader = null;
                declared = Set.of();
                captured.clear();
                sourceNames.clear();
                precedingErrors.clear();
            }
            return List.copyOf(problems);
        }
    }

    /** Parses and checks one block of container output. */
    static Audit audit(String output, Set<IntentionalErrorFixture> expected) {
        return audit(output, expected, null);
    }

    /**
     * Labels declared errors, at the level each is declared at, and their matching uncaught rethrows; other lines
     * and stack traces are preserved. An undeclared ERROR event is a problem, and so is an undeclared event below
     * ERROR that carries a stack trace.
     */
    static Audit audit(String output, Set<IntentionalErrorFixture> expected, String classOwner) {
        return audit(output, expected, classOwner, List.of(), null);
    }

    private static Audit audit(String output, Set<IntentionalErrorFixture> expected, String classOwner,
                               List<ExternalError> previous, String stoppedPeer) {
        String[] rawLines = output.split("(?<=\\n)", -1);
        String[] lines = new String[rawLines.length];
        for (int index = 0; index < rawLines.length; index++) {
            lines[index] = ANSI.matcher(rawLines[index]).replaceAll("").stripTrailing();
        }
        List<ExternalError> recognised = new ArrayList<>();
        ExternalError tempoStartup = recoveredTempoStartup(lines, expected);
        if (tempoStartup != null) recognised.add(tempoStartup);
        // Docker can merge stderr ahead of stdout. Discover matching events and command-line errors before auditing
        // rethrows.
        for (int index = 0; index < lines.length; index++) {
            Matcher event = EVENT.matcher(lines[index]);
            if (!event.matches()) {
                Matcher command = COMMAND_ERROR.matcher(lines[index]);
                IntentionalErrorFixture match = command.matches() ? matchCommandError(command, expected) : null;
                if (match != null) {
                    recognised.add(new ExternalError(match, COMMAND_LOGGER, command.group("message"), lines[index]));
                } else if (!NATIVE_ERROR.matcher(lines[index]).find() && ERROR_FIELD.matcher(lines[index]).find()) {
                    IntentionalErrorFixture field = matchFieldError(lines[index], expected);
                    if (field != null) {
                        recognised.add(new ExternalError(field, fieldLogger(lines[index]), lines[index],
                                lines[index]));
                    }
                }
                continue;
            }
            IntentionalErrorFixture match = matchDeclaredError(event, thrownBy(lines, index), expected, stoppedPeer);
            if (match != null) {
                recognised.add(new ExternalError(match, event.group("logger"), event.group("message"), lines[index]));
            }
        }
        List<ExternalError> rethrowCandidates = new ArrayList<>(recognised);
        previous.stream().filter(error -> expected.contains(error.error())).forEach(rethrowCandidates::add);
        List<String> problems = new ArrayList<>();
        StringBuilder archived = new StringBuilder();
        // Docker merges stderr into stdout, so an event can land inside an uncaught exception's trace. Frames
        // after an uncaught exception therefore belong to it, and it is audited on its own below.
        boolean afterUncaughtException = false;
        for (int index = 0; index < rawLines.length; index++) {
            String rawLine = rawLines[index];
            String line = lines[index];
            Matcher event = EVENT.matcher(line);
            Matcher command = COMMAND_ERROR.matcher(line);
            if (event.matches()) {
                IntentionalErrorFixture match = matchDeclaredError(event, thrownBy(lines, index), expected, stoppedPeer);
                if (match != null) {
                    rawLine = labelLine(rawLine, event.start("logger"), match, classOwner);
                } else if ("ERROR".equals(event.group("level"))) {
                    problems.add("undeclared container " + line);
                } else if (!afterUncaughtException && carriesStackTrace(lines, index)) {
                    problems.add("undeclared container event with a stack trace: " + line);
                }
            } else if (line.contains("Exception in thread")) {
                afterUncaughtException = true;
                Matcher uncaught = UNCAUGHT_EXCEPTION.matcher(line);
                if (!uncaught.find()) {
                    problems.add("unparseable container uncaught exception: " + line);
                } else {
                    ExternalError match = rethrowCandidates.stream()
                            .filter(reported -> reported.error().matchesUncaughtException(
                                    uncaught.group("exception"), reported.message()))
                            .findFirst().orElse(null);
                    if (match == null) problems.add("undeclared container uncaught exception: " + line);
                    else rawLine = labelLine(rawLine, uncaught.start("exception"), match.error(), classOwner);
                }
            } else if (command.matches()) {
                IntentionalErrorFixture match = matchCommandError(command, expected);
                if (match == null) problems.add("undeclared command-line error: " + line);
                else rawLine = labelLine(rawLine, command.start("message"), match, classOwner);
            } else if (NATIVE_ERROR.matcher(line).find()) {
                if (tempoStartup != null && line.equals(tempoStartup.originalLine())) {
                    rawLine = labelLine(rawLine, line.indexOf("level=error ") + "level=error ".length(),
                            tempoStartup.error(), classOwner);
                } else {
                    problems.add("undeclared native container ERROR: " + line);
                }
            } else if (ERROR_FIELD.matcher(line).find()) {
                IntentionalErrorFixture match = matchFieldError(line, expected);
                if (match == null) {
                    problems.add("undeclared container error field: " + line);
                } else {
                    Matcher level = LOGFMT_LEVEL.matcher(line);
                    rawLine = labelLine(rawLine, level.find() ? level.end() : 0, match, classOwner);
                }
            } else if (ERROR_TOKEN.matcher(line).find()) {
                problems.add("unparseable container ERROR: " + line);
            }
            archived.append(rawLine);
        }
        return new Audit(List.copyOf(recognised), List.copyOf(problems), archived.toString());
    }

    /** Accepts the previously approved Tempo startup race only once and with later recovery of that same remote. */
    private static ExternalError recoveredTempoStartup(String[] lines, Set<IntentionalErrorFixture> expected) {
        IntentionalErrorFixture definition = IntentionalErrorFixture.TEMPO_METRICS_WAL_STARTUP;
        if (!expected.contains(definition)) return null;
        int failure = -1;
        for (int index = 0; index < lines.length; index++) {
            if (!definition.matches("grafana.tempo.metrics-generator", Level.ERROR, lines[index])) continue;
            if (failure >= 0) return null;
            failure = index;
        }
        if (failure < 0) return null;
        Matcher identity = Pattern.compile("tenant=(\\S+) component=remote level=error remote_name=(\\S+) url=(\\S+)")
                .matcher(lines[failure]);
        if (!identity.find()) return null;
        Pattern recovery = Pattern.compile("ts=\\S+ caller=dedupe\\.go:\\d+ tenant="
                + Pattern.quote(identity.group(1)) + " component=remote level=info remote_name="
                + Pattern.quote(identity.group(2)) + " url=" + Pattern.quote(identity.group(3))
                + " msg=\"Done replaying WAL\"(?: duration=\\S+)?");
        for (int index = failure + 1; index < lines.length; index++) {
            if (recovery.matcher(lines[index]).matches()) {
                return new ExternalError(definition, "grafana.tempo.metrics-generator", lines[failure], lines[failure]);
            }
        }
        return null;
    }

    /** The declared error with this event's logger, level, message and exception, or {@code null}. */
    private static IntentionalErrorFixture matchDeclaredError(Matcher event, String thrown,
                                                              Set<IntentionalErrorFixture> expected, String stoppedPeer) {
        Level level = Level.toLevel(event.group("level"));
        String message = event.group("message");
        if (stoppedPeer != null && (message.equals("Failed to retrieve pre-vote from " + stoppedPeer)
                || message.equals("Failed to retrieve vote from " + stoppedPeer))
                && IntentionalErrorFixture.RAFT_PEER_UNREACHABLE.matches(event.group("logger"), level, message, thrown)) {
            return IntentionalErrorFixture.RAFT_PEER_UNREACHABLE;
        }
        return expected.stream()
                .filter(error -> error.matches(event.group("logger"), level, event.group("message"), thrown))
                .findFirst().orElse(null);
    }

    /** The declared error that a command line's error output, audited as an ERROR of the command, matches. */
    /**
     * The declared error matching a logfmt line that carries an error field, or {@code null}. The line is audited
     * whole, under {@code grafana.} and its {@code logger} field, at the level of its {@code level} field; a line
     * without a level matches nothing.
     */
    private static IntentionalErrorFixture matchFieldError(String line, Set<IntentionalErrorFixture> expected) {
        Matcher level = LOGFMT_LEVEL.matcher(line);
        if (!level.find()) return null;
        Level declared = Level.toLevel(level.group(1), null);
        if (declared == null) return null;
        String logger = fieldLogger(line);
        return expected.stream().filter(error -> error.matches(logger, declared, line)).findFirst().orElse(null);
    }

    private static String fieldLogger(String line) {
        Matcher logger = LOGFMT_LOGGER.matcher(line);
        return logger.find() ? "grafana." + logger.group(1) : "container";
    }

    private static IntentionalErrorFixture matchCommandError(Matcher command, Set<IntentionalErrorFixture> expected) {
        return expected.stream()
                .filter(error -> error.matches(COMMAND_LOGGER, Level.ERROR, command.group("message")))
                .findFirst().orElse(null);
    }

    /**
     * The first line of the exception the event at {@code index} carries: the line after the event, or empty when
     * its trace begins with a frame. {@code null} when it carries no stack trace.
     */
    private static String thrownBy(String[] lines, int index) {
        if (!carriesStackTrace(lines, index)) return null;
        String next = lines[index + 1];
        return STACK_TRACE_LINE.matcher(next).matches() ? "" : next;
    }

    /** Whether a stack-trace line follows the event at {@code index} before the next event or uncaught exception. */
    private static boolean carriesStackTrace(String[] lines, int index) {
        for (int next = index + 1; next < lines.length; next++) {
            if (EVENT.matcher(lines[next]).matches() || lines[next].contains("Exception in thread")) return false;
            if (STACK_TRACE_LINE.matcher(lines[next]).matches()) return true;
        }
        return false;
    }

    private static String labelLine(String rawLine, int offset, IntentionalErrorFixture error, String classOwner) {
        if (classOwner == null) return rawLine;
        String label = "*** " + error.kind().title() + ": " + error + ", "
                + error.kind().attribution() + " " + classOwner + " *** ";
        Matcher escapes = ANSI.matcher(rawLine);
        while (escapes.find() && escapes.start() <= offset) {
            offset += escapes.end() - escapes.start();
        }
        return rawLine.substring(0, offset) + label + rawLine.substring(offset);
    }

    private static String safeName(String value) {
        return value.replaceAll("[^A-Za-z0-9._-]", "_");
    }

    record ExternalError(IntentionalErrorFixture error, String logger, String message, String originalLine) {
    }

    record Audit(List<ExternalError> recognised, List<String> problems, String archivedOutput) {
    }
}
