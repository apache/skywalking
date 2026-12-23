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

package org.apache.skywalking.oap.server.starter;

import java.util.Locale;
import org.apache.skywalking.oap.server.core.RunningMode;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mockStatic;

public class OAPServerBootstrapTest {

    /**
     * The running mode is the first thing the boot reads. Failing there stops {@link OAPServerBootstrap#start()}
     * before it loads any module, and shows that the default locale is set by then.
     */
    @Test
    void startSetsEnglishAsDefaultLocale() {
        final Locale original = Locale.getDefault();
        Locale.setDefault(Locale.forLanguageTag("tr-TR"));
        try (MockedStatic<RunningMode> runningMode = mockStatic(RunningMode.class)) {
            runningMode.when(() -> RunningMode.setMode(any())).thenThrow(new StopBootException());

            assertThrows(StopBootException.class, OAPServerBootstrap::start);

            assertEquals(Locale.ENGLISH, Locale.getDefault());
            assertEquals(Locale.ENGLISH, Locale.getDefault(Locale.Category.FORMAT));
        } finally {
            Locale.setDefault(original);
        }
    }

    private static class StopBootException extends RuntimeException {
    }
}
