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

package org.apache.skywalking.oap.server.starter.config;

import java.io.IOException;
import org.apache.skywalking.oap.server.library.util.genai.GenAIModelMatcher;
import org.apache.skywalking.oap.server.library.util.genai.GenAIPricingConfig;
import org.apache.skywalking.oap.server.library.util.genai.GenAIPricingConfigLoader;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GenAIPricingTest {
    @Test
    void bundledPricesDistinguishDatedModelsFromOtherVariants() {
        final GenAIModelMatcher matcher = GenAIModelMatcher.getInstance();
        for (final String name : new String[]{"gpt-4.1-mini", "gpt-4.1-mini-2025-04-14"}) {
            final GenAIPricingConfig.Model model = matcher.match(name).getModelConfig();
            assertEquals("gpt-4.1-mini", model.getName());
            assertEquals(0.4, model.getInputEstimatedCostPerM());
            assertEquals(1.6, model.getOutputEstimatedCostPerM());
        }
        assertEquals("gpt-5.4", matcher.match("gpt-5.4-2026-03-05").getModelConfig().getName());
        assertEquals("qwen3.5-plus", matcher.match("qwen3.5-plus-2026-04-20").getModelConfig().getName());
        assertEquals("qwen3.5-flash", matcher.match("qwen3.5-flash-2026-02-23").getModelConfig().getName());
        assertNull(matcher.match("gpt-5.4-unknown").getModelConfig());
        assertNull(matcher.match("gpt-5-codex").getModelConfig());
    }

    @Test
    void retiredModelsKeepTheirProviderWithoutABundledPrice() {
        final GenAIModelMatcher matcher = GenAIModelMatcher.getInstance();
        final GenAIModelMatcher.MatchResult result = matcher.match("hunyuan-a13b");
        assertEquals("tencent", result.getProvider());
        assertNull(result.getModelConfig());
        assertNull(matcher.match("gpt-5").getModelConfig());
        assertNull(matcher.match("gpt-5-2025-08-07").getModelConfig());
    }

    @Test
    void everyBundledModelIsPricedAndBelongsToItsProvider() throws IOException {
        final GenAIModelMatcher matcher = GenAIModelMatcher.getInstance();
        for (final GenAIPricingConfig.Provider provider : GenAIPricingConfigLoader.load().getProviders()) {
            if ("ollama".equals(provider.getProvider())) {
                // A template for self-hosted models, which have no public price
                continue;
            }
            assertFalse(provider.getModels().isEmpty(), provider.getProvider());
            for (final GenAIPricingConfig.Model model : provider.getModels()) {
                final GenAIModelMatcher.MatchResult result = matcher.match(model.getName());
                assertEquals(provider.getProvider(), result.getProvider(), model.getName());
                assertEquals(model.getName(), result.getModelConfig().getName());
                assertTrue(model.getInputEstimatedCostPerM() > 0, model.getName());
                assertTrue(model.getOutputEstimatedCostPerM() > 0, model.getName());
            }
        }
    }
}
