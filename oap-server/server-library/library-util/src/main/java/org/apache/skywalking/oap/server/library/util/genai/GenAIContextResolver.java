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

import java.util.Map;
import java.util.Set;
import lombok.Data;
import org.apache.skywalking.oap.server.library.util.StringUtil;

public final class GenAIContextResolver {
    /**
     * The {@code gen_ai.operation.name} values of the OpenTelemetry GenAI conventions that describe no model call of
     * their own. Their spans can repeat the model and the token usage of the model calls under them, or of a call
     * made earlier, so counting them counts the same tokens twice. A name outside the conventions is not listed and
     * stays counted, since an instrumentation may have made it up for a model call.
     */
    private static final Set<String> NON_MODEL_CALL_OPERATIONS = Set.of(
        "fetch_response",
        "create_agent",
        "execute_tool",
        "plan",
        "retrieval",
        "user_speech",
        "search_memory",
        "create_memory",
        "update_memory",
        "upsert_memory",
        "delete_memory",
        "create_memory_store",
        "delete_memory_store"
    );
    /**
     * {@code invoke_agent}, {@code invoke_workflow}, {@code invoke_runner} and the conventions' open
     * {@code invoke_{framework_entrypoint}} pattern.
     */
    private static final String INVOKE_OPERATION_PREFIX = "invoke_";

    private GenAIContextResolver() {
    }

    public static boolean isModelCall(final String operationName) {
        return StringUtil.isBlank(operationName)
            || (!operationName.startsWith(INVOKE_OPERATION_PREFIX) && !NON_MODEL_CALL_OPERATIONS.contains(operationName));
    }

    public static Result resolve(final Map<String, String> attributes) {
        return resolve(attributes, GenAIModelMatcher.getInstance());
    }

    static Result resolve(final Map<String, String> attributes,
                          final GenAIModelMatcher modelMatcher) {
        final String modelName = attributes.get(GenAISemanticAttributes.RESPONSE_MODEL);
        final String declaredProvider = attributes.get(GenAISemanticAttributes.PROVIDER_NAME);
        final String legacySystem = attributes.get(GenAISemanticAttributes.SYSTEM_NAME);
        final GenAIModelMatcher.MatchResult modelMatch = modelMatcher.match(modelName);

        final String providerName;
        if (StringUtil.isNotBlank(declaredProvider)) {
            providerName = declaredProvider;
        } else if (StringUtil.isNotBlank(legacySystem)) {
            providerName = legacySystem;
        } else if (modelMatch.hasMatchedProvider()) {
            providerName = modelMatch.getProvider();
        } else {
            providerName = modelMatch.getProvider();
        }
        return new Result(providerName, modelName);
    }

    @Data
    public static class Result {
        private final String providerName;
        private final String modelName;
    }
}
