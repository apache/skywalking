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

import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Every partition is drained by exactly one task, and keeps being drained, across rebalancing and
 * adaptive growth (apache/skywalking#14294). Tests that exercise rebalancing drive
 * {@code rebalance()} themselves with a scripted balancer and a one-hour interval, so no periodic
 * tick runs; most tests route items to an explicit partition number.
 */
public class BatchQueuePartitionOwnershipTest {

    private static final long WAIT_MS = 3_000;

    @AfterEach
    public void cleanup() {
        BatchQueueManager.reset();
    }

    /**
     * Task 0 owns partitions 0 and 2, and its consumer refills partition 2 before returning, so its
     * drain loop never finds an empty pass. Moving partition 0 must still complete.
     */
    @Test
    public void busyDonorHandsOffWithoutGoingIdle() throws Exception {
        final TestBusyQueue busy = new TestBusyQueue(
            "busy-donor", BufferStrategy.IF_POSSIBLE, 100, 2, new TestMoveBalancer(0, 1));
        try {
            busy.start();
            final Thread rebalancer = startRebalance(busy.queue);
            rebalancer.join(WAIT_MS);
            assertFalse(rebalancer.isAlive(), "rebalance must return while task 0 keeps draining partition 2");
            assertEquals("[1, 1, 0, 1]", Arrays.toString(busy.queue.getPartitionOwners()),
                "partition 0 moves to task 1");
            assertEveryPartitionListedOnce(busy.queue);

            busy.queue.produce(new TestItem(0, "marker"));
            assertTrue(waitFor(() -> busy.received.contains("marker"), WAIT_MS),
                "the moved partition is drained by its new owner");
        } finally {
            busy.refill.set(false);
        }
    }

    /**
     * The same busy donor on a BLOCKING queue: a producer writing into the moved partition must not
     * stay blocked in {@code put()}.
     */
    @Test
    public void busyDonorHandOffKeepsBlockingProducerMoving() throws Exception {
        final TestBusyQueue busy = new TestBusyQueue(
            "busy-donor-blocking", BufferStrategy.BLOCKING, 4, 2, new TestMoveBalancer(0, 1));
        try {
            busy.start();
            final Thread rebalancer = startRebalance(busy.queue);
            rebalancer.join(WAIT_MS);
            assertFalse(rebalancer.isAlive(), "rebalance must return while task 0 keeps draining partition 2");
            assertEquals("[1, 1, 0, 1]", Arrays.toString(busy.queue.getPartitionOwners()),
                "partition 0 moves to task 1");
            assertEveryPartitionListedOnce(busy.queue);

            final Thread producer = new Thread(() -> {
                for (int i = 0; i < 10; i++) {
                    busy.queue.produce(new TestItem(0, "row-" + i));
                }
            }, "test-blocking-producer");
            producer.setDaemon(true);
            producer.start();
            producer.join(WAIT_MS);
            assertFalse(producer.isAlive(), "10 rows through a 4-slot partition: its new owner drains it");
            assertTrue(waitFor(() -> {
                for (int i = 0; i < 10; i++) {
                    if (!busy.received.contains("row-" + i)) {
                        return false;
                    }
                }
                return true;
            }, WAIT_MS), "all 10 rows delivered: " + busy.received);
        } finally {
            busy.refill.set(false);
        }
    }

    /**
     * Task 1 refills its own partition 1 and never goes idle. A partition moved to it must still be
     * drained: the busy loop has to see its new assignment.
     */
    @Test
    public void busyRecipientDrainsMovedPartition() throws Exception {
        final TestBusyQueue busy = new TestBusyQueue(
            "busy-recipient", BufferStrategy.IF_POSSIBLE, 100, 1, new TestMoveBalancer(0, 1));
        try {
            busy.start();
            busy.queue.rebalance();
            assertEquals("[1, 1, 0, 1]", Arrays.toString(busy.queue.getPartitionOwners()),
                "partition 0 moves to task 1");
            assertEveryPartitionListedOnce(busy.queue);

            busy.queue.produce(new TestItem(0, "marker"));
            assertTrue(waitFor(() -> busy.received.contains("marker"), WAIT_MS),
                "the busy recipient drains the partition moved to it");
        } finally {
            busy.refill.set(false);
        }
    }

    /**
     * Task 0 never goes idle; a handler registration then grows the queue from 4 to 6 partitions,
     * and partition 4 goes to task 0. The busy loop has to see the new partition.
     */
    @Test
    public void busyTaskDrainsGrownPartition() throws Exception {
        final AtomicBoolean refill = new AtomicBoolean(true);
        final AtomicInteger refills = new AtomicInteger();
        final Set<String> received = ConcurrentHashMap.newKeySet();
        final AtomicReference<BatchQueue<TestItem>> queueRef = new AtomicReference<>();
        final BatchQueue<TestItem> queue = BatchQueueManager.create("busy-growth",
            BatchQueueConfig.<TestItem>builder()
                .threads(ThreadPolicy.fixed(2))
                .partitions(PartitionPolicy.adaptive())
                .partitionSelector((item, count) -> item.partition % count)
                .bufferSize(100)
                .strategy(BufferStrategy.IF_POSSIBLE)
                .build());
        queueRef.set(queue);
        // Weight 4.0 grows 2 -> 4 partitions, owners [0, 1, 0, 1].
        queue.addHandler(TestItem.class, batch -> consumeAndRefill(batch, received, refill, refills, queueRef, 0), 4.0);
        try {
            queue.produce(new TestItem(0, "seed"));
            Awaitility.await().atMost(5, TimeUnit.SECONDS).until(() -> refills.get() >= 100);

            queue.addHandler(TestOtherItem.class, batch -> { }, 2.0);
            assertEquals("[0, 1, 0, 1, 0, 1]", Arrays.toString(queue.getPartitionOwners()),
                "growth keeps partitions 0-3 and gives new partition 4 to task 0");
            assertEveryPartitionListedOnce(queue);

            queue.produce(new TestItem(4, "marker"));
            assertTrue(waitFor(() -> received.contains("marker"), WAIT_MS),
                "the busy task drains the partition growth gave it");
        } finally {
            refill.set(false);
        }
    }

    /**
     * Task 0 is held inside {@code consume()}. A move of its partition 0 has to give up within the
     * handoff bound, keep the partition on task 0, and succeed once task 0 returns.
     */
    @Test
    public void stuckCallbackSkipsMoveAndKeepsOwner() throws Exception {
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final Set<String> received = ConcurrentHashMap.newKeySet();
        final BatchQueue<TestItem> queue = BatchQueueManager.create("stuck-callback",
            BatchQueueConfig.<TestItem>builder()
                .threads(ThreadPolicy.fixed(2))
                .partitions(PartitionPolicy.fixed(4))
                .partitionSelector((item, count) -> item.partition % count)
                .balancer(new TestMoveBalancer(0, 1), 3_600_000)
                .bufferSize(100)
                .strategy(BufferStrategy.IF_POSSIBLE)
                .consumer(batch -> {
                    for (final TestItem item : batch) {
                        if ("block".equals(item.tag)) {
                            entered.countDown();
                            awaitQuietly(release);
                        }
                        received.add(item.tag);
                    }
                })
                .build());
        try {
            queue.produce(new TestItem(2, "block"));
            assertTrue(entered.await(5, TimeUnit.SECONDS));

            final Thread rebalancer = startRebalance(queue);
            rebalancer.join(WAIT_MS);
            assertFalse(rebalancer.isAlive(), "rebalance gives up while task 0 is inside consume()");
            assertEquals("[0, 1, 0, 1]", Arrays.toString(queue.getPartitionOwners()),
                "the skipped move leaves every partition on its owner");
            assertEveryPartitionListedOnce(queue);

            release.countDown();
            queue.produce(new TestItem(0, "before-move"));
            assertTrue(waitFor(() -> received.contains("before-move"), WAIT_MS), "task 0 still drains partition 0");

            queue.rebalance();
            assertEquals("[1, 1, 0, 1]", Arrays.toString(queue.getPartitionOwners()),
                "the move succeeds once task 0 has returned");
            assertEveryPartitionListedOnce(queue);
            queue.produce(new TestItem(0, "after-move"));
            assertTrue(waitFor(() -> received.contains("after-move"), WAIT_MS), "task 1 drains partition 0");
        } finally {
            release.countDown();
        }
    }

    /**
     * Another thread holds the layout lock (a handler registration or a type's first produce) when a
     * move is ready to commit. The rebalancer must not wait for it while it holds the dispatch write
     * lock, which pauses every drain pass: it skips the tick and changes nothing.
     */
    @Test
    public void busyLayoutLockSkipsMove() throws Exception {
        final Set<String> received = ConcurrentHashMap.newKeySet();
        final BatchQueue<TestItem> queue = BatchQueueManager.create("busy-layout-lock",
            BatchQueueConfig.<TestItem>builder()
                .threads(ThreadPolicy.fixed(2))
                .partitions(PartitionPolicy.fixed(4))
                .partitionSelector((item, count) -> item.partition % count)
                .balancer(new TestMoveBalancer(0, 1), 3_600_000)
                .bufferSize(100)
                .strategy(BufferStrategy.IF_POSSIBLE)
                .consumer(batch -> batch.forEach(item -> received.add(item.tag)))
                .build());
        final CountDownLatch held = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final Thread holder = new Thread(() -> {
            queue.getLayoutLock().lock();
            try {
                held.countDown();
                awaitQuietly(release);
            } finally {
                queue.getLayoutLock().unlock();
            }
        }, "test-layout-lock-holder");
        holder.setDaemon(true);
        try {
            holder.start();
            assertTrue(held.await(5, TimeUnit.SECONDS));

            final Thread rebalancer = startRebalance(queue);
            // Only a waiting acquisition (lock() or a timed tryLock) queues the thread on the lock.
            boolean queuedOnLock = false;
            final long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(WAIT_MS);
            while (rebalancer.isAlive() && System.nanoTime() < deadline) {
                queuedOnLock |= queue.getLayoutLock().hasQueuedThread(rebalancer);
                Thread.onSpinWait();
            }
            assertFalse(rebalancer.isAlive(), "rebalance returns while the layout lock is held");
            assertFalse(queuedOnLock, "rebalance only tries the layout lock, it never waits for it");
            assertEquals("[0, 1, 0, 1]", Arrays.toString(queue.getPartitionOwners()),
                "the skipped move leaves every partition on its owner");
            assertEveryPartitionListedOnce(queue);

            release.countDown();
            holder.join(WAIT_MS);
            queue.rebalance();
            assertEquals("[1, 1, 0, 1]", Arrays.toString(queue.getPartitionOwners()),
                "the move succeeds once the layout lock is free");
            assertEveryPartitionListedOnce(queue);
            queue.produce(new TestItem(0, "after-move"));
            assertTrue(waitFor(() -> received.contains("after-move"), WAIT_MS), "task 1 drains partition 0");
        } finally {
            release.countDown();
        }
    }

    /**
     * A handler registration grows the queue from 4 to 6 partitions while the balancer is still
     * computing a plan for 4. That plan must not be applied over the grown queue.
     */
    @Test
    public void growthDuringPlanDropsStalePlan() throws Exception {
        final Set<String> received = ConcurrentHashMap.newKeySet();
        final TestMoveBalancer balancer = new TestMoveBalancer(0, 1);
        balancer.holdFirstCall();
        final BatchQueue<TestItem> queue = BatchQueueManager.create("growth-during-plan",
            BatchQueueConfig.<TestItem>builder()
                .threads(ThreadPolicy.fixed(2))
                .partitions(PartitionPolicy.adaptive())
                .partitionSelector((item, count) -> item.partition % count)
                .balancer(balancer, 3_600_000)
                .bufferSize(100)
                .strategy(BufferStrategy.IF_POSSIBLE)
                .build());
        queue.addHandler(TestItem.class, batch -> batch.forEach(item -> received.add(item.tag)), 4.0);
        try {
            final Thread rebalancer = startRebalance(queue);
            assertTrue(balancer.entered.await(5, TimeUnit.SECONDS));
            queue.addHandler(TestOtherItem.class, batch -> { }, 2.0);
            balancer.release.countDown();
            rebalancer.join(WAIT_MS);
            assertFalse(rebalancer.isAlive());

            assertEquals("[0, 1, 0, 1, 0, 1]", Arrays.toString(queue.getPartitionOwners()),
                "the plan made for 4 partitions is dropped; growth stands");
            assertEveryPartitionListedOnce(queue);
            for (int p = 0; p < 6; p++) {
                queue.produce(new TestItem(p, "marker-" + p));
            }
            assertTrue(waitFor(() -> received.size() == 6, WAIT_MS), "every partition is drained: " + received);
        } finally {
            balancer.release.countDown();
        }
    }

    /**
     * A move completes (partition 2: task 0 -> task 1), then growth adds partitions. Growth must keep
     * partition 2 in task 1's list, even though no later tick moves anything.
     */
    @Test
    public void growthAfterMoveKeepsMovedPartitionDrained() throws Exception {
        final Set<String> received = ConcurrentHashMap.newKeySet();
        final BatchQueue<TestItem> queue = BatchQueueManager.create("growth-after-move",
            BatchQueueConfig.<TestItem>builder()
                .threads(ThreadPolicy.fixed(2))
                .partitions(PartitionPolicy.adaptive())
                .partitionSelector((item, count) -> item.partition % count)
                .balancer(new TestMoveBalancer(2, 1), 3_600_000)
                .bufferSize(100)
                .strategy(BufferStrategy.IF_POSSIBLE)
                .build());
        queue.addHandler(TestItem.class, batch -> batch.forEach(item -> received.add(item.tag)), 4.0);

        queue.rebalance();
        assertEquals("[0, 1, 1, 1]", Arrays.toString(queue.getPartitionOwners()), "the move committed");
        assertEveryPartitionListedOnce(queue);
        queue.produce(new TestItem(2, "before-growth"));
        assertTrue(waitFor(() -> received.contains("before-growth"), WAIT_MS));

        queue.addHandler(TestOtherItem.class, batch -> { }, 2.0);
        assertEquals("[0, 1, 1, 1, 0, 1]", Arrays.toString(queue.getPartitionOwners()),
            "growth keeps the moved partition on task 1");
        assertEveryPartitionListedOnce(queue);

        queue.produce(new TestItem(2, "after-growth"));
        assertTrue(waitFor(() -> received.contains("after-growth"), WAIT_MS),
            "the moved partition is still drained after growth");
    }

    /**
     * Routing by type hash: growing from 3 to 5 partitions changes the type's hash partition to one
     * owned by the other task. Its handler must still never run on two tasks at once, neither two
     * {@code consume()} calls nor {@code consume()} and {@code onIdle()}: rows of one metric, entity
     * and time bucket would be merged by two threads. The scheduler never runs a pass here (one-hour
     * idle delay); the test runs each task's pass itself, so the interleaving is fixed.
     */
    @Test
    public void typeStaysOnOneTaskAcrossGrowth() throws Exception {
        int typeIndex = -1;
        int hash = 0;
        for (int i = 0; i < BenchmarkMetricTypes.MAX_TYPES && typeIndex < 0; i++) {
            hash = BenchmarkMetricTypes.CLASSES[i].hashCode() & 0x7FFFFFFF;
            // Owners are round-robin over two tasks: partition p belongs to task p % 2.
            if (hash % 3 % 2 != hash % 5 % 2) {
                typeIndex = i;
            }
        }
        assumeTrue(typeIndex >= 0, "no test type whose hash partition changes task from 3 to 5 partitions");
        final int firstOwner = hash % 3 % 2;
        final int otherTask = hash % 5 % 2;

        final TestTrackingHandler handler = new TestTrackingHandler();
        final BatchQueue<Object> queue = BatchQueueManager.create("type-across-growth",
            BatchQueueConfig.<Object>builder()
                .threads(ThreadPolicy.fixed(2))
                .partitions(PartitionPolicy.adaptive())
                .bufferSize(100)
                .strategy(BufferStrategy.IF_POSSIBLE)
                .minIdleMs(3_600_000)
                .maxIdleMs(3_600_000)
                .build());
        queue.addHandler(BenchmarkMetricTypes.CLASSES[typeIndex], handler, 3.0);
        assertEquals(3, queue.getPartitionCount());
        final Thread firstPass = new Thread(() -> queue.drainLoop(firstOwner), "test-first-owner-pass");
        firstPass.setDaemon(true);
        try {
            queue.produce(BenchmarkMetricTypes.FACTORIES[typeIndex].create(1));
            firstPass.start();
            assertTrue(handler.entered.await(5, TimeUnit.SECONDS), "task " + firstOwner + " consumes row 1");

            final int other = typeIndex == 0 ? 1 : 0;
            queue.addHandler(BenchmarkMetricTypes.CLASSES[other], batch -> { }, 2.0);
            assertEquals(5, queue.getPartitionCount());
            queue.produce(BenchmarkMetricTypes.FACTORIES[typeIndex].create(2));
            // While task firstOwner is still inside consume(), run the other task's pass.
            queue.drainLoop(otherTask);

            handler.release.countDown();
            firstPass.join(WAIT_MS);
            assertFalse(firstPass.isAlive());
            assertFalse(handler.gateTimedOut.get(), "row 1's callback was held until the other task's pass ran");
            assertEquals(2, handler.rows.get(), "both rows consumed by task " + firstOwner);
            assertEquals(1, handler.maxInFlight.get(),
                "the handler ran on two tasks at once: " + handler.threads);
        } finally {
            handler.release.countDown();
        }
    }

    /**
     * A row of a type produced after its handler was removed (a runtime rule removed under traffic)
     * must not pin the type again: the queue would keep the removed class loaded for good.
     */
    @Test
    public void removedTypeIsNotPinnedAgain() {
        final BatchQueue<TestItem> queue = BatchQueueManager.create("removed-type-pin",
            BatchQueueConfig.<TestItem>builder()
                .threads(ThreadPolicy.fixed(2))
                .partitions(PartitionPolicy.adaptive())
                .bufferSize(100)
                .strategy(BufferStrategy.IF_POSSIBLE)
                .build());
        queue.addHandler(TestItem.class, batch -> { }, 2.0);

        queue.produce(new TestItem(0, "first"));
        assertTrue(queue.isPinned(TestItem.class), "the first produce pins the type");

        queue.removeHandler(TestItem.class);
        assertFalse(queue.isPinned(TestItem.class), "removing the handler drops the pin");

        queue.produce(new TestItem(0, "late"));
        assertFalse(queue.isPinned(TestItem.class), "a late row of the removed type does not pin it again");
    }

    private static void assertEveryPartitionListedOnce(final BatchQueue<?> queue) {
        final int[] owners = queue.getPartitionOwners();
        final int[][] assigned = queue.getAssignedPartitions();
        final int[] listedBy = new int[queue.getPartitionCount()];
        Arrays.fill(listedBy, -1);
        for (int t = 0; t < assigned.length; t++) {
            for (final int p : assigned[t]) {
                assertEquals(-1, listedBy[p], "partition " + p + " listed twice: " + Arrays.deepToString(assigned));
                listedBy[p] = t;
            }
        }
        for (int p = 0; p < listedBy.length; p++) {
            assertTrue(owners[p] >= 0 && owners[p] < assigned.length,
                "partition " + p + " has no valid owner: " + Arrays.toString(owners));
            assertEquals(owners[p], listedBy[p],
                "partition " + p + " not listed by its owner: owners " + Arrays.toString(owners)
                    + ", lists " + Arrays.deepToString(assigned));
        }
    }

    private static void consumeAndRefill(final List<TestItem> batch, final Set<String> received,
                                         final AtomicBoolean refill, final AtomicInteger refills,
                                         final AtomicReference<BatchQueue<TestItem>> queueRef,
                                         final int refillPartition) {
        for (final TestItem item : batch) {
            received.add(item.tag);
            if (item.partition == refillPartition && refill.get()) {
                // Enqueue the next item before returning, so the next pass is never empty.
                refills.incrementAndGet();
                queueRef.get().produce(new TestItem(refillPartition, "refill"));
            }
        }
        LockSupport.parkNanos(TimeUnit.MICROSECONDS.toNanos(200));
    }

    private static Thread startRebalance(final BatchQueue<?> queue) {
        final Thread rebalancer = new Thread(queue::rebalance, "test-rebalance");
        rebalancer.setDaemon(true);
        rebalancer.start();
        return rebalancer;
    }

    /** Returns false if the latch was not released in time; a test that needs the gate asserts it. */
    private static boolean awaitQuietly(final CountDownLatch latch) {
        try {
            return latch.await(30, TimeUnit.SECONDS);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private static boolean waitFor(final BooleanSupplier condition, final long timeoutMs) throws InterruptedException {
        final long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return true;
            }
            Thread.sleep(10);
        }
        return condition.getAsBoolean();
    }

    /**
     * Two tasks, four fixed partitions (task 0: 0 and 2, task 1: 1 and 3). The consumer refills one
     * partition before returning, so the task that owns it never finds an empty pass.
     */
    private static final class TestBusyQueue {
        private final AtomicBoolean refill = new AtomicBoolean(true);
        private final AtomicInteger refills = new AtomicInteger();
        private final Set<String> received = ConcurrentHashMap.newKeySet();
        private final int refillPartition;
        private final BatchQueue<TestItem> queue;

        TestBusyQueue(final String name, final BufferStrategy strategy, final int bufferSize,
                      final int refillPartition, final DrainBalancer balancer) {
            this.refillPartition = refillPartition;
            final AtomicReference<BatchQueue<TestItem>> queueRef = new AtomicReference<>();
            this.queue = BatchQueueManager.create(name,
                BatchQueueConfig.<TestItem>builder()
                    .threads(ThreadPolicy.fixed(2))
                    .partitions(PartitionPolicy.fixed(4))
                    .partitionSelector((item, count) -> item.partition % count)
                    .balancer(balancer, 3_600_000)
                    .bufferSize(bufferSize)
                    .strategy(strategy)
                    .consumer(batch -> consumeAndRefill(batch, received, refill, refills, queueRef, refillPartition))
                    .build());
            queueRef.set(queue);
        }

        void start() {
            queue.produce(new TestItem(refillPartition, "seed"));
            Awaitility.await().atMost(5, TimeUnit.SECONDS).until(() -> refills.get() >= 100);
        }
    }

    /** Proposes the same move on every call; optionally holds the first call until released. */
    private static final class TestMoveBalancer implements DrainBalancer {
        private final int partition;
        private final int toTask;
        private final CountDownLatch entered = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);
        private volatile boolean holdFirst;

        TestMoveBalancer(final int partition, final int toTask) {
            this.partition = partition;
            this.toTask = toTask;
        }

        void holdFirstCall() {
            holdFirst = true;
        }

        @Override
        public int[] assign(final long[] throughput, final int[] currentOwner, final int taskCount) {
            if (holdFirst) {
                holdFirst = false;
                entered.countDown();
                awaitQuietly(release);
            }
            final int[] plan = currentOwner.clone();
            plan[partition] = toTask;
            return plan;
        }
    }

    /** Records how many of its callbacks run at once; holds the first {@code consume()} until released. */
    private static final class TestTrackingHandler implements HandlerConsumer<Object> {
        private final AtomicInteger inFlight = new AtomicInteger();
        private final AtomicInteger maxInFlight = new AtomicInteger();
        private final AtomicInteger rows = new AtomicInteger();
        private final Set<String> threads = ConcurrentHashMap.newKeySet();
        private final CountDownLatch entered = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);
        private final AtomicBoolean gateTimedOut = new AtomicBoolean();

        @Override
        public void consume(final List<Object> data) {
            enter("consume");
            try {
                if (entered.getCount() > 0) {
                    entered.countDown();
                    if (!awaitQuietly(release)) {
                        gateTimedOut.set(true);
                    }
                }
                rows.addAndGet(data.size());
            } finally {
                inFlight.decrementAndGet();
            }
        }

        @Override
        public void onIdle() {
            enter("onIdle");
            inFlight.decrementAndGet();
        }

        private void enter(final String callback) {
            threads.add(callback + "@" + Thread.currentThread().getName());
            maxInFlight.accumulateAndGet(inFlight.incrementAndGet(), Math::max);
        }
    }

    static class TestItem {
        final int partition;
        final String tag;

        TestItem(final int partition, final String tag) {
            this.partition = partition;
            this.tag = tag;
        }
    }

    static final class TestOtherItem extends TestItem {
        TestOtherItem(final int partition, final String tag) {
            super(partition, tag);
        }
    }
}
