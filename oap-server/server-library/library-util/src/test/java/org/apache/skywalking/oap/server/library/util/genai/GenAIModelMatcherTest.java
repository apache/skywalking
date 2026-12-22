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

package org.apache.skywalking.oap.server.library.util.genai;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Arrays;
import java.util.Collections;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

public class GenAIModelMatcherTest {

    private GenAIModelMatcher matcher;

    @BeforeEach
    void setUp() {
        GenAIPricingConfig config = new GenAIPricingConfig();

        // OpenAI provider
        GenAIPricingConfig.Provider openai = new GenAIPricingConfig.Provider();
        openai.setProvider("openai");
        openai.setPrefixMatch(Collections.singletonList("gpt"));

        GenAIPricingConfig.Model gpt4o = new GenAIPricingConfig.Model();
        gpt4o.setName("gpt-4o");
        gpt4o.setAliases(Collections.singletonList("gpt-4o-20*"));
        gpt4o.setInputEstimatedCostPerM(2.5);
        gpt4o.setOutputEstimatedCostPerM(10.0);

        GenAIPricingConfig.Model gpt4oMini = new GenAIPricingConfig.Model();
        gpt4oMini.setName("gpt-4o-mini");
        gpt4oMini.setAliases(Collections.singletonList("gpt-4o-mini-20*"));
        gpt4oMini.setInputEstimatedCostPerM(0.15);
        gpt4oMini.setOutputEstimatedCostPerM(0.6);

        openai.setModels(Arrays.asList(gpt4o, gpt4oMini));

        // Anthropic provider with aliases
        GenAIPricingConfig.Provider anthropic = new GenAIPricingConfig.Provider();
        anthropic.setProvider("anthropic");
        anthropic.setPrefixMatch(Collections.singletonList("claude"));

        GenAIPricingConfig.Model sonnet4 = new GenAIPricingConfig.Model();
        sonnet4.setName("claude-4-sonnet");
        sonnet4.setAliases(Arrays.asList("claude-sonnet-4", "claude-sonnet-4-20*"));
        sonnet4.setInputEstimatedCostPerM(3.0);
        sonnet4.setOutputEstimatedCostPerM(15.0);

        GenAIPricingConfig.Model sonnet45 = new GenAIPricingConfig.Model();
        sonnet45.setName("claude-4.5-sonnet");
        sonnet45.setAliases(Arrays.asList("claude-sonnet-4-5", "claude-sonnet-4-5-20*"));
        sonnet45.setInputEstimatedCostPerM(3.0);
        sonnet45.setOutputEstimatedCostPerM(15.0);

        GenAIPricingConfig.Model haiku35 = new GenAIPricingConfig.Model();
        haiku35.setName("claude-3.5-haiku");
        haiku35.setAliases(Arrays.asList("claude-haiku-3-5", "claude-haiku-3-5-20*"));
        haiku35.setInputEstimatedCostPerM(0.8);
        haiku35.setOutputEstimatedCostPerM(4.0);

        anthropic.setModels(Arrays.asList(sonnet4, sonnet45, haiku35));

        // DeepSeek provider (exact match, no aliases)
        GenAIPricingConfig.Provider deepseek = new GenAIPricingConfig.Provider();
        deepseek.setProvider("deepseek");
        deepseek.setPrefixMatch(Collections.singletonList("deepseek"));

        GenAIPricingConfig.Model dsChat = new GenAIPricingConfig.Model();
        dsChat.setName("deepseek-chat");
        dsChat.setInputEstimatedCostPerM(0.28);
        dsChat.setOutputEstimatedCostPerM(0.42);

        deepseek.setModels(Collections.singletonList(dsChat));

        config.setProviders(Arrays.asList(openai, anthropic, deepseek));
        matcher = GenAIModelMatcher.build(config);
    }

    @Test
    void testProviderPrefixMatch() {
        assertEquals("openai", matcher.match("gpt-4o").getProvider());
        assertEquals("openai", matcher.match("gpt-4o-2024-08-06").getProvider());
        assertEquals("anthropic", matcher.match("claude-sonnet-4-20250514").getProvider());
        assertEquals("anthropic", matcher.match("claude-4-sonnet").getProvider());
        assertEquals("deepseek", matcher.match("deepseek-chat").getProvider());
        assertEquals("unknown", matcher.match("totally-unknown").getProvider());
    }

    @Test
    void testModelPrefixMatch() {
        // OpenAI: date-stamped response model matches config entry via prefix
        GenAIModelMatcher.MatchResult result = matcher.match("gpt-4o-2024-08-06");
        assertNotNull(result.getModelConfig());
        assertEquals("gpt-4o", result.getModelConfig().getName());
        assertEquals(2.5, result.getModelConfig().getInputEstimatedCostPerM(), 0.001);

        result = matcher.match("gpt-4o-mini-2024-07-18");
        assertNotNull(result.getModelConfig());
        assertEquals("gpt-4o-mini", result.getModelConfig().getName());
        assertEquals(0.15, result.getModelConfig().getInputEstimatedCostPerM(), 0.001);
    }

    @Test
    void testAliasMatch() {
        GenAIModelMatcher.MatchResult result = matcher.match("claude-sonnet-4-20250514");
        assertNotNull(result.getModelConfig());
        assertEquals("claude-4-sonnet", result.getModelConfig().getName());
        assertEquals(3.0, result.getModelConfig().getInputEstimatedCostPerM(), 0.001);

        result = matcher.match("claude-sonnet-4-5-20250620");
        assertNotNull(result.getModelConfig());
        assertEquals("claude-4.5-sonnet", result.getModelConfig().getName());

        result = matcher.match("claude-haiku-3-5-20241022");
        assertNotNull(result.getModelConfig());
        assertEquals("claude-3.5-haiku", result.getModelConfig().getName());
    }

    @Test
    void testOriginalNameStillWorks() {
        // Client agent path uses original config names
        GenAIModelMatcher.MatchResult result = matcher.match("claude-4-sonnet");
        assertNotNull(result.getModelConfig());
        assertEquals("claude-4-sonnet", result.getModelConfig().getName());

        result = matcher.match("gpt-4o");
        assertNotNull(result.getModelConfig());
        assertEquals("gpt-4o", result.getModelConfig().getName());
    }

    @Test
    void testExactMatchWithNoSuffix() {
        GenAIModelMatcher.MatchResult result = matcher.match("deepseek-chat");
        assertNotNull(result.getModelConfig());
        assertEquals("deepseek-chat", result.getModelConfig().getName());
        assertEquals(0.28, result.getModelConfig().getInputEstimatedCostPerM(), 0.001);
    }

    @Test
    void namesAndAliasesWithoutWildcardsOnlyMatchExactly() {
        assertNull(matcher.match("deepseek-chat-v2").getModelConfig());
        assertNull(matcher.match("claude-sonnet-4-latest").getModelConfig());
        assertEquals("claude-4-sonnet", matcher.match("claude-sonnet-4").getModelConfig().getName());
    }

    @Test
    void exactMatchWinsOverTheLongestWildcard() {
        final GenAIPricingConfig.Provider provider = new GenAIPricingConfig.Provider();
        provider.setProvider("A");
        final GenAIPricingConfig.Model family = new GenAIPricingConfig.Model();
        family.setName("model-*");
        final GenAIPricingConfig.Model dated = new GenAIPricingConfig.Model();
        dated.setName("model-20*");
        final GenAIPricingConfig.Model exact = new GenAIPricingConfig.Model();
        exact.setName("model-20");
        provider.setModels(Arrays.asList(exact, dated, family));
        final GenAIPricingConfig config = new GenAIPricingConfig();
        config.getProviders().add(provider);
        final GenAIModelMatcher prices = GenAIModelMatcher.build(config);

        assertEquals(exact, prices.match("model-20").getModelConfig());
        assertEquals(exact, prices.match("model-20", "B").getModelConfig());
        assertEquals(dated, prices.match("model-2026").getModelConfig());
        assertEquals(family, prices.match("model-other").getModelConfig());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void sharedPricesRequireAMatchingDeclaredProvider(final boolean reverse) {
        final GenAIPricingConfig.Provider a = sharedModelProvider("A", 1);
        final GenAIPricingConfig.Provider b = sharedModelProvider("B", 8);
        a.getPrefixMatch().add("shared");
        final GenAIPricingConfig config = new GenAIPricingConfig();
        config.setProviders(reverse ? Arrays.asList(b, a) : Arrays.asList(a, b));
        final GenAIModelMatcher prices = GenAIModelMatcher.build(config);

        assertEquals("A", prices.match("shared").getProvider());
        for (final String model : Arrays.asList("shared", "alias-2026")) {
            assertEquals(1, prices.match(model, "A").getModelConfig().getInputEstimatedCostPerM());
            assertEquals(8, prices.match(model, "B").getModelConfig().getInputEstimatedCostPerM());
            assertNull(prices.match(model).getModelConfig());
            assertNull(prices.match(model, "C").getModelConfig());
        }
    }

    private static GenAIPricingConfig.Provider sharedModelProvider(final String name, final double inputCost) {
        final GenAIPricingConfig.Provider provider = new GenAIPricingConfig.Provider();
        provider.setProvider(name);
        final GenAIPricingConfig.Model model = new GenAIPricingConfig.Model();
        model.setName("shared");
        model.setInputEstimatedCostPerM(inputCost);
        model.getAliases().add("alias-20*");
        provider.getModels().add(model);
        return provider;
    }

    @Test
    void testUnknownModel() {
        GenAIModelMatcher.MatchResult result = matcher.match("totally-unknown-model");
        assertNull(result.getModelConfig());
        assertEquals("unknown", result.getProvider());
    }

    @Test
    void testNullAndEmpty() {
        assertEquals("unknown", matcher.match(null).getProvider());
        assertNull(matcher.match(null).getModelConfig());
        assertEquals("unknown", matcher.match("").getProvider());
        assertNull(matcher.match("").getModelConfig());
    }
}
