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

import com.linecorp.armeria.common.AggregatedHttpRequest;
import com.linecorp.armeria.common.HttpResponse;
import com.linecorp.armeria.common.HttpStatus;
import com.linecorp.armeria.server.ServiceRequestContext;
import com.linecorp.armeria.server.annotation.Blocking;
import com.linecorp.armeria.server.annotation.Post;
import io.fabric8.kubernetes.client.KubernetesClient;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import lombok.RequiredArgsConstructor;
import org.apache.skywalking.oap.server.core.analysis.manual.instance.InstanceTraffic.PropertyUtil;
import org.apache.skywalking.oap.server.core.query.MetadataQueryService;
import org.apache.skywalking.oap.server.core.query.input.OndemandLogQueryCondition;
import org.apache.skywalking.oap.server.core.query.stream.QueryStreamOptions;
import org.apache.skywalking.oap.server.core.query.type.Attribute;
import org.apache.skywalking.oap.server.core.query.type.ServiceInstance;
import org.apache.skywalking.oap.server.library.util.StringUtil;

/**
 * {@code POST /query/stream/pod-logs}: the log of a container of the Pod that a service instance runs in, as the GraphQL
 * {@code ondemandPodLogs} returns it for the same condition, or followed.
 */
@Blocking
@RequiredArgsConstructor
public class PodLogStreamHandler {
    private final StreamResponder responder;
    private final MetadataQueryService metadataQueryService;
    private final Supplier<KubernetesClient> kubernetesClient;

    @Post("/query/stream/pod-logs")
    public HttpResponse podLogs(final ServiceRequestContext ctx, final AggregatedHttpRequest request) {
        final StreamRequest<OndemandLogQueryCondition> body;
        final Predicate<String> contentFilter;
        try {
            body = StreamJson.readRequest(request.content().array(), OndemandLogQueryCondition.class);
            validate(body.getCondition());
            contentFilter = contentFilter(body.getCondition());
        } catch (BadStreamRequestException e) {
            return StreamResponse.problem(HttpStatus.BAD_REQUEST, e.getMessage());
        }
        return responder.respond(
            ctx, "pod-logs", "log", body.isFollow(),
            options -> openLog(body.getCondition(), contentFilter, body.isFollow(), options));
    }

    private PodLogStream openLog(final OndemandLogQueryCondition condition, final Predicate<String> contentFilter,
                                 final boolean follow, final QueryStreamOptions options) throws IOException {
        // The lookups count toward the time of the stream.
        final long deadlineNanos = System.nanoTime() + options.getTimeout().toNanos();
        final ServiceInstance instance = metadataQueryService.getInstance(condition.getServiceInstanceId());
        if (instance == null) {
            throw new StreamSourceNotFoundException("the service instance does not exist");
        }
        String namespace = null;
        String pod = null;
        for (final Attribute attribute : instance.getAttributes()) {
            if (PropertyUtil.NAMESPACE.equals(attribute.getName())) {
                namespace = attribute.getValue();
            } else if (PropertyUtil.POD.equals(attribute.getName())) {
                pod = attribute.getValue();
            }
        }
        if (StringUtil.isEmpty(namespace) || StringUtil.isEmpty(pod)) {
            throw new StreamSourceNotFoundException(
                "the service instance has no Pod, its properties need both namespace and pod");
        }
        return new PodLogStream(
            kubernetesClient.get(), namespace, pod, condition, contentFilter, follow, deadlineNanos,
            options.getProgressInterval());
    }

    private static void validate(final OndemandLogQueryCondition condition) throws BadStreamRequestException {
        if (StringUtil.isBlank(condition.getServiceInstanceId())) {
            throw new BadStreamRequestException("condition.serviceInstanceId is required");
        }
        if (StringUtil.isBlank(condition.getContainer())) {
            throw new BadStreamRequestException("condition.container is required");
        }
        if (condition.getDuration() == null) {
            throw new BadStreamRequestException("condition.duration is required");
        }
        DurationValidator.validate("duration", condition.getDuration());
    }

    /**
     * @return whether a content matches any of the keywords, if there are any, and none of the excluding ones; each is a
     * regular expression for the whole content, as in the GraphQL query
     */
    private static Predicate<String> contentFilter(
        final OndemandLogQueryCondition condition) throws BadStreamRequestException {
        final List<Pattern> keywords = compile("keywordsOfContent", condition.getKeywordsOfContent());
        final List<Pattern> excluding =
            compile("excludingKeywordsOfContent", condition.getExcludingKeywordsOfContent());
        return content -> (keywords.isEmpty() || matchesAny(keywords, content)) && !matchesAny(excluding, content);
    }

    private static List<Pattern> compile(final String field,
                                         final List<String> expressions) throws BadStreamRequestException {
        final List<Pattern> patterns = new ArrayList<>();
        if (expressions == null) {
            return patterns;
        }
        for (final String expression : expressions) {
            if (expression == null) {
                throw new BadStreamRequestException("condition." + field + " has a null");
            }
            try {
                patterns.add(Pattern.compile(expression));
            } catch (PatternSyntaxException e) {
                throw new BadStreamRequestException(
                    "condition." + field + " has a regular expression that is not valid: " + e.getDescription());
            }
        }
        return patterns;
    }

    private static boolean matchesAny(final List<Pattern> patterns, final String content) {
        for (final Pattern pattern : patterns) {
            try {
                if (pattern.matcher(content).matches()) {
                    return true;
                }
            } catch (StackOverflowError e) {
                // Java matches a repeated group, such as (.|\s)*, with a recursion for each character.
                throw new IllegalStateException(
                    "the regular expression " + pattern + " repeats a group and cannot match a line as long as "
                        + content.length() + " characters");
            }
        }
        return false;
    }
}
