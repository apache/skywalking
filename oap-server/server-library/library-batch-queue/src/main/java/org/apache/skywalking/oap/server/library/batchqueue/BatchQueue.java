/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 *
 */

package org.apache.skywalking.oap.server.library.batchqueue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Supplier;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import org.apache.skywalking.oap.server.library.util.VirtualThreads;

/**
 * A partitioned, self-draining queue with type-based dispatch.
 *
 * <h2>Usage</h2>
 * <pre>
 * BatchQueue queue = BatchQueueManager.create(name, config);
 * queue.addHandler(TypeA.class, handlerA);   // register metric types
 * queue.addHandler(TypeB.class, handlerB);   // partitions grow adaptively
 * queue.produce(data);                        // data flows immediately
 * </pre>
 *
 * <p>For adaptive partition policies, each {@link #addHandler} call recalculates
 * the partition count from the current number of registered handlers, growing the
 * partition array as needed. The thread count is resolved at construction time
 * and remains fixed.
 *
 * <h2>Produce workflow</h2>
 * <pre>
 * produce(data)
 *   |
 *   +-- queue stopped?  --&gt; return false
 *   |
 *   +-- N == 1?  --&gt; partition[0]  (skip selector)
 *   +-- N &gt; 1?  --&gt; partition[selector.select(data, N)]
 *   |              (adaptive handler-map queues with 2+ tasks routing by type hash:
 *   |               the partition the type first used)
 *   |
 *   +-- BLOCKING strategy?
 *   |     yes --&gt; ArrayBlockingQueue.put(data)   // blocks until space available
 *   |     no  --&gt; ArrayBlockingQueue.offer(data) // returns false if full (drop)
 *   |
 *   +-- return true/false
 * </pre>
 *
 * <h2>Consume workflow (drain loop, runs on scheduler threads)</h2>
 * <pre>
 * scheduleDrain(taskIndex)                  // schedule with adaptive backoff delay
 *   |
 *   +-- scheduler.schedule(drainLoop, delay)
 *         |
 *         +-- each pass: read the current layout, drainTo(combined) from this task's partitions
 *         |
 *         +-- combined is empty?
 *         |     yes --&gt; consecutiveIdleCycles++, notify onIdle(), break
 *         |     no  --&gt; consecutiveIdleCycles = 0, dispatch(combined)
 *         |              |
 *         |              +-- single consumer set?
 *         |              |     yes --&gt; consumer.consume(batch)
 *         |              |     no  --&gt; group by item.getClass()
 *         |              |              for each (class, subBatch):
 *         |              |                handlerMap.get(class).consume(subBatch)
 *         |              |
 *         |              +-- loop back to the next pass (drain until empty)
 *         |
 *         +-- finally: scheduleDrain(taskIndex) // re-schedule self
 * </pre>
 *
 * <h2>Adaptive backoff</h2>
 * Delay doubles on each consecutive idle cycle: {@code minIdleMs * 2^idleCount},
 * capped at {@code maxIdleMs}. Resets to {@code minIdleMs} on first non-empty drain.
 *
 * <h2>Use case examples</h2>
 * <pre>
 * dedicated fixed(1), partitions=1, one consumer  --&gt; I/O queue (gRPC, Kafka, JDBC)
 * dedicated fixed(1), partitions=1, many handlers --&gt; TopN (all types share 1 thread)
 * dedicated cpuCores(1.0), adaptive(),
 *           many handlers                         --&gt; metrics aggregation
 * </pre>
 */
@Slf4j
public class BatchQueue<T> {
    /**
     * How long one rebalance waits for the drain passes already running to finish before it
     * gives the tick up. While it waits, no drain pass starts, so this also bounds that pause.
     */
    private static final long HANDOFF_TIMEOUT_MS = 1_000;

    @Getter
    private final String name;
    private final BatchQueueConfig<T> config;

    /** The thread pool that executes drain tasks. */
    private final ScheduledExecutorService scheduler;

    /**
     * Handle on the periodic rebalance task, so {@link #shutdown()} can stop it explicitly.
     * A {@code ScheduledThreadPoolExecutor} cancels periodic tasks on {@code shutdown()} by
     * default, but a virtual-thread-backed scheduler runs the task as one submission whose loop
     * exits only on interrupt — and {@code shutdown()} does not interrupt. Without this handle
     * {@code awaitTermination} could never succeed on that path.
     */
    private volatile ScheduledFuture<?> rebalanceFuture;

    /**
     * Guards {@link #shutdown()} so at most one caller ever runs the final drain. Without it two
     * concurrent shutdowns — {@code shutdownAll()} racing {@code shutdown(name)}, since the former
     * snapshots the registry before clearing it — could interleave inside the final-drain loop,
     * each taking some partitions and dispatching, invoking the same consumer from two threads.
     *
     * <p>Defensive: the interleaving window is inside the per-partition loop and is too narrow to
     * pin down in a deterministic test, so this guard is not covered by one.
     */
    private final AtomicBoolean shutdownStarted = new AtomicBoolean();

    /** Released by the shutdown winner so losing callers do not return before it has finished. */
    private final CountDownLatch shutdownComplete = new CountDownLatch(1);

    /**
     * Serialises whole drain passes against the two operations that must not overlap one.
     *
     * <p>Drain loops take the READ lock for each pass, so they still dispatch concurrently with one
     * another — correct, because a partition belongs to exactly one task. The WRITE lock is taken by
     * {@link #shutdown()}, so its final dispatch waits for every in-flight {@code consume()} to
     * return instead of racing it, and by {@link #rebalance()}, so partitions change task only
     * while no pass is running anywhere: the old owner has finished every callback for a moved
     * partition before the new owner can drain it. Waiting politely for orderly termination is
     * bounded, but never invoking a consumer from two threads is not negotiable.
     */
    private final ReentrantReadWriteLock dispatchLock = new ReentrantReadWriteLock();

    /**
     * Cached partition selector from config. Only used when the queue has more than one
     * partition; single-partition queues bypass the selector entirely.
     */
    private final PartitionSelector<T> partitionSelector;

    /**
     * Type-based handler registry. When no single consumer is configured,
     * drained items are grouped by {@code item.getClass()} and dispatched
     * to the matching handler. Allows multiple metric/record types to share
     * one queue while each type has its own processing logic.
     */
    private final ConcurrentHashMap<Class<?>, HandlerConsumer<T>> handlerMap;

    /**
     * Per-type registration weight, populated by {@link #addHandler(Class, HandlerConsumer, double)}.
     * Used by {@link #removeHandler(Class)} so the running {@link #weightedHandlerCount} can be
     * decremented symmetrically when a handler is unregistered (runtime rule hot-remove).
     */
    private final ConcurrentHashMap<Class<?>, Double> handlerWeights;

    /**
     * Running weighted sum of registered handlers, used by adaptive partition policy.
     * Each handler contributes its weight (default 1.0) when registered via
     * {@link #addHandler(Class, HandlerConsumer, double)}. Guarded by {@link #layoutLock}.
     */
    private double weightedHandlerCount;

    /**
     * Tracks unregistered types that have already been warned about,
     * to avoid flooding the log with repeated errors.
     */
    private final Set<Class<?>> warnedUnregisteredTypes;

    /** Resolved thread count, stored for adaptive partition recalculation. */
    private final int resolvedThreadCount;

    /** Number of drain tasks (equals thread count for dedicated, 1 for shared). */
    private final int taskCount;

    /**
     * The partition each registered type was first produced to, for handler-map queues that route
     * by type hash, can grow and have more than one task; null otherwise.
     *
     * <p>Growth changes the modulus of the type hash, so without this a type's queued rows would
     * stay on its old partition while new rows went to another, drained by another task, and its
     * handler would be entered by two threads at once. Pinning keeps every row of a type on one
     * partition for the life of the queue; only {@link #rebalance()} moves that partition to
     * another task, under the dispatch write lock.
     *
     * <p>A type is pinned on its first produce rather than at registration, so it spreads over the
     * partition count at that moment; types registered at boot, before traffic, spread over the
     * whole grown count, as before. Only a
     * type with a registered handler is pinned, so a late row of a removed type cannot pin its
     * class again after {@link #removeHandler} has dropped it.
     */
    private final ConcurrentHashMap<Class<?>, Integer> typePartitions;

    /**
     * Serialises every replacement of {@link #layout} (growth in {@link #addHandler}, commit in
     * {@link #rebalance()}), every update of {@link #weightedHandlerCount} and the first pin of a
     * type. Never held while waiting for the dispatch lock, a buffer or a consumer.
     * {@link #rebalance()} only tries it, while holding the dispatch write lock, and skips the tick
     * if it is busy, so neither a registration nor a pin extends the drain pause.
     */
    private final ReentrantLock layoutLock = new ReentrantLock();

    /**
     * The current partitions and who drains them. Replaced, never mutated (apart from the
     * throughput counts), so a reader that captures it once sees one consistent generation.
     */
    private volatile Layout<T> layout;

    /**
     * Per-task count of consecutive idle cycles (no data drained).
     * Used for adaptive exponential backoff in {@link #scheduleDrain}.
     *
     * <p>Example — 4 tasks, task 0 busy, task 3 idle for 5 cycles:
     * <pre>
     *   consecutiveIdleCycles = {0, 0, 1, 5}
     *   delay for task 0: minIdleMs * 2^0 = 1ms  (data flowing)
     *   delay for task 3: minIdleMs * 2^5 = 32ms (backing off, capped at maxIdleMs)
     * </pre>
     */
    private final int[] consecutiveIdleCycles;

    /**
     * Per task, the {@link System#nanoTime()} from which the next {@code onIdle()} round for the types
     * absent from a dispatched batch is due, per {@link BatchQueueConfig#getAbsentTypeNotifyIntervalMs()}.
     * Like {@link #consecutiveIdleCycles}, each slot is read and written by its own task, whose passes
     * never overlap; {@link #rebalance()} also resets every slot, under the dispatch write lock, while no
     * pass runs.
     */
    private final long[] absentTypeNotifyDueNanos;

    /**
     * Whether the queue is currently accepting produces and running drain loops.
     *
     * @return true if the queue is running
     */
    @Getter
    private volatile boolean running;

    /** Whether periodic rebalancing runs: a balancer is configured and there is more than one task. */
    @Getter(AccessLevel.PACKAGE)
    private final boolean rebalancingEnabled;

    @SuppressWarnings("unchecked")
    BatchQueue(final String name, final BatchQueueConfig<T> config) {
        this.name = name;
        this.config = config;
        this.partitionSelector = config.getPartitionSelector();
        this.handlerMap = new ConcurrentHashMap<>();
        this.handlerWeights = new ConcurrentHashMap<>();
        this.warnedUnregisteredTypes = ConcurrentHashMap.newKeySet();

        int threadCount = config.getThreads().resolve();
        this.resolvedThreadCount = threadCount;

        // For adaptive with 0 handlers, resolve returns threadCount (sensible initial).
        // For fixed/threadMultiply, resolve returns the configured count.
        final int partitionCount = config.getPartitions().resolve(threadCount, 0);

        if (partitionCount < threadCount) {
            log.warn("BatchQueue[{}]: partitions({}) < threads({}), reducing threads to {}",
                name, partitionCount, threadCount, partitionCount);
            threadCount = partitionCount;
        }

        final ArrayBlockingQueue<T>[] initialPartitions = new ArrayBlockingQueue[partitionCount];
        for (int i = 0; i < initialPartitions.length; i++) {
            initialPartitions[i] = new ArrayBlockingQueue<>(config.getBufferSize());
        }

        // threadCount is reassigned by the partition clamp above; copy for the lambda.
        final int poolSize = threadCount;
        final Supplier<ScheduledExecutorService> platformScheduler = () -> {
            final ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(poolSize, r -> {
                final Thread t = new Thread(r);
                t.setName("BatchQueue-" + name + "-" + t.getId());
                t.setDaemon(true);
                return t;
            });
            // Drop drain tasks still waiting out their idle backoff when shutdown() runs. The
            // default keeps them queued, so a queue with a long maxIdleMs could not terminate
            // until the delay elapsed. Dropping them is safe: a drain task that did run after
            // `running` went false exits at the top of its loop without draining, and the final
            // drain flushes the data regardless.
            executor.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
            return executor;
        };
        if (config.getThreads().isIoBound()) {
            // Virtual threads when the runtime has them, otherwise poolSize platform threads.
            // The count is the same either way, so only the substrate differs.
            this.scheduler = VirtualThreads.createScheduledExecutor("BatchQueue-" + name, platformScheduler);
            if (!VirtualThreads.isSupported()) {
                log.info("BatchQueue[{}]: IO-bound policy requested but virtual threads are "
                             + "unavailable, running {} platform threads instead", name, poolSize);
            }
            if (config.getBalancer() != null) {
                log.warn("BatchQueue[{}]: IO-bound policy combined with drain rebalancing — "
                             + "rebalancing targets skewed CPU-bound partitions, which is not the "
                             + "blocking workload this policy is for", name);
            }
        } else {
            this.scheduler = platformScheduler.get();
        }
        this.taskCount = threadCount;
        this.rebalancingEnabled = config.getBalancer() != null && config.getRebalanceIntervalMs() > 0
            && taskCount > 1;
        this.typePartitions = taskCount > 1 && config.getConsumer() == null && config.getPartitions().isAdaptive()
            && partitionSelector == PartitionSelector.<T>typeHash() ? new ConcurrentHashMap<>() : null;

        final int[] initialOwner = new int[partitionCount];
        for (int p = 0; p < partitionCount; p++) {
            initialOwner[p] = p % taskCount;
        }
        this.layout = new Layout<>(
            initialPartitions, rebalancingEnabled ? new AtomicLongArray(partitionCount) : null,
            initialOwner, taskCount
        );

        this.consecutiveIdleCycles = new int[taskCount];
        this.absentTypeNotifyDueNanos = new long[taskCount];
        Arrays.fill(absentTypeNotifyDueNanos, System.nanoTime());
        this.running = true;
        // Kick off the drain loop for each task
        for (int t = 0; t < taskCount; t++) {
            scheduleDrain(t);
        }

        if (rebalancingEnabled) {
            // The handle is kept so shutdown() can cancel it — see the rebalanceFuture field.
            final long intervalMs = config.getRebalanceIntervalMs();
            this.rebalanceFuture = scheduler.scheduleAtFixedRate(
                this::rebalance, intervalMs, intervalMs, TimeUnit.MILLISECONDS
            );
            log.info("BatchQueue[{}]: rebalancing enabled, interval={}ms, tasks={}, partitions={}",
                name, intervalMs, taskCount, partitionCount);
        }
    }

    /**
     * Schedule the next drain for the given task. The delay uses adaptive exponential
     * backoff: {@code minIdleMs * 2^consecutiveIdleCycles}, capped at maxIdleMs.
     * When data is flowing, consecutiveIdleCycles is 0, so delay = minIdleMs.
     */
    private void scheduleDrain(final int taskIndex) {
        if (!running) {
            return;
        }
        final int idleCount = consecutiveIdleCycles[taskIndex];
        final long delay = Math.min(
            config.getMinIdleMs() * (1L << Math.min(idleCount, 20)),
            config.getMaxIdleMs()
        );
        try {
            scheduler.schedule(() -> drainLoop(taskIndex), delay, TimeUnit.MILLISECONDS);
        } catch (final Exception e) {
            if (running) {
                log.error("BatchQueue[{}]: failed to schedule drain task", name, e);
            }
        }
    }

    /**
     * Register a type-based handler with default weight 1.0.
     *
     * @param type the class of items to route to this handler
     * @param handler the consumer that processes batches of the given type
     * @see #addHandler(Class, HandlerConsumer, double)
     */
    public void addHandler(final Class<? extends T> type, final HandlerConsumer<T> handler) {
        addHandler(type, handler, 1.0);
    }

    /**
     * Register a type-based handler with an explicit weight for adaptive partition sizing.
     *
     * <p>The weight controls how much this handler contributes to partition growth.
     * A weight of 1.0 means one handler ≈ one partition (below the adaptive threshold).
     * A lower weight (e.g., 0.05) means many handlers share a partition, suitable for
     * low-throughput types. The weighted sum of all handlers replaces the raw handler
     * count in the adaptive partition formula.
     *
     * <p>For non-adaptive partition policies the weight is ignored and this behaves
     * the same as {@link #addHandler(Class, HandlerConsumer)}.
     *
     * <p>Growth keeps every existing partition on its task and gives the new ones out
     * round-robin. A drain task picks the new partitions up on its next pass.
     *
     * @param type the class of items to route to this handler
     * @param handler the consumer that processes batches of the given type
     * @param weight partition weight for this handler (default 1.0). Must be &gt; 0.
     */
    public void addHandler(final Class<? extends T> type, final HandlerConsumer<T> handler,
                           final double weight) {
        if (weight <= 0) {
            throw new IllegalArgumentException("Handler weight must be > 0, got: " + weight);
        }
        layoutLock.lock();
        try {
            handlerMap.put(type, handler);
            final Double previous = handlerWeights.put(type, weight);
            if (previous != null) {
                // Re-register of an existing type: replace weight symmetrically.
                weightedHandlerCount += weight - previous;
            } else {
                weightedHandlerCount += weight;
            }

            final int newPartitionCount = config.getPartitions()
                .resolve(resolvedThreadCount, weightedHandlerCount);
            final Layout<T> current = this.layout;
            if (newPartitionCount > current.partitions.length) {
                this.layout = current.grow(newPartitionCount, taskCount, config.getBufferSize());
            }
        } finally {
            layoutLock.unlock();
        }
    }

    /**
     * Remove a previously-registered type handler. Intended for runtime rule hot-remove (MAL/LAL).
     *
     * <p>Side effects:
     * <ul>
     *   <li>{@link #handlerMap} entry for {@code type} is removed atomically. Subsequent drained
     *       items of that class hit the "no handler" path and are logged + dropped at most once per type.</li>
     *   <li>{@link #weightedHandlerCount} is decremented by the weight recorded at registration.</li>
     *   <li>The type's pinned partition is forgotten, so this queue does not keep the class loaded.
     *       Rows of the type still queued are not waited for: registering the same class again
     *       while they are could hand them to the new handler on another task. Runtime rules load
     *       a new class on every apply, so they never do.</li>
     *   <li>Partition array is NOT shrunk — slots allocated by adaptive growth stay for the lifetime
     *       of the process. This is a bounded leak proportional to cumulative distinct types seen,
     *       accepted by design (the alternative requires quiescing producers cluster-wide).</li>
     *   <li>The {@link #warnedUnregisteredTypes} memo is cleared for this type so a later re-registration
     *       followed by accidental sample arrival produces a fresh warning.</li>
     * </ul>
     *
     * @param type the class whose handler should be removed
     * @return {@code true} if a handler was present and removed, {@code false} if no handler was registered
     */
    public boolean removeHandler(final Class<? extends T> type) {
        layoutLock.lock();
        try {
            final HandlerConsumer<T> removed = handlerMap.remove(type);
            final Double weight = handlerWeights.remove(type);
            if (weight != null) {
                weightedHandlerCount -= weight;
            }
            if (typePartitions != null) {
                typePartitions.remove(type);
            }
            warnedUnregisteredTypes.remove(type);
            return removed != null;
        } finally {
            layoutLock.unlock();
        }
    }

    /**
     * Produce data into a partition selected by the configured {@link PartitionSelector}.
     *
     * <p>Single-partition queues bypass the selector entirely (always index 0).
     * Multi-partition queues default to {@link PartitionSelector#typeHash()}, which
     * uses {@code data.getClass().hashCode()} so all items of the same type land on
     * the same partition — the HashMap grouping in {@link #dispatch} becomes
     * effectively a no-op. An adaptive handler-map queue with more than one task that routes
     * by type hash keeps each type on the partition it first used (see {@link #typePartitions}).
     *
     * <p>Behavior depends on {@link BufferStrategy}:
     * <ul>
     *   <li>BLOCKING — blocks the caller until space is available</li>
     *   <li>IF_POSSIBLE — returns false immediately if the partition is full (data dropped)</li>
     * </ul>
     *
     * @param data the item to enqueue
     * @return true if data was accepted, false if dropped or queue is stopped
     */
    public boolean produce(final T data) {
        if (!running) {
            return false;
        }
        Layout<T> current = this.layout;
        final int index;
        if (current.partitions.length == 1) {
            index = 0;
        } else if (typePartitions == null) {
            index = partitionSelector.select(data, current.partitions.length);
        } else {
            index = pinnedPartition(data);
            if (index >= current.partitions.length) {
                // Selected from a layout read after `current` (here or by the producer that pinned
                // the type, before publishing the pin), so this read sees that layout or a later one.
                current = this.layout;
            }
        }
        // Increment throughput counter BEFORE put/offer so the rebalancer sees
        // true produce demand, not the drain-throttled rate. With BLOCKING, the
        // post-put counter would reflect drain rate (already equalized by
        // backpressure), hiding the imbalance the rebalancer needs to detect.
        if (current.throughput != null) {
            current.throughput.incrementAndGet(index);
        }
        if (config.getStrategy() == BufferStrategy.BLOCKING) {
            try {
                current.partitions[index].put(data);
                return true;
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        } else {
            return current.partitions[index].offer(data);
        }
    }

    private int pinnedPartition(final T data) {
        final Class<?> type = data.getClass();
        final Integer pinned = typePartitions.get(type);
        if (pinned != null) {
            return pinned;
        }
        // Once per type. Under layoutLock, so the handler check cannot interleave with removeHandler.
        layoutLock.lock();
        try {
            final Integer raced = typePartitions.get(type);
            if (raced != null) {
                return raced;
            }
            final int selected = partitionSelector.select(data, this.layout.partitions.length);
            if (handlerMap.containsKey(type)) {
                typePartitions.put(type, selected);
            }
            return selected;
        } finally {
            layoutLock.unlock();
        }
    }

    /**
     * Core drain loop. Runs on a scheduler thread. Each pass reads the current layout, drains this
     * task's partitions into a single list, then dispatches. Loops until the partitions are empty,
     * then breaks to re-schedule with backoff.
     *
     * <p>The layout is read inside every pass, not once per invocation: a task that never goes
     * idle must still see a partition moved to it by {@link #rebalance()} and the partitions added
     * by {@link #addHandler}.
     */
    void drainLoop(final int taskIndex) {
        try {
            while (running) {
                // The read lock spans the WHOLE pass, not just dispatch. Holding it only around
                // dispatch would leave three gaps against shutdown's exclusive final drain:
                //   - dequeue outside it lets shutdown drain and dispatch a NEWER batch while this
                //     task holds an older one, which would then be dispatched out of order, after
                //     shutdown() has already returned;
                //   - notifyIdle() outside it runs onIdle() concurrently with the final dispatch,
                //     and implementations such as MetricsAggregateWorker flush the same worker
                //     state from onIdle();
                //   - the `running` test above can pass just as shutdown completes.
                // The same span is what lets rebalance() move partitions between tasks: it commits
                // under the write lock, so every callback of the previous owner has returned.
                // There is no sleep in this body — backoff is applied by scheduleDrain after the
                // loop exits — so the lock is held only for as long as the consumer runs.
                dispatchLock.readLock().lock();
                try {
                    if (!running) {
                        break;
                    }

                    // Read inside the lock: the partitions this task drains change only under the
                    // write lock (rebalance), and growth only adds partitions.
                    final Layout<T> current = this.layout;
                    final List<T> combined = new ArrayList<>();
                    for (final int partitionIndex : current.assigned[taskIndex]) {
                        current.partitions[partitionIndex].drainTo(combined);
                    }

                    if (combined.isEmpty()) {
                        // Nothing to drain — increase backoff and notify idle
                        consecutiveIdleCycles[taskIndex]++;
                        notifyIdle(taskIndex, current);
                        break;
                    }

                    // Data found — reset backoff and dispatch
                    consecutiveIdleCycles[taskIndex] = 0;
                    dispatch(combined, taskIndex, current);
                } finally {
                    dispatchLock.readLock().unlock();
                }
            }
        } catch (final Throwable t) {
            log.error("BatchQueue[{}]: drain loop error", name, t);
        } finally {
            // Always re-schedule unless shutdown
            if (running) {
                scheduleDrain(taskIndex);
            }
        }
    }

    /**
     * Dispatch a batch to the appropriate consumer(s).
     *
     * <p>Two modes:
     * <ol>
     *   <li><b>Single consumer</b> (config.consumer != null): the entire batch goes
     *       to one consumer, regardless of item types.</li>
     *   <li><b>Handler map</b>: items are grouped by {@code item.getClass()}, then
     *       each group is dispatched to its registered handler. Unregistered types
     *       are logged as errors and dropped. After dispatch, owned handlers whose
     *       type was <em>not</em> in the batch receive an {@code onIdle()} call so
     *       they can flush any accumulated data, at most once per
     *       {@code absentTypeNotifyIntervalMs} per task when that is set.</li>
     * </ol>
     *
     * @param batch     the drained items
     * @param taskIndex the drain task index
     * @param current   the layout the batch was drained with, or null during shutdown (no idle notification)
     */
    private void dispatch(final List<T> batch, final int taskIndex, final Layout<T> current) {
        if (config.getConsumer() != null) {
            try {
                config.getConsumer().consume(batch);
            } catch (final Throwable t) {
                handleError(batch, t);
            }
            return;
        }

        // Group by concrete class, then dispatch each group to its handler
        final Map<Class<?>, List<T>> grouped = new HashMap<>();
        for (final T item : batch) {
            grouped.computeIfAbsent(item.getClass(), k -> new ArrayList<>()).add(item);
        }

        for (final Map.Entry<Class<?>, List<T>> entry : grouped.entrySet()) {
            final HandlerConsumer<T> handler = handlerMap.get(entry.getKey());
            if (handler != null) {
                try {
                    handler.consume(entry.getValue());
                } catch (final Throwable t) {
                    handleError(entry.getValue(), t);
                }
            } else {
                if (warnedUnregisteredTypes.add(entry.getKey())) {
                    log.error("BatchQueue[{}]: no handler for type {}, {} items abandoned",
                        name, entry.getKey().getName(), entry.getValue().size());
                }
            }
        }

        if (current != null && isAbsentTypeNotifyDue(taskIndex)) {
            notifyIdleAbsentTypes(taskIndex, current, grouped.keySet());
        }
    }

    /**
     * Whether the task may run the {@code onIdle()} round for the types absent from the batch it just
     * dispatched; when it may, the next round is pushed {@code absentTypeNotifyIntervalMs} out.
     */
    private boolean isAbsentTypeNotifyDue(final int taskIndex) {
        final long intervalMs = config.getAbsentTypeNotifyIntervalMs();
        if (intervalMs == 0) {
            return true;
        }
        final long now = System.nanoTime();
        if (now - absentTypeNotifyDueNanos[taskIndex] < 0) {
            return false;
        }
        absentTypeNotifyDueNanos[taskIndex] = now + TimeUnit.MILLISECONDS.toNanos(intervalMs);
        return true;
    }

    /**
     * Notify consumer/handlers that a drain cycle found no data at all.
     * For single-consumer mode, calls {@code onIdle()} directly.
     * For handler-map mode, delegates to {@link #notifyIdleAbsentTypes} with
     * an empty dispatched set (all handlers are idle).
     *
     * @param taskIndex the drain task that is idle
     * @param current   the layout of this pass
     */
    private void notifyIdle(final int taskIndex, final Layout<T> current) {
        if (config.getConsumer() != null) {
            try {
                config.getConsumer().onIdle();
            } catch (final Throwable t) {
                log.error("BatchQueue[{}]: onIdle error in consumer", name, t);
            }
        } else {
            notifyIdleAbsentTypes(taskIndex, current, Collections.emptySet());
        }
    }

    /**
     * Notify owned handlers whose type was <em>not</em> in the dispatched set. A handler is owned
     * by the task that drains the partition its type's rows go to. With type-hash routing (the
     * default), {@code onIdle()} therefore never runs on one task while {@code consume()} of the
     * same handler runs on another; a custom selector that routes a type elsewhere than its class
     * hash gets no such guarantee.
     *
     * @param taskIndex       the drain task index
     * @param current         the layout of this pass
     * @param dispatchedTypes types that had data in this cycle (skip these)
     */
    private void notifyIdleAbsentTypes(final int taskIndex, final Layout<T> current,
                                       final Set<Class<?>> dispatchedTypes) {
        for (final Map.Entry<Class<?>, HandlerConsumer<T>> entry : handlerMap.entrySet()) {
            if (dispatchedTypes.contains(entry.getKey())) {
                continue;
            }
            if (!ownsType(entry.getKey(), taskIndex, current)) {
                continue;
            }
            try {
                entry.getValue().onIdle();
            } catch (final Throwable t) {
                log.error("BatchQueue[{}]: onIdle error in handler", name, t);
            }
        }
    }

    /**
     * Whether the given task drains the partition the type's rows go to. A pinned type that has
     * never been produced has no rows and nothing to flush, so no task owns it yet.
     */
    private boolean ownsType(final Class<?> type, final int taskIndex, final Layout<T> current) {
        final int partition;
        if (typePartitions != null) {
            final Integer pinned = typePartitions.get(type);
            if (pinned == null) {
                return false;
            }
            partition = pinned;
        } else {
            partition = (type.hashCode() & 0x7FFFFFFF) % current.partitions.length;
        }
        // A type pinned on a newer, grown layout is not this pass's to notify; its owner's next
        // pass reads that layout.
        return partition < current.partitions.length && current.owner[partition] == taskIndex;
    }

    private void handleError(final List<T> data, final Throwable t) {
        if (config.getErrorHandler() != null) {
            try {
                config.getErrorHandler().onError(data, t);
            } catch (final Throwable inner) {
                log.error("BatchQueue[{}]: error handler threw", name, inner);
            }
        } else {
            log.error("BatchQueue[{}]: unhandled dispatch error", name, t);
        }
    }

    /**
     * Periodic rebalance task. Snapshots throughput counters, asks the balancer for new owners,
     * and moves partitions between tasks.
     *
     * <p>A move is committed while holding the dispatch write lock, i.e. while no drain pass runs
     * anywhere, so the previous owner has returned from every {@code consume()} and
     * {@code onIdle()} that could touch the moved partition, and its next pass reads the new
     * layout. Every partition has exactly one owner at all times. The wait for the lock is bounded
     * by {@link #HANDOFF_TIMEOUT_MS}: a callback that does not return in time costs a skipped tick,
     * never a partition. While the rebalancer waits, drain passes do not start, so that bound is
     * also the longest pause a move can cause: once it holds the write lock it does not wait again,
     * and skips the tick if a registration or a type's first produce holds {@link #layoutLock} at
     * that moment. A plan made before a growth is dropped, because it no longer covers every
     * partition.
     */
    void rebalance() {
        if (!running) {
            return;
        }
        try {
            final Layout<T> planned = this.layout;
            final int partitionCount = planned.partitions.length;

            // Snapshot and reset throughput counters
            final long[] snapshot = new long[partitionCount];
            for (int p = 0; p < partitionCount; p++) {
                snapshot[p] = planned.throughput.getAndSet(p, 0);
            }
            final int[] currentOwner = planned.owner.clone();

            // Log per-thread load before balancing (debug)
            if (log.isDebugEnabled()) {
                final long[] threadLoad = new long[taskCount];
                for (int p = 0; p < partitionCount; p++) {
                    threadLoad[currentOwner[p]] += snapshot[p];
                }
                final StringBuilder sb = new StringBuilder();
                for (int t = 0; t < taskCount; t++) {
                    if (t > 0) {
                        sb.append(", ");
                    }
                    sb.append(threadLoad[t]);
                }
                log.debug("BatchQueue[{}]: rebalance check — thread loads: [{}]", name, sb);
            }

            final int[] proposed = config.getBalancer().assign(snapshot, currentOwner, taskCount);
            if (proposed == null) {
                return; // Balancer decided to skip this cycle
            }
            if (proposed.length != partitionCount) {
                log.warn("BatchQueue[{}]: balancer returned {} owners for {} partitions, rebalance skipped",
                    name, proposed.length, partitionCount);
                return;
            }
            final int[] newOwner = proposed.clone();
            int moved = 0;
            for (int p = 0; p < partitionCount; p++) {
                if (newOwner[p] < 0 || newOwner[p] >= taskCount) {
                    log.warn("BatchQueue[{}]: balancer returned owner {} for partition {} with {} tasks, "
                                 + "rebalance skipped", name, newOwner[p], p, taskCount);
                    return;
                }
                if (newOwner[p] != planned.owner[p]) {
                    moved++;
                }
            }
            if (moved == 0) {
                return;
            }
            final Layout<T> next = new Layout<>(planned.partitions, planned.throughput, newOwner, taskCount);

            final Lock writeLock = dispatchLock.writeLock();
            if (!writeLock.tryLock(HANDOFF_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                log.debug("BatchQueue[{}]: rebalance skipped, a drain pass was still running after {}ms",
                    name, HANDOFF_TIMEOUT_MS);
                return;
            }
            boolean layoutBusy = false;
            boolean committed = false;
            try {
                if (layoutLock.tryLock()) {
                    try {
                        if (running && this.layout == planned) {
                            this.layout = next;
                            // A moved partition's types must not wait out their new owner's interval on
                            // top of what they already waited on the old one.
                            Arrays.fill(absentTypeNotifyDueNanos, System.nanoTime());
                            committed = true;
                        }
                    } finally {
                        layoutLock.unlock();
                    }
                } else {
                    layoutBusy = true;
                }
            } finally {
                writeLock.unlock();
            }

            // Logged only once both locks are released: a slow appender must not hold up drain passes.
            if (layoutBusy) {
                log.debug("BatchQueue[{}]: rebalance skipped, the layout was being changed", name);
            } else if (committed) {
                log.debug("BatchQueue[{}]: rebalanced {} partitions", name, moved);
            }
        } catch (final InterruptedException e) {
            // shutdown() cancels this task with interruption while it waits for the lock.
            Thread.currentThread().interrupt();
        } catch (final Throwable t) {
            log.error("BatchQueue[{}]: rebalance error", name, t);
        }
    }

    /**
     * Stop the queue: reject new produces, stop the drain loops, wait for in-flight consumer
     * invocations to finish, then perform a final drain of all partitions.
     *
     * <p>Step order is load-bearing. {@code running = false} stops the drain chains, but the
     * periodic rebalance task is rescheduled by the scheduler regardless of it, so that is cancelled
     * explicitly — and it must be cancelled before {@code awaitTermination}, which otherwise could
     * never observe termination. The cancel interrupts a rebalance waiting for the dispatch lock;
     * one that already holds it re-checks {@code running} before it commits.
     *
     * <p>Waiting before the final drain is what keeps consumers single-threaded: draining on the
     * caller's thread while a drain loop is still inside {@code consume()} would invoke the same
     * handler concurrently.
     */
    void shutdown() {
        if (!shutdownStarted.compareAndSet(false, true)) {
            // A losing caller must not report completion before the winner has finished draining,
            // or shutdownAll() can return while a consumer is still running.
            awaitShutdownComplete();
            return;
        }
        try {
            doShutdown();
        } finally {
            shutdownComplete.countDown();
        }
    }

    /** Test hook: true once a caller has won the shutdown CAS. */
    boolean isShutdownStarted() {
        return shutdownStarted.get();
    }

    /**
     * Await the winner's completion without a deadline. A bounded wait cannot be correct here: the
     * winner may spend the whole of {@code shutdownTimeoutMs} in {@code awaitTermination} and then
     * block on the write lock for as long as an in-flight consumer runs, so any fixed bound would
     * let this caller return while the queue is still draining — the very thing the shared
     * completion exists to prevent. Interruption is deferred and restored on the way out.
     */
    private void awaitShutdownComplete() {
        boolean interrupted = false;
        while (true) {
            try {
                shutdownComplete.await();
                break;
            } catch (final InterruptedException e) {
                interrupted = true;
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private void doShutdown() {
        running = false;

        final ScheduledFuture<?> currentRebalance = this.rebalanceFuture;
        if (currentRebalance != null) {
            currentRebalance.cancel(true);
        }

        scheduler.shutdown();
        final long timeoutMs = config.getShutdownTimeoutMs();
        boolean interrupted = false;
        try {
            if (timeoutMs > 0 && !scheduler.awaitTermination(timeoutMs, TimeUnit.MILLISECONDS)) {
                log.warn("BatchQueue[{}]: drain loops did not finish within {}ms; the final drain "
                             + "waits for the exclusive dispatch lock rather than racing them",
                         name, timeoutMs);
            }
        } catch (final InterruptedException e) {
            interrupted = true;
            log.warn("BatchQueue[{}]: interrupted while waiting for drain loops; the final drain "
                         + "waits for the exclusive dispatch lock rather than racing them", name);
        }

        // The write lock is what actually guarantees the consumer is never entered twice at once.
        // awaitTermination above is only a courtesy wait for orderly exit — it may time out or be
        // interrupted, and on either path a drain loop can still be inside consume(). Blocking here
        // is bounded by that consumer's own work, and is preferable to interrupting it mid-batch.
        dispatchLock.writeLock().lock();
        try {
            // Final drain — flush any remaining data to consumers, from every partition at once.
            final ArrayBlockingQueue<T>[] currentPartitions = this.layout.partitions;
            final List<T> combined = new ArrayList<>();
            for (final ArrayBlockingQueue<T> partition : currentPartitions) {
                partition.drainTo(combined);
            }
            if (!combined.isEmpty()) {
                // Shutdown dispatch — no idle notification needed
                dispatch(combined, -1, null);
            }
        } finally {
            dispatchLock.writeLock().unlock();
        }

        // Restored only now: consumers must not be entered with the interrupt flag set, since
        // none of them is written to tolerate interruption mid-batch.
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    int getPartitionCount() {
        return layout.partitions.length;
    }

    int getTaskCount() {
        return taskCount;
    }

    /** Test hook: a copy of the partitions each task drains, {@code [task][i]}. */
    int[][] getAssignedPartitions() {
        final int[][] assigned = layout.assigned;
        final int[][] copy = new int[assigned.length][];
        for (int t = 0; t < assigned.length; t++) {
            copy[t] = assigned[t].clone();
        }
        return copy;
    }

    /** Test hook: a copy of the task that drains each partition, {@code [partition]}. */
    int[] getPartitionOwners() {
        return layout.owner.clone();
    }

    /** Test hook: the lock every layout change takes, so a test can hold it from another thread. */
    ReentrantLock getLayoutLock() {
        return layoutLock;
    }

    /** Test hook: whether the type is pinned to a partition. */
    boolean isPinned(final Class<?> type) {
        return typePartitions != null && typePartitions.containsKey(type);
    }

    /**
     * Take a point-in-time snapshot of queue usage across all partitions.
     *
     * @return a stats snapshot containing per-partition usage and capacity
     */
    public BatchQueueStats stats() {
        final ArrayBlockingQueue<T>[] currentPartitions = this.layout.partitions;
        final int[] used = new int[currentPartitions.length];
        for (int i = 0; i < currentPartitions.length; i++) {
            used[i] = currentPartitions[i].size();
        }
        return new BatchQueueStats(currentPartitions.length, config.getBufferSize(), used);
    }

    /**
     * One consistent view of the partitions and who drains them. Immutable apart from the
     * throughput counts: growth and rebalance publish a new instance through the volatile
     * {@link #layout} field.
     *
     * <p>Example — 8 partitions, 4 tasks, after a rebalance moved partition 4 from task 0 to task 2:
     * <pre>
     *   owner    = [0, 1, 2, 3, 2, 1, 2, 3]
     *   assigned = [[0], [1, 5], [2, 4, 6], [3, 7]]
     * </pre>
     */
    private static final class Layout<T> {
        private final ArrayBlockingQueue<T>[] partitions;

        /**
         * Per-partition produce counter, incremented in {@link #produce} before {@code put/offer}.
         * The rebalancer snapshots and resets the counters each interval to measure throughput.
         * Null when rebalancing is not enabled.
         */
        private final AtomicLongArray throughput;

        /** {@code owner[p]} is the task that drains partition {@code p}; always a valid task. */
        private final int[] owner;

        /** {@code assigned[t]} lists the partitions task {@code t} drains, derived from {@link #owner}. */
        private final int[][] assigned;

        private Layout(final ArrayBlockingQueue<T>[] partitions, final AtomicLongArray throughput,
                       final int[] owner, final int taskCount) {
            this.partitions = partitions;
            this.throughput = throughput;
            this.owner = owner;
            final int[] counts = new int[taskCount];
            for (final int t : owner) {
                counts[t]++;
            }
            this.assigned = new int[taskCount][];
            for (int t = 0; t < taskCount; t++) {
                assigned[t] = new int[counts[t]];
                counts[t] = 0;
            }
            for (int p = 0; p < owner.length; p++) {
                assigned[owner[p]][counts[owner[p]]++] = p;
            }
        }

        /**
         * Grow to {@code newCount} partitions. Existing partitions keep their queue and their task;
         * new ones go round-robin.
         */
        private Layout<T> grow(final int newCount, final int taskCount, final int bufferSize) {
            final int oldCount = partitions.length;
            final ArrayBlockingQueue<T>[] grown = Arrays.copyOf(partitions, newCount);
            final int[] grownOwner = Arrays.copyOf(owner, newCount);
            for (int p = oldCount; p < newCount; p++) {
                grown[p] = new ArrayBlockingQueue<>(bufferSize);
                grownOwner[p] = p % taskCount;
            }
            AtomicLongArray grownThroughput = null;
            if (throughput != null) {
                grownThroughput = new AtomicLongArray(newCount);
                for (int p = 0; p < oldCount; p++) {
                    grownThroughput.set(p, throughput.get(p));
                }
            }
            return new Layout<>(grown, grownThroughput, grownOwner, taskCount);
        }
    }
}
