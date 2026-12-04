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

package dev.mars.qraft.server.lifecycle;

import dev.mars.qraft.common.async.RaftStateLoop;
import dev.mars.qraft.common.concurrent.Completions;
import dev.mars.qraft.common.concurrent.Deadlines;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * Coordinates graceful shutdown of server components.
 * 
 * <p>Shutdown sequence:
 * <ol>
 *   <li>Enter drain mode - stop accepting new requests</li>
 *   <li>Wait for active operations to complete (with timeout)</li>
 *   <li>Stop services in reverse order of startup</li>
 *   <li>Close resources</li>
 * </ol>
 * 
 * <p>Components register themselves with hooks that are called during shutdown.
 * The coordinator ensures orderly shutdown even under load.
 *
 * <p>The shutdown timeout bounds the whole stop, the drain included, and the drain timeout bounds the drain phase
 * within it: each hook may take what the hooks before it left, and a hook that starts with nothing left times out at
 * once unless it has already finished (defects before release, item 2). A supervisor can then set its own kill
 * timeout above one number, as Kubernetes' grace period covers the whole stop.
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2026-01-30
 * @version 1.1
 */
public class ShutdownCoordinator {
    
    private static final Logger logger = LoggerFactory.getLogger(ShutdownCoordinator.class);
    
    /**
     * Shutdown phases executed in order.
     */
    public enum Phase {
        /** Stop accepting new work */
        DRAIN,
        /** Wait for active work to complete */
        AWAIT_COMPLETION,
        /** Stop services */
        STOP_SERVICES,
        /** Close resources */
        CLOSE_RESOURCES
    }
    
    /**
     * Current shutdown state.
     */
    public enum State {
        /** Normal operation */
        RUNNING,
        /** Draining - not accepting new work */
        DRAINING,
        /** Shutting down services */
        SHUTTING_DOWN,
        /** Shutdown complete */
        STOPPED,
        /** Shutdown could not complete without violating a critical component boundary */
        FAILED
    }
    
    private final RaftStateLoop runtime;
    private final long drainTimeoutMs;
    private final long shutdownTimeoutMs;
    
    private final AtomicReference<State> state = new AtomicReference<>(State.RUNNING);
    private final AtomicBoolean shutdownRequested = new AtomicBoolean(false);
    private final CompletableFuture<Void> shutdownCompletion = new CompletableFuture<>();
    
    private final List<ShutdownHook> drainHooks = new ArrayList<>();
    private final List<ShutdownHook> completionHooks = new ArrayList<>();
    private final List<ShutdownHook> serviceStopHooks = new ArrayList<>();
    private final List<ShutdownHook> resourceCloseHooks = new ArrayList<>();
    
    /**
     * Creates a shutdown coordinator with specified timeouts.
     *
     * @param runtime the Raft state loop
     * @param drainTimeoutMs the longest the drain phase may take in all
     * @param shutdownTimeoutMs the longest the whole shutdown may take, the drain included
     */
    public ShutdownCoordinator(RaftStateLoop runtime, long drainTimeoutMs, long shutdownTimeoutMs) {
        this.runtime = Objects.requireNonNull(runtime, "runtime must not be null");
        this.drainTimeoutMs = drainTimeoutMs;
        this.shutdownTimeoutMs = shutdownTimeoutMs;
    }
    
    /**
     * Creates a shutdown coordinator with default timeouts (5s drain, 30s shutdown).
     *
     * @param runtime the Raft state loop
     */
    public ShutdownCoordinator(RaftStateLoop runtime) {
        this(runtime, 5000, 30000);
    }
    
    /**
     * Gets the current shutdown state.
     *
     * @return the current state
     */
    public State getState() {
        return state.get();
    }
    
    /**
     * Checks if the coordinator is accepting new work.
     *
     * @return true if still accepting work, false if draining or shutdown
     */
    public boolean isAcceptingWork() {
        return state.get() == State.RUNNING;
    }
    
    /**
     * Checks if shutdown has been requested.
     *
     * @return true if shutdown() has been called
     */
    public boolean isShutdownRequested() {
        return shutdownRequested.get();
    }
    
    /**
     * Registers a hook to be called during the drain phase.
     * Drain hooks should stop components from accepting new work.
     *
     * @param name descriptive name for logging
     * @param hook the hook to execute
     * @return this coordinator for chaining
     */
    public ShutdownCoordinator onDrain(String name, Supplier<CompletableFuture<Void>> hook) {
        drainHooks.add(new ShutdownHook(name, hook, false));
        return this;
    }
    
    /**
     * Registers a hook to be called to wait for active work completion.
     * These hooks should return a Future that completes when active work finishes.
     *
     * @param name descriptive name for logging
     * @param hook the hook to execute
     * @return this coordinator for chaining
     */
    public ShutdownCoordinator onAwaitCompletion(String name, Supplier<CompletableFuture<Void>> hook) {
        completionHooks.add(new ShutdownHook(name, hook, false));
        return this;
    }
    
    /**
     * Registers a hook to stop a service.
     *
     * @param name descriptive name for logging
     * @param hook the hook to execute
     * @return this coordinator for chaining
     */
    public ShutdownCoordinator onServiceStop(String name, Supplier<CompletableFuture<Void>> hook) {
        serviceStopHooks.add(new ShutdownHook(name, hook, false));
        return this;
    }

    /**
     * Registers a service stop whose failure or timeout makes it unsafe to
     * continue to later service and resource-close hooks.
     *
     * @param name descriptive name for logging
     * @param hook the hook to execute
     * @return this coordinator for chaining
     */
    public ShutdownCoordinator onCriticalServiceStop(String name, Supplier<CompletableFuture<Void>> hook) {
        serviceStopHooks.add(new ShutdownHook(name, hook, true));
        return this;
    }
    
    /**
     * Registers a hook to close resources.
     *
     * @param name descriptive name for logging
     * @param hook the hook to execute
     * @return this coordinator for chaining
     */
    public ShutdownCoordinator onResourceClose(String name, Supplier<CompletableFuture<Void>> hook) {
        resourceCloseHooks.add(new ShutdownHook(name, hook, false));
        return this;
    }
    
    /**
     * Initiates graceful shutdown.
     * 
     * <p>This method is idempotent - calling it multiple times is safe.
     *
     * @return a Future that completes when shutdown is finished
     */
    public CompletableFuture<Void> shutdown() {
        if (!shutdownRequested.compareAndSet(false, true)) {
            logger.info("Shutdown already requested, waiting for completion");
            return shutdownCompletion;
        }
        
        logger.info("Initiating graceful shutdown (drain={}ms, timeout={}ms)",
                drainTimeoutMs, shutdownTimeoutMs);
        long start = System.nanoTime();
        Budget whole = new Budget("shutdown", shutdownTimeoutMs, start);
        Budget drain = new Budget("drain", Math.min(drainTimeoutMs, shutdownTimeoutMs), start);

        executeDrainPhase(drain)
                .thenCompose(v -> executeAwaitCompletionPhase(whole))
                .thenCompose(v -> executeServiceStopPhase(whole))
                .thenCompose(v -> executeResourceClosePhase(whole))
                .whenComplete(Completions.outcome(
                        closed -> {
                            state.set(State.STOPPED);
                            logger.info("Graceful shutdown completed");
                            shutdownCompletion.complete(null);
                        },
                        failure -> {
                            state.set(State.FAILED);
                            logger.error("Shutdown failed before resources could be closed safely: {}",
                                    failure.getMessage(), failure);
                            shutdownCompletion.completeExceptionally(failure);
                        }));
        return shutdownCompletion;
    }
    
    private CompletableFuture<Void> executeDrainPhase(Budget budget) {
        if (!state.compareAndSet(State.RUNNING, State.DRAINING)) {
            logger.debug("Not in RUNNING state, skipping drain phase");
            return CompletableFuture.completedFuture(null);
        }
        
        logger.info("Phase 1/4: DRAIN - Stopping acceptance of new work");
        return executeHooks(Phase.DRAIN, drainHooks, budget);
    }

    private CompletableFuture<Void> executeAwaitCompletionPhase(Budget budget) {
        logger.info("Phase 2/4: AWAIT_COMPLETION - Waiting for active operations");
        return executeHooks(Phase.AWAIT_COMPLETION, completionHooks, budget);
    }

    private CompletableFuture<Void> executeServiceStopPhase(Budget budget) {
        state.set(State.SHUTTING_DOWN);
        logger.info("Phase 3/4: STOP_SERVICES - Stopping services");
        return executeHooks(Phase.STOP_SERVICES, serviceStopHooks, budget);
    }

    private CompletableFuture<Void> executeResourceClosePhase(Budget budget) {
        logger.info("Phase 4/4: CLOSE_RESOURCES - Closing resources");
        return executeHooks(Phase.CLOSE_RESOURCES, resourceCloseHooks, budget);
    }

    private CompletableFuture<Void> executeHooks(Phase phase, List<ShutdownHook> hooks, Budget budget) {
        if (hooks.isEmpty()) {
            logger.debug("No hooks registered for phase {}", phase);
            return CompletableFuture.completedFuture(null);
        }
        
        logger.debug("Executing {} hooks for phase {}", hooks.size(), phase);
        
        // Execute hooks sequentially, each within what is left of the phase's budget
        CompletableFuture<Void> chain = CompletableFuture.completedFuture(null);
        for (ShutdownHook hook : hooks) {
            chain = chain.thenCompose(v -> executeHookWithTimeout(hook, budget));
        }
        return chain;
    }

    private CompletableFuture<Void> executeHookWithTimeout(ShutdownHook hook, Budget budget) {
        logger.debug("Executing shutdown hook: {}", hook.name());
        long leftNanos = budget.leftNanos();

        CompletableFuture<Void> operation;
        try {
            operation = Objects.requireNonNull(hook.hook().get(),
                    "shutdown hook returned null: " + hook.name());
        } catch (Throwable error) {
            operation = CompletableFuture.failedFuture(error);
        }

        CompletableFuture<Void> timed = Deadlines.bound(operation, leftNanos, TimeUnit.NANOSECONDS);
        timed.whenComplete(Completions.outcome(
                v -> logger.debug("Hook completed: {}", hook.name()),
                err -> logHookFailure(hook, budget, leftNanos, err)));
        if (hook.critical()) {
            return timed;
        }
        return timed.exceptionally(err -> null);
    }

    private void logHookFailure(ShutdownHook hook, Budget budget, long leftNanos, Throwable error) {
        if (error instanceof TimeoutException && leftNanos == 0) {
            logger.error("{} shutdown hook '{}' timed out: the {} ms the {} may take were spent before it ran",
                    hook.critical() ? "Critical" : "Best-effort", hook.name(), budget.millis(), budget.name());
        } else if (error instanceof TimeoutException) {
            logger.error("{} shutdown hook '{}' timed out at the end of the {} ms the {} may take",
                    hook.critical() ? "Critical" : "Best-effort", hook.name(), budget.millis(), budget.name());
        } else {
            logger.error("{} shutdown hook '{}' failed with {}",
                    hook.critical() ? "Critical" : "Best-effort", hook.name(),
                    error.getClass().getSimpleName(), error);
        }
    }
    
    /** How long a phase, or the whole shutdown, may take, counted from the moment the shutdown began. */
    private record Budget(String name, long millis, long startNanos) {
        /** What is left of it now; zero once it is spent. */
        long leftNanos() {
            return Math.max(0, startNanos + TimeUnit.MILLISECONDS.toNanos(millis) - System.nanoTime());
        }
    }

    /**
     * Represents a named shutdown hook.
     */
    private record ShutdownHook(String name, Supplier<CompletableFuture<Void>> hook, boolean critical) {
    }
}
