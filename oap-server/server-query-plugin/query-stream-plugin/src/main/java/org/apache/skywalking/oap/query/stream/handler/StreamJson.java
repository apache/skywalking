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

package org.apache.skywalking.oap.query.stream.handler;

import com.fasterxml.jackson.annotation.JsonAutoDetect;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.PropertyAccessor;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.exc.UnrecognizedPropertyException;
import com.fasterxml.jackson.databind.json.JsonMapper;
import java.io.IOException;
import java.util.Collections;
import java.util.Iterator;
import java.util.stream.Collectors;
import org.apache.skywalking.oap.server.core.query.type.Span;

/**
 * The JSON of the stream routes. The GraphQL types are read and written by their fields, which are named as the GraphQL
 * fields are; the accessors are not always, such as {@code isError} of a span.
 */
final class StreamJson {
    private static final ObjectMapper MAPPER =
        JsonMapper.builder()
                  .visibility(PropertyAccessor.ALL, JsonAutoDetect.Visibility.NONE)
                  .visibility(PropertyAccessor.FIELD, JsonAutoDetect.Visibility.ANY)
                  .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                  .enable(DeserializationFeature.FAIL_ON_NUMBERS_FOR_ENUMS)
                  // As the GraphQL Int and Boolean, which take neither 0.5 nor "10".
                  .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
                  .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
                  .addMixIn(Span.class, GraphQLSpan.class)
                  .build();

    private StreamJson() {
    }

    /**
     * Read a request, {@code {"condition": {...}, "follow": false}}.
     *
     * @param body          the request body
     * @param conditionType the type of the condition
     * @param <C>           the type of the condition
     * @return the request, whose condition is not null
     * @throws BadStreamRequestException if the body is not such a request, or has a field that is not known
     */
    static <C> StreamRequest<C> readRequest(final byte[] body,
                                            final Class<C> conditionType) throws BadStreamRequestException {
        try {
            final JsonNode request = MAPPER.readTree(body);
            if (!request.isObject()) {
                throw new BadStreamRequestException("the body is not a JSON object");
            }
            for (final Iterator<String> names = request.fieldNames(); names.hasNext(); ) {
                final String name = names.next();
                if (!"condition".equals(name) && !"follow".equals(name)) {
                    throw new BadStreamRequestException("unknown field " + name);
                }
            }
            final JsonNode follow = request.path("follow");
            if (!follow.isMissingNode() && !follow.isNull() && !follow.isBoolean()) {
                throw new BadStreamRequestException("follow is neither true nor false");
            }
            if (!request.path("condition").isObject()) {
                throw new BadStreamRequestException("condition is required, and is an object");
            }
            return new StreamRequest<>(
                MAPPER.treeToValue(request.get("condition"), conditionType), follow.asBoolean());
        } catch (JsonMappingException e) {
            // Its message names the Java types, which mean nothing to the caller.
            final String field = e.getPath()
                                  .stream()
                                  .map(step -> step.getFieldName() == null
                                      ? String.valueOf(step.getIndex()) : step.getFieldName())
                                  .collect(Collectors.joining("."));
            throw new BadStreamRequestException(e instanceof UnrecognizedPropertyException
                                                    ? "unknown field condition." + field
                                                    : "the value of condition." + field + " is not valid");
        } catch (JsonProcessingException e) {
            throw new BadStreamRequestException("the body is not valid JSON: " + e.getOriginalMessage());
        } catch (IOException e) {
            throw new BadStreamRequestException("the body cannot be read: " + e.getMessage());
        }
    }

    /**
     * @param name  the type of the event
     * @param value its members
     * @return the event as one line, without a line break
     */
    static byte[] writeEvent(final String name, final Object value) throws JsonProcessingException {
        return MAPPER.writeValueAsBytes(Collections.singletonMap(name, value));
    }

    static byte[] write(final Object value) throws JsonProcessingException {
        return MAPPER.writeValueAsBytes(value);
    }

    /**
     * The fields of {@link Span} that are not in the GraphQL type.
     */
    private abstract static class GraphQLSpan {
        @JsonIgnore
        private boolean isRoot;
        @JsonIgnore
        private String segmentSpanId;
        @JsonIgnore
        private String segmentParentSpanId;
    }
}
