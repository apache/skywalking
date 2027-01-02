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

package org.apache.skywalking.oap.query.graphql.resolver;

import graphql.kickstart.tools.GraphQLQueryResolver;
import graphql.schema.DataFetchingEnvironment;
import java.text.DecimalFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.apache.skywalking.oap.server.core.CoreModule;
import org.apache.skywalking.oap.server.core.analysis.IDManager;
import org.apache.skywalking.oap.server.core.analysis.manual.searchtag.Tag;
import org.apache.skywalking.oap.server.core.analysis.manual.searchtag.TagType;
import org.apache.skywalking.oap.server.core.query.AlarmQueryService;
import org.apache.skywalking.oap.server.core.query.EventQueryService;
import org.apache.skywalking.oap.server.core.query.TagAutoCompleteQueryService;
import org.apache.skywalking.oap.server.core.query.enumeration.Scope;
import org.apache.skywalking.oap.server.core.query.input.Duration;
import org.apache.skywalking.oap.server.core.query.type.AlarmMessage;
import org.apache.skywalking.oap.server.core.query.type.Alarms;
import org.apache.skywalking.oap.server.core.query.type.Pagination;
import org.apache.skywalking.oap.server.core.query.type.event.Event;
import org.apache.skywalking.oap.server.core.query.type.event.EventQueryCondition;
import org.apache.skywalking.oap.server.core.query.type.event.Source;
import org.apache.skywalking.oap.server.core.source.DefaultScopeDefine;
import org.apache.skywalking.oap.server.core.storage.query.IEventQueryDAO;
import org.apache.skywalking.oap.server.library.module.ModuleManager;
import org.apache.skywalking.oap.server.library.util.CollectionUtils;

import static com.google.common.base.Strings.isNullOrEmpty;
import static java.util.Objects.isNull;
import static java.util.Objects.nonNull;
import static org.apache.skywalking.oap.query.graphql.AsyncQueryUtils.queryAsync;
import static org.apache.skywalking.oap.server.library.util.CollectionUtils.isNotEmpty;

public class AlarmQuery implements GraphQLQueryResolver {
    private final ModuleManager moduleManager;

    private AlarmQueryService queryService;

    private EventQueryService eventQueryService;

    private TagAutoCompleteQueryService tagQueryService;

    public AlarmQuery(ModuleManager moduleManager) {
        this.moduleManager = moduleManager;
    }

    private AlarmQueryService getQueryService() {
        if (queryService == null) {
            this.queryService = moduleManager.find(CoreModule.NAME).provider().getService(AlarmQueryService.class);
        }
        return queryService;
    }

    private EventQueryService getEventQueryService() {
        if (eventQueryService == null) {
            this.eventQueryService = moduleManager.find(CoreModule.NAME).provider().getService(EventQueryService.class);
        }
        return eventQueryService;
    }

    private TagAutoCompleteQueryService getTagQueryService() {
        if (tagQueryService == null) {
            this.tagQueryService = moduleManager.find(CoreModule.NAME).provider().getService(TagAutoCompleteQueryService.class);
        }
        return tagQueryService;
    }

    public CompletableFuture<Alarms> getAlarm(final Duration duration, final Scope scope, final String keyword,
                           final Pagination paging, final List<Tag> tags,
                           final DataFetchingEnvironment env) {
        return queryAsync(() -> {
            Integer scopeId = null;
            if (scope != null) {
                scopeId = scope.getScopeId();
            }
            final EventQueryCondition.EventQueryConditionBuilder conditionPrototype =
                EventQueryCondition.builder()
                                   .paging(new Pagination(1, IEventQueryDAO.MAX_SIZE));
            if (nonNull(duration)) {
                conditionPrototype.time(duration);
            }
            Alarms alarms = getQueryService().getAlarm(
                scopeId, keyword, paging, duration, tags);

            final DecimalFormat valueFormat = new DecimalFormat();
            valueFormat.setGroupingUsed(false);
            alarms.getMsgs().forEach(msg -> {
                msg.getSnapshot().getMetrics().forEach(metric -> {
                    metric.getResults().forEach(mqeValues -> {
                        mqeValues.getValues().forEach(mqeValue -> {
                            if (!mqeValue.isEmptyValue()) {
                                mqeValue.setValue(valueFormat.format(mqeValue.getDoubleValue()));
                            }
                        });
                    });
                });
            });

            final boolean selectEvents = env.getSelectionSet().contains("**/events/**");

            if (selectEvents) {
                return findRelevantEvents(alarms, conditionPrototype);
            }

            return alarms;
        });
    }

    /**
     * Comprehensive alarm query — entity / layer / ruleName / keyword / tag
     * filters bundled under {@link org.apache.skywalking.oap.server.core.query.input.AlarmQueryCondition}.
     * Mirrors GraphQL {@code queryAlarms(condition)}.
     *
     * @since 11.0.0
     */
    public CompletableFuture<Alarms> queryAlarms(
            final org.apache.skywalking.oap.server.core.query.input.AlarmQueryCondition condition,
            final DataFetchingEnvironment env) {
        return queryAsync(() -> {
            final EventQueryCondition.EventQueryConditionBuilder conditionPrototype =
                EventQueryCondition.builder()
                                   .paging(new Pagination(1, IEventQueryDAO.MAX_SIZE));
            if (nonNull(condition.getDuration())) {
                conditionPrototype.time(condition.getDuration());
            }
            Alarms alarms = getQueryService().queryAlarms(condition);

            final DecimalFormat valueFormat = new DecimalFormat();
            valueFormat.setGroupingUsed(false);
            alarms.getMsgs().forEach(msg -> {
                msg.getSnapshot().getMetrics().forEach(metric -> {
                    metric.getResults().forEach(mqeValues -> {
                        mqeValues.getValues().forEach(mqeValue -> {
                            if (!mqeValue.isEmptyValue()) {
                                mqeValue.setValue(valueFormat.format(mqeValue.getDoubleValue()));
                            }
                        });
                    });
                });
            });

            final boolean selectEvents = env.getSelectionSet().contains("**/events/**");

            if (selectEvents) {
                return findRelevantEvents(alarms, conditionPrototype);
            }

            return alarms;
        });
    }

    public CompletableFuture<Set<String>> queryAlarmTagAutocompleteKeys(final Duration queryDuration) {
        return queryAsync(() -> getTagQueryService().queryTagAutocompleteKeys(TagType.ALARM, queryDuration));
    }

    public CompletableFuture<Set<String>> queryAlarmTagAutocompleteValues(final String tagKey, final Duration queryDuration) {
        return queryAsync(() -> getTagQueryService().queryTagAutocompleteValues(TagType.ALARM, tagKey, queryDuration));
    }

    private Alarms findRelevantEvents(
        final Alarms alarms,
        final EventQueryCondition.EventQueryConditionBuilder conditionPrototype
    ) throws Exception {

        if (CollectionUtils.isEmpty(alarms.getMsgs())) {
            return alarms;
        }

        final List<EventQueryCondition> allConditions =
            alarms.getMsgs()
                  .stream()
                  .flatMap(m -> buildEventSources(m).stream().map(conditionPrototype::source))
                  .map(EventQueryCondition.EventQueryConditionBuilder::build)
                  .collect(Collectors.toList());

        final List<Event> events = getEventQueryService().queryEvents(allConditions).getEvents();
        final Map<String, List<Event>> eventsKeyedBySourceId =
            events.stream()
                  .filter(it -> !isNullOrEmpty(buildSourceID(it)))
                  .collect(Collectors.groupingBy(this::buildSourceID));

        alarms.getMsgs().forEach(a -> {
            switch (a.getScopeId()) {
                case DefaultScopeDefine.ENDPOINT:
                    findEndpointEvents(a.getId(), eventsKeyedBySourceId).forEach(a.getEvents()::add);
                    break;
                case DefaultScopeDefine.ENDPOINT_RELATION:
                    // Both endpoints can belong to the same service.
                    Stream.concat(
                        findEndpointEvents(a.getId(), eventsKeyedBySourceId),
                        findEndpointEvents(a.getId1(), eventsKeyedBySourceId)
                    ).distinct().forEach(a.getEvents()::add);
                    break;
                default:
                    if (isNotEmpty(eventsKeyedBySourceId.get(a.getId()))) {
                        a.getEvents().addAll(eventsKeyedBySourceId.get(a.getId()));
                    }
                    if (isNotEmpty(eventsKeyedBySourceId.get(a.getId1()))) {
                        a.getEvents().addAll(eventsKeyedBySourceId.get(a.getId1()));
                    }
            }
        });
        return alarms;
    }

    /**
     * An endpoint has the events of its service, because {@link #buildSourceID(Event)} has no ID for an endpoint.
     * Those reported on another endpoint of the service are left out.
     */
    private Stream<Event> findEndpointEvents(final String endpointId,
                                             final Map<String, List<Event>> eventsKeyedBySourceId) {
        final IDManager.EndpointID.EndpointIDDefinition endpoint = IDManager.EndpointID.analysisId(endpointId);
        return eventsKeyedBySourceId.getOrDefault(endpoint.getServiceId(), Collections.emptyList())
                                    .stream()
                                    .filter(it -> isNullOrEmpty(it.getSource().getEndpoint())
                                        || it.getSource().getEndpoint().equals(endpoint.getEndpointName()));
    }

    private List<Source> buildEventSources(AlarmMessage msg) {
        final List<Source> sources = new ArrayList<>(2);
        final Source.SourceBuilder sourcePrototype = Source.builder();
        switch (msg.getScopeId()) {
            case DefaultScopeDefine.SERVICE_RELATION:
                final IDManager.ServiceID.ServiceIDDefinition destServiceIdDef = IDManager.ServiceID.analysisId(msg.getId1());
                sources.add(sourcePrototype.service(destServiceIdDef.getName()).build());
                // fall through
            case DefaultScopeDefine.SERVICE:
                final IDManager.ServiceID.ServiceIDDefinition sourceServiceIdDef = IDManager.ServiceID.analysisId(msg.getId());
                sources.add(sourcePrototype.service(sourceServiceIdDef.getName()).build());
                break;

            case DefaultScopeDefine.SERVICE_INSTANCE_RELATION:
                final IDManager.ServiceInstanceID.InstanceIDDefinition destInstanceIdDef = IDManager.ServiceInstanceID.analysisId(msg.getId1());
                final String destServiceName = IDManager.ServiceID.analysisId(destInstanceIdDef.getServiceId()).getName();
                sources.add(sourcePrototype.service(destServiceName).serviceInstance(destInstanceIdDef.getName()).build());
                // fall through
            case DefaultScopeDefine.SERVICE_INSTANCE:
                final IDManager.ServiceInstanceID.InstanceIDDefinition sourceInstanceIdDef = IDManager.ServiceInstanceID.analysisId(msg.getId());
                final String serviceName = IDManager.ServiceID.analysisId(sourceInstanceIdDef.getServiceId()).getName();
                sources.add(sourcePrototype.serviceInstance(sourceInstanceIdDef.getName()).service(serviceName).build());
                break;

            case DefaultScopeDefine.ENDPOINT_RELATION:
                final IDManager.EndpointID.EndpointIDDefinition destEndpointIDDef = IDManager.EndpointID.analysisId(msg.getId1());
                final String destEndpointServiceName = IDManager.ServiceID.analysisId(destEndpointIDDef.getServiceId()).getName();
                sources.add(sourcePrototype.service(destEndpointServiceName).build());
                // fall through
            case DefaultScopeDefine.ENDPOINT:
                final IDManager.EndpointID.EndpointIDDefinition endpointIDDef = IDManager.EndpointID.analysisId(msg.getId());
                final String endpointServiceName = IDManager.ServiceID.analysisId(endpointIDDef.getServiceId()).getName();
                sources.add(sourcePrototype.service(endpointServiceName).build());
                break;
        }

        return sources;
    }

    protected String buildSourceID(final Event event) {
        final Source source = event.getSource();

        if (isNull(source)) {
            return "";
        }

        final String service = source.getService();
        final String serviceId = IDManager.ServiceID.buildId(service, true);
        if (isNullOrEmpty(service)) {
            return "";
        }

        final String instance = source.getServiceInstance();
        if (isNullOrEmpty(instance)) {
            return serviceId;
        }

        return IDManager.ServiceInstanceID.buildId(serviceId, instance);
    }
}
