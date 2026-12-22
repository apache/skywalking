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

import lombok.Data;
import org.apache.skywalking.oap.server.library.util.StringUtil;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Trie-based matcher for GenAI provider and model name resolution.
 * Provider identification uses the longest configured prefix. Pricing uses exact names and aliases
 * first, then the longest prefix explicitly marked with a trailing {@code *}.
 * Supports model aliases so a single pricing entry can match multiple naming conventions
 * (e.g., "claude-4-sonnet" from client agents and "claude-sonnet-4" from Anthropic API).
 */
public class GenAIModelMatcher {
    private static final String UNKNOWN = "unknown";
    private final TrieNode providerTrie;
    private final TrieNode modelTrie;

    private static volatile GenAIModelMatcher INSTANCE;

    private static final MatchResult UNKNOWN_RESULT = new MatchResult(UNKNOWN, null);

    private GenAIModelMatcher(TrieNode providerTrie, TrieNode modelTrie) {
        this.providerTrie = providerTrie;
        this.modelTrie = modelTrie;
    }

    /**
     * Get the singleton instance. Lazily initialized from {@code gen-ai-config.yml}
     * on first access.
     */
    public static GenAIModelMatcher getInstance() {
        if (INSTANCE == null) {
            synchronized (GenAIModelMatcher.class) {
                if (INSTANCE == null) {
                    try {
                        INSTANCE = build(GenAIPricingConfigLoader.load());
                    } catch (IOException e) {
                        throw new RuntimeException(
                            "Failed to load gen-ai-config.yml for GenAIModelMatcher", e);
                    }
                }
            }
        }
        return INSTANCE;
    }

    @Data
    private static class TrieNode {
        private final Map<Character, TrieNode> children = new HashMap<>();
        private String providerName;
        private Map<String, GenAIPricingConfig.Model> exactModels;
        private Map<String, GenAIPricingConfig.Model> prefixModels;
    }

    @Data
    public static class MatchResult {
        private final String provider;
        private final GenAIPricingConfig.Model modelConfig;

        public MatchResult(String provider, GenAIPricingConfig.Model modelConfig) {
            this.provider = provider;
            this.modelConfig = modelConfig;
        }

        public String getProvider() {
            return provider;
        }

        public GenAIPricingConfig.Model getModelConfig() {
            return modelConfig;
        }
    }

    public static GenAIModelMatcher build(GenAIPricingConfig config) {
        final TrieNode providerTrie = new TrieNode();
        final TrieNode modelTrie = new TrieNode();

        for (GenAIPricingConfig.Provider p : config.getProviders()) {
            List<String> prefixes = p.getPrefixMatch();
            if (prefixes != null) {
                for (String prefix : prefixes) {
                    if (prefix == null || prefix.isEmpty()) continue;
                    insertProvider(providerTrie, prefix, p.getProvider());
                }
            }

            List<GenAIPricingConfig.Model> models = p.getModels();
            if (models != null) {
                for (GenAIPricingConfig.Model model : models) {
                    if (model.getName() != null) {
                        insertModel(modelTrie, model.getName(), p.getProvider(), model);
                    }
                    List<String> aliases = model.getAliases();
                    if (aliases != null) {
                        for (String alias : aliases) {
                            if (alias != null && !alias.isEmpty()) {
                                insertModel(modelTrie, alias, p.getProvider(), model);
                            }
                        }
                    }
                }
            }
        }

        return new GenAIModelMatcher(providerTrie, modelTrie);
    }

    private static void insertProvider(TrieNode root, String key, String providerName) {
        TrieNode current = root;
        for (int i = 0; i < key.length(); i++) {
            current = current.children.computeIfAbsent(key.charAt(i), k -> new TrieNode());
        }
        current.providerName = providerName;
    }

    private static void insertModel(final TrieNode root, final String key, final String provider,
                                    final GenAIPricingConfig.Model model) {
        final boolean prefix = key.endsWith("*");
        final int length = prefix ? key.length() - 1 : key.length();
        TrieNode current = root;
        for (int i = 0; i < length; i++) {
            current = current.children.computeIfAbsent(key.charAt(i), k -> new TrieNode());
        }
        if (prefix) {
            if (current.prefixModels == null) {
                current.prefixModels = new HashMap<>();
            }
            current.prefixModels.put(provider, model);
        } else {
            if (current.exactModels == null) {
                current.exactModels = new HashMap<>();
            }
            current.exactModels.put(provider, model);
        }
    }

    /**
     * Infer the provider from the model name without using it to choose among prices.
     *
     * @param modelName the model name to match (e.g., "gpt-4o-2024-08-06", "claude-sonnet-4-20250514")
     * @return match result containing the provider name and model pricing config (if found)
     */
    public MatchResult match(String modelName) {
        return match(modelName, null);
    }

    /**
     * Choose the best model match before considering the provider. Only a provider declared on the span
     * can disambiguate a match shared by multiple providers.
     *
     * @param modelName the model name to match
     * @param declaredProvider the provider or legacy system from the span, if present
     * @return the declared or inferred provider and the matched pricing, if any
     */
    public MatchResult match(final String modelName, final String declaredProvider) {
        final boolean declared = StringUtil.isNotBlank(declaredProvider);
        if (modelName == null || modelName.isEmpty()) {
            return declared ? new MatchResult(declaredProvider, null) : UNKNOWN_RESULT;
        }

        final String provider = declared ? declaredProvider : longestPrefixProvider(modelName);
        final Map<String, GenAIPricingConfig.Model> models = matchModels(modelName);
        if (models == null) {
            return new MatchResult(provider, null);
        }
        if (models.size() == 1) {
            return new MatchResult(provider, models.values().iterator().next());
        }
        return new MatchResult(provider, declared ? models.get(declaredProvider) : null);
    }

    private String longestPrefixProvider(String input) {
        TrieNode current = providerTrie;
        String matched = UNKNOWN;
        for (int i = 0; i < input.length(); i++) {
            current = current.children.get(input.charAt(i));
            if (current == null) break;
            if (current.providerName != null) {
                matched = current.providerName;
            }
        }
        return matched;
    }

    private Map<String, GenAIPricingConfig.Model> matchModels(final String input) {
        TrieNode current = modelTrie;
        Map<String, GenAIPricingConfig.Model> matched = current.prefixModels;
        for (int i = 0; i < input.length(); i++) {
            current = current.children.get(input.charAt(i));
            if (current == null) {
                return matched;
            }
            if (current.prefixModels != null) {
                matched = current.prefixModels;
            }
        }
        return current.exactModels != null ? current.exactModels : matched;
    }
}
