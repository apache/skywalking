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

package org.apache.skywalking.oap.meter.analyzer.v2;

import java.util.Locale;
import org.apache.skywalking.oap.server.core.analysis.meter.MeterSystem;
import org.apache.skywalking.oap.server.core.analysis.meter.ScopeType;
import org.junit.jupiter.api.Test;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/**
 * The meter function name doesn't depend on the JVM's default locale. In a Turkish locale "MIN".toLowerCase() ends in
 * a dotless i (U+0131), and no meter function has that name.
 */
public class AnalyzerLocaleTest {

    @Test
    void functionNameInTurkishLocale() {
        final MeterSystem meterSystem = mock(MeterSystem.class);
        final Locale original = Locale.getDefault();
        Locale.setDefault(Locale.forLanguageTag("tr-TR"));
        try {
            Analyzer.build(
                "http_requests_rate",
                null,
                "http_requests.sum(['service']).service(['service'], Layer.GENERAL).downsampling(SUM_PER_MIN)",
                meterSystem
            );
        } finally {
            Locale.setDefault(original);
        }
        verify(meterSystem).create("http_requests_rate", "sumPerMin", ScopeType.SERVICE);
    }
}
