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

package org.apache.skywalking.oap.server.core.analysis.worker;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import org.apache.skywalking.oap.server.core.analysis.TimeBucket;
import org.apache.skywalking.oap.server.core.analysis.data.MergableBufferedData;
import org.apache.skywalking.oap.server.core.analysis.data.ReadWriteSafeCache;
import org.apache.skywalking.oap.server.core.analysis.metrics.Metrics;
import org.apache.skywalking.oap.server.core.exporter.ExportEvent;
import org.apache.skywalking.oap.server.core.status.BootingStatus;
import org.apache.skywalking.oap.server.core.status.ClusterStatus;
import org.apache.skywalking.oap.server.core.status.ServerStatusWatcher;
import org.apache.skywalking.oap.server.core.storage.IMetricsDAO;
import org.apache.skywalking.oap.server.core.storage.SessionCacheCallback;
import org.apache.skywalking.oap.server.core.storage.model.Model;
import org.apache.skywalking.oap.server.core.worker.AbstractWorker;
import org.apache.skywalking.oap.server.library.client.request.PrepareRequest;
import org.apache.skywalking.oap.server.library.module.ModuleDefineHolder;
import org.apache.skywalking.oap.server.telemetry.TelemetryModule;
import org.apache.skywalking.oap.server.telemetry.api.CounterMetrics;
import org.apache.skywalking.oap.server.telemetry.api.GaugeMetrics;
import org.apache.skywalking.oap.server.telemetry.api.MetricsCreator;
import org.apache.skywalking.oap.server.telemetry.api.MetricsTag;

/**
 * MetricsPersistentWorker is an extension of {@link PersistenceWorker} and focuses on the Metrics data persistent.
 */
@Slf4j
public class MetricsPersistentWorker extends PersistenceWorker<Metrics> implements ServerStatusWatcher {
    @Getter(AccessLevel.PROTECTED)
    private final Model model;
    private final long storageSessionTimeout;
    private final MetricsSessionCache sessionCache;
    /**
     * The metrics whose previous value could not be read from the storage, waiting for the next flush. They are not
     * put back into {@link #getCache()}, because everything read from there is sent to the down sampling workers.
     */
    private final MergableBufferedData<Metrics> unreadMetrics = new MergableBufferedData<>();
    @Getter(AccessLevel.PROTECTED)
    private final IMetricsDAO metricsDAO;
    private final Optional<AbstractWorker<Metrics>> nextAlarmWorker;
    private final Optional<AbstractWorker<ExportEvent>> nextExportWorker;
    private final Optional<MetricsTransWorker> transWorker;
    private final boolean supportUpdate;
    /**
     * The counter of L2 aggregation.
     */
    @Getter(AccessLevel.PROTECTED)
    private CounterMetrics aggregationCounter;
    /**
     * The counter of metrics reading from Database.
     */
    private CounterMetrics readMetricsCounter;
    /**
     * The counter of metrics cached in-memory.
     */
    private final CounterMetrics cachedMetricsCounter;

    /**
     * The metrics persistent collection cached size
     */
    private final GaugeMetrics collectionCachedSizeGauge;
    /**
     * The counter for the round of persistent.
     */
    private int persistentCounter;
    /**
     * The mod value to control persistent. The MetricsPersistentWorker is driven by the {@link
     * org.apache.skywalking.oap.server.core.storage.PersistenceTimer}. The down sampling level workers only execute in
     * every {@link #persistentMod} periods. And minute level workers execute every time.
     */
    private int persistentMod;
    /**
     * @since 8.7.0 TTL settings from {@link org.apache.skywalking.oap.server.core.CoreModuleConfig#getMetricsDataTTL()}
     */
    @Getter(AccessLevel.PROTECTED)
    private int metricsDataTTL;

    /**
     * The time bucket is 0 or in minute dimensionality of the system in the latest stability status.
     *
     * @since 9.4.0
     */
    private volatile long timeOfLatestStabilitySts = 0;

    // Not going to expose this as a configuration, only for testing purpose
    private final boolean isTestingTTL = "true".equalsIgnoreCase(System.getenv("TESTING_TTL"));

    protected MetricsPersistentWorker(ModuleDefineHolder moduleDefineHolder, Model model, IMetricsDAO metricsDAO,
                                  AbstractWorker<Metrics> nextAlarmWorker, AbstractWorker<ExportEvent> nextExportWorker,
                                  MetricsTransWorker transWorker, boolean supportUpdate,
                                  long storageSessionTimeout, int metricsDataTTL, MetricStreamKind kind) {
        super(moduleDefineHolder, new ReadWriteSafeCache<>(new MergableBufferedData(), new MergableBufferedData()));
        this.model = model;
        this.storageSessionTimeout = storageSessionTimeout;
        this.sessionCache = new MetricsSessionCache(storageSessionTimeout, supportUpdate);
        this.metricsDAO = metricsDAO;
        this.nextAlarmWorker = Optional.ofNullable(nextAlarmWorker);
        this.nextExportWorker = Optional.ofNullable(nextExportWorker);
        this.transWorker = Optional.ofNullable(transWorker);
        this.supportUpdate = supportUpdate;
        this.persistentCounter = 0;
        this.persistentMod = 1;
        this.metricsDataTTL = metricsDataTTL;

        MetricsCreator metricsCreator = moduleDefineHolder.find(TelemetryModule.NAME)
                                                          .provider()
                                                          .getService(MetricsCreator.class);
        aggregationCounter = metricsCreator.createCounter(
            "metrics_aggregation", "The number of rows in aggregation.",
            new MetricsTag.Keys("metricName", "level", "dimensionality"),
            new MetricsTag.Values(model.getName(), "2", model.getDownsampling().getName())
        );
        readMetricsCounter = metricsCreator.createCounter(
            "metrics_persistent_cache", "The counter of metrics status, new or cached.",
            new MetricsTag.Keys("status"), new MetricsTag.Values("new")
        );
        cachedMetricsCounter = metricsCreator.createCounter(
            "metrics_persistent_cache", "The counter of metrics status, new or cached.",
            new MetricsTag.Keys("status"), new MetricsTag.Values("cached")
        );
        collectionCachedSizeGauge =  metricsCreator.createGauge(
            "metrics_persistent_collection_cached_size", "The collection cache size for metrics persistent.",
            new MetricsTag.Keys("metricName", "dimensionality", "kind"),
            new MetricsTag.Values(model.getName(), model.getDownsampling().getName(), kind.name())
        );
    }

    /**
     * Create the leaf and down-sampling MetricsPersistentWorker, no next step.
     */
    MetricsPersistentWorker(ModuleDefineHolder moduleDefineHolder,
                            Model model,
                            IMetricsDAO metricsDAO,
                            boolean supportUpdate,
                            long storageSessionTimeout,
                            int metricsDataTTL,
                            MetricStreamKind kind) {
        this(moduleDefineHolder, model, metricsDAO,
             null, null, null,
             supportUpdate, storageSessionTimeout, metricsDataTTL, kind
        );
        // For a down-sampling metrics, we prolong the session timeout for 4 times, nearly 5 minutes.
        sessionCache.setTimeoutThreshold(storageSessionTimeout * 4);
        // The down sampling level worker executes every 4 periods.
        this.persistentMod = 4;
    }

    /**
     * Accept all metrics data and push them into the queue for serial processing
     */
    @Override
    public void in(Metrics metrics) {
        final var isExpired = metricsDAO.isExpiredCache(model, metrics, System.currentTimeMillis(), metricsDataTTL);
        if (isExpired && !isTestingTTL) {
            log.debug("Receiving expired metrics: {}, time: {}, ignored", metrics.id(), metrics.getTimeBucket());
            return;
        }

        aggregationCounter.inc();
        /*
          Metrics queue processor, merge the received metrics if existing one with same ID(s) and time bucket.
          ID is declared through {@link Object#hashCode()} and {@link Object#equals(Object)} as usual.
         */
        super.onWork(List.of(metrics));
    }

    @Override
    public List<PrepareRequest> buildBatchRequests() {
        if (persistentCounter++ % persistentMod != 0) {
            return Collections.emptyList();
        }
        return buildBatchRequestsUnconditionally();
    }

    /**
     * Unconditional variant of {@link #buildBatchRequests()} that bypasses the
     * {@link #persistentMod} guard. Used by {@link #drainPendingRequests()} for runtime rule
     * hot-remove, where any pending data must be submitted to storage before the worker is
     * dropped — regardless of whether this tick would otherwise be a skip-tick.
     */
    private List<PrepareRequest> buildBatchRequestsUnconditionally() {
        final List<Metrics> newMetrics = getCache().read();
        // Before merging into the unread metrics, which have been sent already.
        transWorker.ifPresent(metricsTransWorker -> newMetrics.forEach(metricsTransWorker::in));
        newMetrics.forEach(unreadMetrics::accept);
        final List<Metrics> lastCollection = unreadMetrics.read();

        long start = System.currentTimeMillis();
        if (lastCollection.size() == 0) {
            return Collections.emptyList();
        }
        // record the size > 0 cache to avoid too much metrics
        collectionCachedSizeGauge.setValue(lastCollection.size());
        /*
         * Hard coded the max size. This only affect the multiIDRead if the data doesn't hit the cache.
         */
        int maxBatchGetSize = 2000;
        final int batchSize = Math.min(maxBatchGetSize, lastCollection.size());
        List<Metrics> metricsList = new ArrayList<>();
        List<PrepareRequest> prepareRequests = new ArrayList<>(lastCollection.size());
        for (Metrics data : lastCollection) {
            metricsList.add(data);

            if (metricsList.size() == batchSize) {
                prepareFlushDataToStorage(metricsList, prepareRequests);
            }
        }

        if (metricsList.size() > 0) {
            prepareFlushDataToStorage(metricsList, prepareRequests);
        }

        if (prepareRequests.size() > 0) {
            log.debug(
                "prepare batch requests for model {}, took time: {}, size: {}", model.getName(),
                System.currentTimeMillis() - start, prepareRequests.size()
            );
        }
        return prepareRequests;
    }

    /**
     * Build given prepareRequests to prepare database flush
     *
     * @param metricsList     the metrics in the last read from the in-memory aggregated cache.
     * @param prepareRequests the results for final execution.
     */
    private void prepareFlushDataToStorage(List<Metrics> metricsList,
                                           List<PrepareRequest> prepareRequests) {
        try {
            final Set<Metrics> failedToRead = loadFromStorage(metricsList);

            long timestamp = System.currentTimeMillis();
            for (Metrics metrics : metricsList) {
                if (failedToRead.contains(metrics)) {
                    continue;
                }
                Metrics cachedMetrics = sessionCache.get(metrics);
                if (cachedMetrics != null) {
                    cachedMetrics.setLastUpdateTimestamp(timestamp);
                    /*
                     * If the metrics is not supportUpdate, defined through MetricsExtension#supportUpdate,
                     * then no merge and further process happens.
                     */
                    if (!supportUpdate) {
                        continue;
                    }
                    /*
                     * Merge metrics into cachedMetrics, change only happens inside cachedMetrics.
                     */
                    final boolean isAbandoned = !cachedMetrics.combine(metrics);
                    if (isAbandoned) {
                        continue;
                    }
                    cachedMetrics.calculate();
                    prepareRequests.add(
                        metricsDAO.prepareBatchUpdate(
                            model,
                            cachedMetrics,
                            new SessionCacheCallback(sessionCache, cachedMetrics)
                        ));
                    nextWorker(cachedMetrics);
                } else {
                    metrics.calculate();
                    prepareRequests.add(
                        metricsDAO.prepareBatchInsert(
                            model,
                            metrics,
                            new SessionCacheCallback(sessionCache, metrics)
                        ));
                    nextWorker(metrics);
                    metrics.setLastUpdateTimestamp(timestamp);
                }

                /*
                 * The `metrics` should be not changed in all above process. Exporter is an async process.
                 */
                nextExportWorker.ifPresent(exportEvenWorker -> exportEvenWorker.in(
                    new ExportEvent(metrics, ExportEvent.EventType.INCREMENT)));
            }
        } catch (Throwable t) {
            log.error(t.getMessage(), t);
        } finally {
            metricsList.clear();
        }
    }

    private void nextWorker(Metrics metrics) {
        nextAlarmWorker.ifPresent(nextAlarmWorker -> nextAlarmWorker.in(metrics));
        nextExportWorker.ifPresent(
            nextExportWorker -> nextExportWorker.in(new ExportEvent(metrics, ExportEvent.EventType.TOTAL)));
    }

    /**
     * Load data from the storage, only load data when the id doesn't exist.
     *
     * @param metrics the metrics to flush.
     * @return the metrics that must not be flushed in this round, because it is unknown whether the storage has them.
     */
    private Set<Metrics> loadFromStorage(List<Metrics> metrics) {
        final long currentTimeMillis = System.currentTimeMillis();
        List<Metrics> notInCacheMetrics =
            metrics.stream()
                   .filter(m -> {
                       final Metrics cachedValue = requireInitialization(m);
                       // the metric is tagged `not in cache`.
                       if (cachedValue == null) {
                           return true;
                       }
                       // The metric is in the cache, but still we have to check
                       // whether the cache is expired due to TTL.
                       // This is a cache-DB inconsistent case:
                       // Metrics keep coming due to traffic, but the entity in the
                       // database has been removed due to TTL.
                       if (!model.isTimeRelativeID()) {
                           // Mostly all updatable metadata level metrics are required to do this check.

                           if (metricsDAO.isExpiredCache(model, cachedValue, currentTimeMillis, metricsDataTTL)) {
                               // The expired metrics should be removed from the context and tagged `not in cache` directly.
                               sessionCache.remove(m);
                               return true;
                           }
                       }

                       return false;
                   })
                   .collect(Collectors.toList());

        readMetricsCounter.inc(notInCacheMetrics.size());
        cachedMetricsCounter.inc(metrics.size() - notInCacheMetrics.size());
        if (notInCacheMetrics.isEmpty()) {
            return Collections.emptySet();
        }
        try {
            metricsDAO.multiGet(model, notInCacheMetrics).forEach(m -> {
                m.setLastUpdateTimestamp(currentTimeMillis);
                sessionCache.put(m);
            });
        } catch (final Exception e) {
            log.error("Failed to load metrics of {} for merging", model.getName(), e);
            keepForNextFlush(notInCacheMetrics, currentTimeMillis);
            return new HashSet<>(notInCacheMetrics);
        }
        return Collections.emptySet();
    }

    /**
     * Keep the metrics for the next flush, instead of writing them as new ones over the values in the storage.
     * They are dropped once they have waited longer than the session timeout, to limit the memory they take when the
     * storage stays unavailable.
     */
    private void keepForNextFlush(final List<Metrics> metrics, final long currentTimeMillis) {
        int dropped = 0;
        for (final Metrics each : metrics) {
            // Not set before the first flush. Later metrics are merged into the kept one, which has the time of its
            // first failure.
            if (each.getLastUpdateTimestamp() == 0) {
                each.setLastUpdateTimestamp(currentTimeMillis);
            } else if (sessionCache.isExpired(each, currentTimeMillis)) {
                dropped++;
                continue;
            }
            unreadMetrics.accept(each);
        }
        if (dropped > 0) {
            log.error("Dropped {} metrics of {}, the storage could not be read before the session timeout",
                      dropped, model.getName());
        }
    }

    @Override
    public void endOfRound() {
        sessionCache.removeExpired();
    }

    /**
     * Return any pending metrics in the in-memory cache as {@link PrepareRequest} batch items,
     * without the {@link #persistentCounter} skip-tick guard. Also invalidates the session cache
     * so the caller can safely drop this worker afterwards.
     *
     * <p>Used for runtime-rule hot-remove: callers execute the returned requests synchronously
     * via {@code IBatchDAO.flush} and then retire the worker. Any samples still in-flight through
     * the L2 queue partition for this metric class after deregistration hit the null-handler path
     * and are dropped by design (structural window). So are the metrics whose previous value can't be
     * read from the storage, as there is no next flush for them.
     *
     * @return the list of prepare requests, possibly empty
     */
    public List<PrepareRequest> drainPendingRequests() {
        final List<PrepareRequest> requests = buildBatchRequestsUnconditionally();
        sessionCache.removeExpired();
        return requests;
    }

    /**
     * Check the metrics whether in the cache, and whether the worker should go further to load from database.
     *
     * @param metrics the metrics in the streaming process.
     * @return metrics in cache or null if try to read the metrics from the database.
     */
    private Metrics requireInitialization(Metrics metrics) {
        final Metrics cached = sessionCache.get(metrics);

        // All cached metrics, it at least had been written once.
        if (cached != null) {
            return cached;
        }

        // If the metrics do not have time bucket relative ID
        // it is treated as high dimensionality metrics.
        // Policy, always try load from the database when miss in the cache.
        if (!model.isTimeRelativeID()) {
            return null;
        }

        // When
        // (1) the time bucket of the server's latest stability status is provided
        //     1.1 The OAP has booted successfully
        //     1.2 The current dimensionality is in minute(timeOfLatestStabilitySts = 0 for other dimensionalities)
        //     1.3 The OAP cluster is rebalanced due to scaling
        // (2) the metrics are from the time after the timeOfLatestStabilitySts.
        // (3) the metrics don't exist in the cache.
        //The kernel should NOT try to load it from the database.
        //
        // Notice, about the condition (2),
        // For the specific minutes of metrics before booted, rebalanced(cluster) and expired from cache,
        // they are expected to load from the database when don't exist in the cache.
        if (timeOfLatestStabilitySts > 0 &&
            metrics.getTimeBucket() > timeOfLatestStabilitySts) {
            final long currentTimeMillis = System.currentTimeMillis();
            long metricsTimestamp = TimeBucket.getTimestamp(metrics.getTimeBucket());
            if (currentTimeMillis - metricsTimestamp > storageSessionTimeout) {
                return null;
            }

            // Return metrics as input to avoid reading from database.
            return metrics;
        }

        return null;
    }

    @Override
    public void onServerBooted(final BootingStatus bootingStatus) {
        timeOfLatestStabilitySts = TimeBucket.getMinuteTimeBucket(
            bootingStatus.getUptime());
    }

    @Override
    public void onClusterRebalanced(final ClusterStatus clusterStatus) {
        timeOfLatestStabilitySts = TimeBucket.getMinuteTimeBucket(
            clusterStatus.getRebalancedTime());
    }
}
