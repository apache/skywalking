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

package org.apache.skywalking.oap.server.core.storage.model;

import lombok.Getter;
import lombok.RequiredArgsConstructor;
import org.apache.skywalking.oap.server.core.storage.annotation.BanyanDB;

/**
 * BanyanDBExtension represents extra metadata for columns, but specific for BanyanDB usages.
 *
 * @since 9.1.0
 */
@RequiredArgsConstructor
public class BanyanDBExtension {
    /**
     * SeriesID is used to group time series data per metric of one entity. See {@link
     * BanyanDB.Measure.SeriesID#index()}.
     *
     * @since 9.1.0 moved into BanyanDBExtension
     * @since 9.0.0 added into {@link ModelColumn}
     */
    @Getter
    private final int seriesIDIdx;

    @Getter
    private final int shardingKeyIdx;

    /**
     * {@link BanyanDB.Stream.NoIndexing} and {@link BanyanDB.Trace.InSpanPayloadOnly} exist to override
     * {@link ModelColumn#shouldIndex()}, or be the same as {@link ModelColumn#shouldIndex()}.
     *
     * @since 9.1.0
     */
    private final boolean shouldIndex;

    /**
     * indexType is the type of index built for a {@link ModelColumn} in BanyanDB.
     *
     * @since 9.3.0
     */
    @Getter
    private final BanyanDB.Stream.IndexRule.IndexType indexType;

    /**
     * A column belong to a measure's field.
     */
    @Getter
    private final boolean isMeasureField;

    /**
     * The analyzer policy appointed to fuzzy query, especially for BanyanDB.
     * See {@link BanyanDB.Measure.MatchQuery}.
     */
    @Getter
    private final BanyanDB.AnalyzerType analyzer;

    /**
     * Enable sort for this column. See {@link BanyanDB.Measure.EnableSort}.
     */
    @Getter
    private final boolean enableSort;

    /**
     * A trace model gives this column no tag: it is the span payload, {@link BanyanDB.Trace.DataBinary}, or held only
     * inside it, {@link BanyanDB.Trace.InSpanPayloadOnly}. Every other column of a trace model is a tag.
     */
    @Getter
    private final boolean spanPayload;

    public BanyanDBExtension(final int seriesIDIdx,
                             final int shardingKeyIdx,
                             final boolean shouldIndex,
                             final BanyanDB.Stream.IndexRule.IndexType indexType,
                             final boolean isMeasureField,
                             final BanyanDB.AnalyzerType analyzer,
                             final boolean enableSort) {
        this(seriesIDIdx, shardingKeyIdx, shouldIndex, indexType, isMeasureField, analyzer, enableSort, false);
    }

    /**
     * @return true if this column is a part of SeriesID
     */
    public boolean isSeriesID() {
        return this.seriesIDIdx > -1;
    }

    /**
     * @return true if this column is a part of sharding key
     */
    public boolean isShardingKey() {
        return this.shardingKeyIdx > -1;
    }

    /**
     * @return true if this column should be indexing in the BanyanDB
     */
    public boolean shouldIndex() {
        return shouldIndex;
    }
}
