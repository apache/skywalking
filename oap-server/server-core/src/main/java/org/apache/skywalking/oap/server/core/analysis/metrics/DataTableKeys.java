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

package org.apache.skywalking.oap.server.core.analysis.metrics;

/**
 * Shared DataTable keys. Percentile and histogram tables are keyed by small numbers and rank labels, and a new String
 * for each key in each row made the keys a large part of every such row's heap.
 */
final class DataTableKeys {
    // Percentile buckets are latency / precision: with the usual precision of 10 ms this covers 10 seconds.
    private static final String[] NUMBERS = new String[1024];
    private static final String[] PERCENTILE_LABELS = new String[PercentileMetrics2.RANKS.length];

    static {
        for (int i = 0; i < NUMBERS.length; i++) {
            NUMBERS[i] = String.valueOf(i);
        }
        for (int i = 0; i < PercentileMetrics2.RANKS.length; i++) {
            final DataLabel label = new DataLabel();
            label.put(DataLabel.PERCENTILE_LABEL_NAME, String.valueOf(PercentileMetrics2.RANKS[i]));
            PERCENTILE_LABELS[i] = label.toString();
        }
    }

    private DataTableKeys() {
    }

    static String of(int number) {
        return number >= 0 && number < NUMBERS.length ? NUMBERS[number] : String.valueOf(number);
    }

    /**
     * @return the label of PercentileMetrics2.RANKS[rankIndex], as DataLabel writes it, for example {p=50}
     */
    static String percentileLabel(int rankIndex) {
        return PERCENTILE_LABELS[rankIndex];
    }

    /**
     * @return the shared instance equal to the key when there is one, otherwise the key itself
     */
    static String canonical(String key) {
        final int length = key.length();
        if (length > 0 && length <= 4 && isDigits(key)) {
            final int number = Integer.parseInt(key);
            if (number < NUMBERS.length && NUMBERS[number].equals(key)) {
                return NUMBERS[number];
            }
            return key;
        }
        if (length > 0 && key.charAt(0) == '{') {
            for (String label : PERCENTILE_LABELS) {
                if (label.equals(key)) {
                    return label;
                }
            }
        }
        return key;
    }

    private static boolean isDigits(String key) {
        for (int i = 0; i < key.length(); i++) {
            final char c = key.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
        }
        return true;
    }
}
