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

package org.apache.skywalking.oap.server.storage.plugin.elasticsearch.base;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;
import org.apache.skywalking.library.elasticsearch.response.Index;
import org.apache.skywalking.library.elasticsearch.response.IndexTemplate;
import org.apache.skywalking.library.elasticsearch.response.Mappings;
import org.apache.skywalking.oap.server.core.RunningMode;
import org.apache.skywalking.oap.server.core.analysis.DownSampling;
import org.apache.skywalking.oap.server.core.analysis.record.Record;
import org.apache.skywalking.oap.server.core.source.DefaultScopeDefine;
import org.apache.skywalking.oap.server.core.storage.StorageID;
import org.apache.skywalking.oap.server.core.storage.annotation.Column;
import org.apache.skywalking.oap.server.core.storage.annotation.Storage;
import org.apache.skywalking.oap.server.core.storage.model.Model;
import org.apache.skywalking.oap.server.core.storage.model.ModelInstaller.InstallInfo;
import org.apache.skywalking.oap.server.core.storage.model.StorageManipulationOpt;
import org.apache.skywalking.oap.server.core.storage.model.StorageModels;
import org.apache.skywalking.oap.server.library.client.elasticsearch.ElasticSearchClient;
import org.apache.skywalking.oap.server.library.module.ModuleManager;
import org.apache.skywalking.oap.server.storage.plugin.elasticsearch.StorageModuleElasticsearchConfig;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

/**
 * The boot of an OAP against an Elasticsearch simulated in memory, which logs every request it gets. Two record models
 * share one table, {@code records-all}, as most models of an OAP do.
 */
class StorageEsInstallerPreInstallCheckTest {
    private static final String TABLE = "records-all";

    /** What the installer logs, the only result of the check. */
    private static final List<String> LOGS = new CopyOnWriteArrayList<>();
    private static final AbstractAppender APPENDER =
        new AbstractAppender("pre-install-check", null, null, true, Property.EMPTY_ARRAY) {
            @Override
            public void append(final LogEvent event) {
                LOGS.add(event.getLevel() + " " + event.getMessage().getFormattedMessage());
            }
        };

    private static MockedStatic<DefaultScopeDefine> DEFAULT_SCOPE_DEFINE_MOCKED_STATIC;

    private final Map<String, IndexTemplate> templates = new HashMap<>();
    private final Map<String, Index> indices = new HashMap<>();
    private final List<String> requests = new ArrayList<>();
    private final List<String> indexReads = new ArrayList<>();

    private StorageModuleElasticsearchConfig config;
    private ElasticSearchClient client;
    private Model first;
    private Model second;

    @BeforeAll
    static void mockScopes() {
        DEFAULT_SCOPE_DEFINE_MOCKED_STATIC = mockStatic(DefaultScopeDefine.class);
        DEFAULT_SCOPE_DEFINE_MOCKED_STATIC.when(() -> DefaultScopeDefine.nameOf(-1)).thenReturn("any");
        APPENDER.start();
        installerLogger().addAppender(APPENDER);
    }

    @AfterAll
    static void closeScopes() {
        DEFAULT_SCOPE_DEFINE_MOCKED_STATIC.close();
        installerLogger().removeAppender(APPENDER);
        APPENDER.stop();
    }

    @BeforeEach
    void setUp() throws Exception {
        LOGS.clear();
        config = new StorageModuleElasticsearchConfig();
        config.setNamespace("sw");
        config.setEnableMetricsTimeSeries(false);
        first = model(FirstRecord.class, "pre_install_first");
        second = model(SecondRecord.class, "pre_install_second");
        client = simulatedElasticsearch();
    }

    @AfterEach
    void resetMode() {
        RunningMode.setMode("default");
    }

    @Test
    void installsATableOfACleanEnvironmentOnce() throws Exception {
        final StorageEsInstaller installer = boot(first, second);

        assertEquals(List.of("list templates", "list indices",
                             "read " + TABLE, "put " + TABLE + " [a, record_table, time_bucket]",
                             "read " + TABLE, "put " + TABLE + " [a, b, record_table, time_bucket]",
                             "add to index of " + TABLE + " [b]"), requests);

        requests.clear();
        installer.whenCreating(first, StorageManipulationOpt.bootInstall());
        installer.whenCreating(second, StorageManipulationOpt.bootInstall());
        assertEquals(List.of(), requests, "the table is known now");
    }

    @Test
    void doesNotReadAnUpToDateTableAgain() throws Exception {
        boot(first, second);
        requests.clear();

        boot(first, second);

        assertEquals(List.of("list templates", "list indices"), requests);
    }

    @Test
    void readsATableAgainBeforeChangingIt() throws Exception {
        boot(first);
        requests.clear();

        boot(first, second);

        assertEquals(List.of("list templates", "list indices",
                             "read " + TABLE, "put " + TABLE + " [a, b, record_table, time_bucket]",
                             "add to index of " + TABLE + " [b]"), requests);
    }

    @Test
    void leavesATableAnotherOAPUpgradedMeanwhile() throws Exception {
        boot(first);
        final StorageEsInstaller installer = installer();
        installer.preInstallCheck(List.of(first, second));
        boot(first, second);
        requests.clear();

        installer.whenCreating(first, StorageManipulationOpt.bootInstall());
        installer.whenCreating(second, StorageManipulationOpt.bootInstall());

        assertEquals(List.of("read " + TABLE), requests);
    }

    @Test
    void updatesATableOnceWhenItsSettingsChange() throws Exception {
        boot(first, second);
        requests.clear();
        config.setIndexShardsNumber(config.getIndexShardsNumber() + 1);

        boot(first, second);

        assertEquals(List.of("list templates", "list indices",
                             "read " + TABLE, "put " + TABLE + " [a, b, record_table, time_bucket]"), requests);
    }

    @Test
    void updatesATableOnceWhenTheTemplateOrderChanges() throws Exception {
        boot(first, second);
        requests.clear();
        config.setIndexTemplateOrder(config.getIndexTemplateOrder() + 1);

        boot(first, second);

        assertEquals(List.of("list templates", "list indices",
                             "read " + TABLE, "put " + TABLE + " [a, b, record_table, time_bucket]"), requests);
    }

    /**
     * Elasticsearch creates such an index by itself when a document reaches it before the template is there.
     */
    @Test
    void installsATemplateMissingBesideAnIndexOfItsName() throws Exception {
        indices.put(TABLE, new Index());

        boot(first);

        assertEquals(List.of("list templates", "list indices",
                             "read " + TABLE, "put " + TABLE + " [a, record_table, time_bucket]"), requests);
    }

    @Test
    void readsTheIndexOfTheManagementModelsOnce() throws Exception {
        final Model firstManagement = managementModel("pre_install_management_first");
        final Model secondManagement = managementModel("pre_install_management_second");
        final StorageEsInstaller installer = installer();
        final Index index = new Index();
        index.setMappings(installer.createMapping(firstManagement));
        index.setSettings(installer.createSetting(firstManagement));
        indices.put("management", index);

        boot(firstManagement, secondManagement);

        assertEquals(List.of("list templates", "list indices"), requests);
        assertEquals(List.of("management"), indexReads);
    }

    /**
     * As an OAP of another version does, which declares other fields.
     */
    @Test
    void putsAFieldAgainThatAnotherOapRemovedAfterTheCheck() throws Exception {
        boot(second);
        templates.get(TABLE).getMappings().getProperties().remove("b");
        final StorageEsInstaller installer = installer();
        installer.preInstallCheck(List.of(second));
        templates.get(TABLE).getMappings().getProperties().remove("a");
        templates.get(TABLE).getMappings().getProperties().put("b", Map.of("type", "keyword"));
        requests.clear();

        installer.whenCreating(second, StorageManipulationOpt.bootInstall());

        assertEquals(List.of("read " + TABLE, "put " + TABLE + " [a, b, record_table, time_bucket]"), requests);
    }

    @Test
    void readsEachTableByItsNameWhenTheListIsRefused() throws Exception {
        boot(first, second);
        requests.clear();
        LOGS.clear();
        doThrow(new IllegalStateException("403")).when(client).getIndexNames();

        boot(first, second);

        assertEquals(List.of("list templates", "read " + TABLE), requests);
        assertEquals(1, checkLogs().size(), checkLogs().toString());
        assertTrue(checkLogs().get(0).startsWith("WARN "), checkLogs().toString());
    }

    @Test
    void logsACleanEnvironment() throws Exception {
        boot(first, second);

        assertEquals(List.of("INFO Elasticsearch pre-install check of namespace [sw]: clean install, none of the 1 "
                                 + "planned tables exists: [records-all]"), checkLogs());
    }

    @Test
    void logsWhatDiffersInAnExistingEnvironment() throws Exception {
        boot(first);
        final Map<String, Object> installed = templates.get(TABLE).getMappings().getProperties();
        installed.put("a", Map.of("properties", Map.of("x", Map.of("type", "keyword"))));
        installed.put("time_bucket", Map.of("type", "date"));
        final Model management = managementModel("pre_install_management");
        LOGS.clear();

        boot(first, second, management);

        assertEquals(List.of(
            "INFO Elasticsearch pre-install check of namespace [sw]: existing environment, 1 of the 2 planned tables "
                + "exist. Not installed yet: [management]",
            "INFO Elasticsearch pre-install check: table [records-all] gets the new fields [b].",
            "ERROR Elasticsearch pre-install check: table [records-all] is not compatible with this version. Field [a] is "
                + "installed as type [object], but declared as [keyword]. Elasticsearch doesn't change the type of a "
                + "field in an existing index.",
            "ERROR Elasticsearch pre-install check: table [records-all] is not compatible with this version. Field "
                + "[time_bucket] is installed as type [date], but declared as [long]. Elasticsearch doesn't change the "
                + "type of a field in an existing index."), checkLogs());
        assertTrue(templates.get(TABLE).getMappings().getProperties().containsKey("b"), "OAP still installs");
    }

    @Test
    void logsEveryFieldOfAnInstalledTableWithoutAMapping() throws Exception {
        boot(first);
        templates.get(TABLE).getMappings().getProperties().clear();
        LOGS.clear();

        boot(first);

        assertEquals(List.of(
            "INFO Elasticsearch pre-install check of namespace [sw]: existing environment, 1 of the 1 planned tables "
                + "exist. Not installed yet: []",
            "INFO Elasticsearch pre-install check: table [records-all] gets the new fields "
                + "[a, record_table, time_bucket]."), checkLogs());
    }

    @Test
    void keepsTheResultOfACheckWhenAnotherModelOfTheTableIsChecked() throws Exception {
        final Model management = managementModel("pre_install_management");
        final Index index = new Index();
        index.setMappings(new Mappings());
        index.setSettings(installer().createSetting(management));
        indices.put("management", index);
        final StorageEsInstaller installer = installer();
        final InstallInfo info = installer.checkCompatible(management, StorageManipulationOpt.runtimeApply());

        indices.clear();
        installer.checkCompatible(management, StorageManipulationOpt.runtimeApply());
        installer.install(management, info, StorageManipulationOpt.runtimeApply());

        assertEquals(List.of("add to index of management [a, management_table]"), requests);
    }

    @Test
    void logsNothingInTheNoInitMode() throws Exception {
        boot(first);
        LOGS.clear();
        RunningMode.setMode("no-init");

        boot(first);

        assertEquals(List.of(), checkLogs());
    }

    @Test
    void plansTheTablesOfTheFunctionsWithLogicSharding() throws Exception {
        config.setLogicSharding(true);

        installer().preInstallCheck(List.of());

        assertTrue(checkLogs().get(0).contains("metrics-longavg"), checkLogs().toString());
    }

    @Test
    void addsOnlyTheMissingFieldsToTheIndexOfTheManagementModels() throws Exception {
        final Model management = managementModel("pre_install_management");
        final Index index = new Index();
        index.setMappings(new Mappings());
        index.getMappings().getProperties().put("another_model", Map.of("type", "keyword"));
        index.setSettings(installer().createSetting(management));
        indices.put("management", index);

        final StorageEsInstaller installer = boot(management);
        installer.whenCreating(management, StorageManipulationOpt.bootInstall());

        assertEquals(List.of("list templates", "list indices", "add to index of management [a, management_table]"), requests);
    }

    @Test
    void readsTheTableForEveryRuntimeRuleAndAfterTheBoot() throws Exception {
        final StorageEsInstaller installer = boot(first, second);
        requests.clear();

        installer.whenCreating(first, StorageManipulationOpt.runtimeApply());
        assertEquals(List.of("read " + TABLE), requests, "a runtime rule during the boot");

        installer.forgetInstalledTables();
        installer.whenCreating(first, StorageManipulationOpt.bootInstall());
        assertEquals(List.of("read " + TABLE, "read " + TABLE), requests, "after the boot");
    }

    @Test
    void aNoInitOAPReadsAnUpToDateTableOnlyOnceAndChangesNothing() throws Exception {
        boot(first, second);
        requests.clear();
        config.setIndexShardsNumber(config.getIndexShardsNumber() + 1);
        RunningMode.setMode("no-init");

        boot(first, second);

        assertEquals(List.of("list templates", "list indices"), requests);
    }

    private StorageEsInstaller boot(final Model... models) throws Exception {
        final StorageEsInstaller installer = installer();
        installer.preInstallCheck(List.of(models));
        for (final Model model : models) {
            installer.whenCreating(model, StorageManipulationOpt.bootInstall());
        }
        return installer;
    }

    private static Logger installerLogger() {
        return (Logger) LoggerContext.getContext(false).getLogger(StorageEsInstaller.class.getName());
    }

    private static List<String> checkLogs() {
        return LOGS.stream().filter(it -> it.contains("pre-install check")).collect(Collectors.toList());
    }

    private StorageEsInstaller installer() {
        return new StorageEsInstaller(client, mock(ModuleManager.class), config);
    }

    /**
     * Every read returns new objects, as a response does. A day index takes the mappings of its template.
     */
    private ElasticSearchClient simulatedElasticsearch() {
        final ElasticSearchClient es = mock(ElasticSearchClient.class);
        when(es.formatIndexName(anyString())).thenAnswer(i -> "sw_" + i.getArgument(0));
        when(es.getTemplates()).thenAnswer(i -> {
            requests.add("list templates");
            final Map<String, IndexTemplate> copies = new HashMap<>();
            templates.forEach((name, template) -> copies.put(name, copyOf(template)));
            return copies;
        });
        when(es.getIndexNames()).thenAnswer(i -> {
            requests.add("list indices");
            return Set.copyOf(indices.keySet());
        });
        when(es.isExistsTemplate(anyString())).thenAnswer(i -> {
            requests.add("exists " + i.getArgument(0));
            return templates.containsKey((String) i.getArgument(0));
        });
        when(es.getTemplate(anyString())).thenAnswer(i -> {
            requests.add("read " + i.getArgument(0));
            return Optional.ofNullable(templates.get((String) i.getArgument(0))).map(this::copyOf);
        });
        when(es.createOrUpdateTemplate(anyString(), any(), any(), anyInt())).thenAnswer(i -> {
            final Mappings mappings = i.getArgument(2);
            requests.add("put " + i.getArgument(0) + " " + mappings.getProperties().keySet().stream().sorted()
                                                                   .collect(Collectors.toList()));
            final IndexTemplate template = new IndexTemplate();
            template.setName(i.getArgument(0));
            template.setMappings(mappings);
            template.setSettings(i.getArgument(1));
            template.setOrder(Math.max(0, i.<Integer>getArgument(3)));
            template.setComposable(true);
            templates.put(i.getArgument(0), copyOf(template));
            return true;
        });
        when(es.isExistsIndex(anyString())).thenAnswer(i -> indices.containsKey((String) i.getArgument(0)));
        when(es.createIndex(anyString())).thenAnswer(i -> {
            final String name = i.getArgument(0);
            final IndexTemplate template = copyOf(templates.get(IndexNames.tableOf(name)));
            final Index index = new Index();
            index.setMappings(template.getMappings());
            index.setSettings(template.getSettings());
            indices.put(name, index);
            return true;
        });
        when(es.createIndex(anyString(), any(), any())).thenReturn(true);
        when(es.getIndex(anyString())).thenAnswer(i -> {
            indexReads.add(i.getArgument(0));
            return Optional.ofNullable(indices.get((String) i.getArgument(0)));
        });
        when(es.updateIndexMapping(anyString(), any())).thenAnswer(i -> {
            final Map<String, Object> fields = i.<Mappings>getArgument(1).getProperties();
            requests.add("add to index of " + IndexNames.tableOf(i.getArgument(0)) + " " + new TreeSet<>(fields.keySet()));
            Optional.ofNullable(indices.get((String) i.getArgument(0)))
                    .ifPresent(index -> index.getMappings().getProperties().putAll(fields));
            return true;
        });
        return es;
    }

    private IndexTemplate copyOf(final IndexTemplate template) {
        final Mappings mappings = new Mappings();
        mappings.setProperties(new HashMap<>(template.getMappings().getProperties()));
        final IndexTemplate copy = new IndexTemplate();
        copy.setName(template.getName());
        copy.setMappings(mappings);
        copy.setSettings(new HashMap<>(template.getSettings()));
        copy.setOrder(template.getOrder());
        copy.setComposable(template.isComposable());
        return copy;
    }

    private static Model model(final Class<?> recordClass, final String name) throws Exception {
        final Model model = new StorageModels().add(
            recordClass, -1, new Storage(name, true, DownSampling.Second), StorageManipulationOpt.bootInstall());
        assertTrue(model.isRecord());
        assertEquals(TABLE, IndexController.INSTANCE.getTableName(model));
        return model;
    }

    private static Model managementModel(final String name) throws Exception {
        final Model model = new StorageModels().add(
            ManagementModel.class, -1, new Storage(name, false, DownSampling.None),
            StorageManipulationOpt.bootInstall());
        IndexController.LogicIndicesRegister.registerRelation(model, IndexController.INSTANCE.getTableName(model));
        return model;
    }

    private static class ManagementModel {
        @Column(name = "a")
        private String a;
    }

    private static class FirstRecord extends Record {
        @Column(name = "a")
        private String a;

        @Override
        public StorageID id() {
            return new StorageID().append("ID", "1");
        }
    }

    private static class SecondRecord extends FirstRecord {
        @Column(name = "b")
        private String b;
    }
}
