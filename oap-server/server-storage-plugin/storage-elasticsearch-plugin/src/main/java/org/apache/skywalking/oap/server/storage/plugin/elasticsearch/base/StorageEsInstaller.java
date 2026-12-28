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

import com.fasterxml.jackson.core.type.TypeReference;
import com.google.common.base.Strings;
import com.google.gson.Gson;
import lombok.Getter;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import org.apache.skywalking.library.elasticsearch.ElasticSearchVersion;
import org.apache.skywalking.library.elasticsearch.response.Index;
import org.apache.skywalking.library.elasticsearch.response.IndexTemplate;
import org.apache.skywalking.library.elasticsearch.response.Mappings;
import org.apache.skywalking.oap.server.core.CoreModule;
import org.apache.skywalking.oap.server.core.RunningMode;
import org.apache.skywalking.oap.server.core.analysis.FunctionCategory;
import org.apache.skywalking.oap.server.core.storage.StorageException;
import org.apache.skywalking.oap.server.core.storage.annotation.ElasticSearch;
import org.apache.skywalking.oap.server.core.storage.model.IModelManager;
import org.apache.skywalking.oap.server.core.storage.model.Model;
import org.apache.skywalking.oap.server.core.storage.model.ModelColumn;
import org.apache.skywalking.oap.server.core.storage.model.ModelInstaller;
import org.apache.skywalking.oap.server.core.storage.model.StorageManipulationOpt;
import org.apache.skywalking.oap.server.library.client.Client;
import org.apache.skywalking.oap.server.library.client.elasticsearch.ElasticSearchClient;
import org.apache.skywalking.oap.server.library.module.ModuleManager;
import org.apache.skywalking.oap.server.library.util.CollectionUtils;
import org.apache.skywalking.oap.server.library.util.StringUtil;
import org.apache.skywalking.oap.server.storage.plugin.elasticsearch.StorageModuleElasticsearchConfig;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Slf4j
public class StorageEsInstaller extends ModelInstaller {
    private static final String TIME_SERIES_MODE = "time_series";
    private static final Pattern DATED_INDEX = Pattern.compile("(.+)-\\d{8}");
    private static final String STORED_TEXT_FIELD = "raw";
    private static final int STORED_TEXT_IGNORE_ABOVE = 1;
    private final Gson gson = new Gson();
    private final StorageModuleElasticsearchConfig config;
    protected final ColumnTypeEsMapping columnTypeEsMapping;
    private final Map<String, Map<String, Object>> specificIndexesSettings;
    @Setter
    private int indexRefreshInterval = 30;

    /**
     * The tables as this OAP puts them: every field it has seen installed or declared.
     */
    private final IndexStructures structures;
    /**
     * The tables as Elasticsearch has them, by the last read or write of the boot install, which compares a model with
     * them instead of reading its table again. Null before {@link #preInstallCheck} and after the boot.
     */
    private volatile Map<String, InstalledTable> installedTables;

    public StorageEsInstaller(Client client,
                              ModuleManager moduleManager,
                              StorageModuleElasticsearchConfig config) {
        super(client, moduleManager);
        this.columnTypeEsMapping = new ColumnTypeEsMapping();
        this.config = config;
        this.structures = getStructures();
        if (StringUtil.isNotEmpty(config.getSpecificIndexSettings())) {
            this.specificIndexesSettings = gson.fromJson(
                config.getSpecificIndexSettings(), new TypeReference<Map<String, Map<String, Object>>>() {
                }.getType());
        } else {
            this.specificIndexesSettings = Collections.emptyMap();
        }
    }

    protected IndexStructures getStructures() {
        return new IndexStructures();
    }

    /**
     * Reads what Elasticsearch has installed for this OAP in one go: all the templates of the namespace, and the names
     * of all its indices. The boot then installs the models against what was read here, instead of reading the shared
     * tables again for every model. Before anything is installed, logs whether this is a clean install, and which
     * tables differ from what this version declares.
     */
    @Override
    public void start() {
        final ElasticSearchVersion version = ((ElasticSearchClient) client).version();
        if (config.isEnableMetricsTimeSeries()) {
            if (version.isOpenSearch()) {
                throw new IllegalStateException(
                    "enableMetricsTimeSeries does not support OpenSearch, the cluster is " + version);
            }
            if (version.isEarlierThan(8, 5)) {
                throw new IllegalStateException(
                    "enableMetricsTimeSeries requires Elasticsearch 8.5+, the cluster is " + version);
            }
            // advanced applies to the templates of the plain indices too, which Elasticsearch rejects first.
            if (StringUtil.isNotEmpty(config.getAdvanced())) {
                final List<String> configured = timeSeriesKeys(gson.fromJson(config.getAdvanced(), Map.class));
                if (!configured.isEmpty()) {
                    throw new IllegalStateException(
                        "OAP sets " + configured + " of the time series indices, remove them from advanced");
                }
            }
        } else if (version.isOpenSearch() || version.isEarlierThan(8, 5)) {
            // Such a cluster has no time series index.
            return;
        }
        checkMetricsIndexMode();
    }

    /**
     * Fails the start, before any template or index is changed, when a metrics index of the namespace is of the
     * other mode than enableMetricsTimeSeries says: OAP wouldn't read the points stored in it, and Elasticsearch
     * rejects the updates of a time series index. The metrics with a time bucket are in the indices whose table
     * starts with metrics- or meter-, but metrics-meta, or is the table of such a model. The models known now are
     * the ones of the core; the others are all of a metrics- or meter- table.
     */
    private void checkMetricsIndexMode() {
        final ElasticSearchClient esClient = (ElasticSearchClient) client;
        final List<String> prefixes = List.of(esClient.formatIndexName("metrics-"), esClient.formatIndexName("meter-"));
        final String metaTable = esClient.formatIndexName(IndexController.METRICS_META_TABLE_NAME);
        final Set<String> patterns = new LinkedHashSet<>();
        prefixes.forEach(prefix -> patterns.add(prefix + "*"));
        final Set<String> tables = new HashSet<>();
        for (final Model model : moduleManager.find(CoreModule.NAME).provider().getService(IModelManager.class)
                                              .allModels()) {
            if (model.isMetric() && model.isTimeRelativeID()) {
                final String table = esClient.formatIndexName(IndexController.INSTANCE.getTableName(model));
                if (tables.add(table) && prefixes.stream().noneMatch(table::startsWith)) {
                    patterns.add(table + "-*");
                }
            }
        }
        final boolean timeSeries = config.isEnableMetricsTimeSeries();
        final List<String> found = new ArrayList<>();
        esClient.getIndexModes(patterns).forEach((name, index) -> {
            final Matcher dated = DATED_INDEX.matcher(name);
            if (!dated.matches()) {
                return;
            }
            final String table = dated.group(1);
            final boolean metricsTable = tables.contains(table)
                || !table.equals(metaTable) && prefixes.stream().anyMatch(table::startsWith);
            if (metricsTable && isTimeSeriesIndex(index) != timeSeries) {
                found.add(name);
            }
        });
        if (!found.isEmpty()) {
            Collections.sort(found);
            throw new IllegalStateException(
                "enableMetricsTimeSeries is " + timeSeries + ", but the namespace has " + found.size() + " "
                    + (timeSeries ? "plain" : "time series") + " metrics indices, " + found.get(0)
                    + (found.size() > 1 ? " and others" : "") + ". enableMetricsTimeSeries is only for a namespace "
                    + "without metrics indices: set it back to " + !timeSeries + ", use another namespace, or "
                    + "delete the metrics indices.");
        }
    }

    private static boolean isTimeSeriesIndex(final Index index) {
        final Object settings = index.getSettings() == null ? null : index.getSettings().get("index");
        return settings instanceof Map && TIME_SERIES_MODE.equals(((Map<?, ?>) settings).get("mode"));
    }

    @Override
    public InstallInfo isExists(Model model, StorageManipulationOpt opt) throws StorageException {
        InstallInfoES installInfo = new InstallInfoES(model, config);
        ElasticSearchClient esClient = (ElasticSearchClient) client;
        String tableName = IndexController.INSTANCE.getTableName(model);
        IndexController.LogicIndicesRegister.registerRelation(model, tableName);
        installInfo.setTableName(esClient.formatIndexName(tableName));
        installInfo.setResourceType(model.isTimeSeries() ? "template" : "index");
        installInfo.setResourceName(esClient.formatIndexName(tableName));

        final Map<String, InstalledTable> knownTables = opt.isBootInstall() ? installedTables : null;
        if (knownTables != null) {
            compareWithInstalled(model, knownTables.get(tableName), installInfo);
        }
        if (!installInfo.isAllExist()) {
            // Unknown, or there is something to install: read the table now, as another OAP may have changed it.
            compareWithInstalled(
                model, model.isTimeSeries() ? readTemplate(tableName) : readIndex(tableName), installInfo);
        }
        if (installInfo.isAllExist()) {
            keepInstalled(tableName, installInfo.getInstalledTable(), opt);
            opt.recordOutcome(installInfo.getResourceType(), installInfo.getResourceName(),
                StorageManipulationOpt.Outcome.MATCHED,
                RunningMode.isNoInitMode() ? "every declared field name is present"
                    : model.isTimeSeries() ? "mapping fields, shard / replica settings and order match"
                    : "mapping fields and shard / replica settings match");
        }
        return installInfo;
    }

    /**
     * Reads the template with one request. Asking whether it exists first would leave a moment in which another OAP
     * creates it.
     *
     * @return null if the template doesn't exist
     */
    private InstalledTable readTemplate(final String tableName) {
        return ((ElasticSearchClient) client).getTemplate(tableName)
                                             .map(template -> installedTemplate(tableName, template))
                                             .orElse(null);
    }

    /**
     * @return null if the index doesn't exist
     */
    private InstalledTable readIndex(final String tableName) {
        final ElasticSearchClient esClient = (ElasticSearchClient) client;
        if (!esClient.isExistsIndex(tableName)) {
            return null;
        }
        return installedIndex(tableName, esClient.getIndex(tableName).orElseGet(Index::new));
    }

    private InstalledTable installedTemplate(final String tableName, final IndexTemplate template) {
        structures.putStructure(tableName, template.getMappings(), template.getSettings());
        return new InstalledTable(tableName, template.getMappings(), template.getSettings(),
                                  hasConfiguredOrder(template, config.getIndexTemplateOrder()));
    }

    private InstalledTable installedIndex(final String tableName, final Index index) {
        structures.putStructure(tableName, index.getMappings(), index.getSettings());
        return new InstalledTable(tableName, index.getMappings(), index.getSettings(), true);
    }

    /**
     * Compares the model with the installed table, null if there is none.
     */
    private void compareWithInstalled(final Model model, final InstalledTable table,
                                      final InstallInfoES installInfo) throws StorageException {
        installInfo.setInstalledTable(table);
        installInfo.setTableExist(table != null);
        if (table == null) {
            installInfo.setAllFieldsExist(false);
            installInfo.setAllIndexSettingsExist(false);
            return;
        }
        if (RunningMode.isNoInitMode()) {
            // Do not check index settings and field types in the "no-init mode",
            // because the no-init mode OAP server doesn't take responsibility for index settings
            // or updating field types, it just cares about whether the data can be ingested without
            // reporting errors.
            installInfo.setAllFieldsExist(table.containsFieldNames(createMapping(model)));
            installInfo.setAllExist(installInfo.isAllFieldsExist());
            return;
        }
        installInfo.setAllFieldsExist(table.containsMapping(createMapping(model)));
        installInfo.setAllIndexSettingsExist(table.hasSettings(createSetting(model)));
        installInfo.setAllExist(installInfo.isAllFieldsExist() && installInfo.isAllIndexSettingsExist()
                                    && table.isConfiguredOrder());
    }

    /**
     * Keeps the table for the next models of this boot, so that they don't read it again.
     */
    private void keepInstalled(final String tableName, final InstalledTable table, final StorageManipulationOpt opt) {
        final Map<String, InstalledTable> knownTables = installedTables;
        if (opt.isBootInstall() && knownTables != null) {
            knownTables.put(tableName, table);
        }
    }

    /**
     * A template stored with another order (a composable template's priority) loses to, or beats, the templates the
     * operator ordered it against, so it is updated like a template missing a column. A composable template stores a
     * negative order as priority 0; a legacy template keeps it.
     */
    static boolean hasConfiguredOrder(final IndexTemplate template, final int order) {
        return template.getOrder() == (template.isComposable() ? Math.max(0, order) : order);
    }

    /**
     * Registers the model's physical table, the local state reads translate a model name with. A node that
     * applies a model without a schema change, such as a peer reinstalling a bundled rule, never calls
     * {@link #checkCompatible}, which registers it on every other path.
     */
    @Override
    protected void populateLocalCacheOnly(final Model model, final StorageManipulationOpt opt) {
        IndexController.LogicIndicesRegister.registerRelation(model, IndexController.INSTANCE.getTableName(model));
    }

    @Override
    public void install(Model model, InstallInfo info, StorageManipulationOpt opt) throws StorageException {
        final InstallInfoES installInfo = (InstallInfoES) info;
        final InstalledTable table = model.isTimeSeries()
            ? installTemplate(model, installInfo, opt) : installIndex(model, installInfo, opt);
        keepInstalled(IndexController.INSTANCE.getTableName(model), table, opt);
    }

    private InstalledTable installIndex(final Model model, final InstallInfoES installInfo,
                                        final StorageManipulationOpt opt) throws StorageException {
        ElasticSearchClient esClient = (ElasticSearchClient) client;
        String tableName = IndexController.INSTANCE.getTableName(model);
        Mappings mapping = createMapping(model);
        Map<String, Object> settings = createSetting(model);
        if (!installInfo.isTableExist()) {
            boolean isAcknowledged = esClient.createIndex(tableName, mapping, settings);
            log.debug("create {} index finished, isAcknowledged: {}", tableName, isAcknowledged);
            if (!isAcknowledged) {
                throw new StorageException("create " + tableName + " index failure");
            }
            structures.putStructure(tableName, mapping, settings);
            opt.recordOutcome("index", esClient.formatIndexName(tableName), StorageManipulationOpt.Outcome.CREATED, null);
            return new InstalledTable(tableName, mapping, settings, true);
        } else {
            InstalledTable table = installInfo.getInstalledTable();
            structures.putStructure(tableName, mapping, settings);
            Mappings appendMapping = structures.diffMappings(tableName, table.getMapping());
            //update mapping
            if (appendMapping.getProperties() != null && !appendMapping.getProperties().isEmpty()) {
                boolean isAcknowledged = esClient.updateIndexMapping(tableName, appendMapping);
                log.debug("update {} index mapping finished, isAcknowledged: {}, append mapping: {}", tableName,
                         isAcknowledged, appendMapping
                );
                if (!isAcknowledged) {
                    throw new StorageException("update " + tableName + " index mapping failure");
                }
                table = table.withNewFields(appendMapping);
                opt.recordOutcome("index", esClient.formatIndexName(tableName), StorageManipulationOpt.Outcome.UPDATED,
                    "adds fields " + appendMapping.getProperties().keySet());
            }
            //needs to update settings
            if (!installInfo.isAllIndexSettingsExist()) {
                log.warn(
                    "index {} settings configuration has been updated to {}, please remove it before OAP starts",
                    tableName, settings
                );
            }
            return table;
        }
    }

    private InstalledTable installTemplate(final Model model, final InstallInfoES installInfo,
                                           final StorageManipulationOpt opt) throws StorageException {
        ElasticSearchClient esClient = (ElasticSearchClient) client;
        String tableName = IndexController.INSTANCE.getTableName(model);
        Map<String, Object> settings = createSetting(model);
        Mappings mapping = createMapping(model);
        String indexName = IndexNames.latestIndex(IndexFamily.of(model), System.currentTimeMillis());
        try {
            final boolean templateExists = esClient.isExistsTemplate(tableName);
            boolean shouldUpdateTemplate = !templateExists;
            shouldUpdateTemplate = shouldUpdateTemplate
                || !structures.containsMapping(tableName, mapping)
                || !structures.compareIndexSetting(tableName, settings)
                || !esClient.getTemplate(tableName)
                            .map(template -> hasConfiguredOrder(template, config.getIndexTemplateOrder()))
                            .orElse(false);
            if (shouldUpdateTemplate) {
                structures.putStructure(tableName, mapping, settings);
                boolean isAcknowledged = esClient.createOrUpdateTemplate(
                    tableName, settings, structures.getMapping(tableName), config.getIndexTemplateOrder());
                log.debug("create {} index template finished, isAcknowledged: {}", tableName, isAcknowledged);
                if (!isAcknowledged) {
                    throw new IOException("create " + tableName + " index template failure");
                }
                if (IndexController.INSTANCE.isEnableMetricsTimeSeries()) {
                    structures.replaceIndexSetting(tableName, settings);
                }
                opt.recordOutcome("template", esClient.formatIndexName(tableName),
                    templateExists ? StorageManipulationOpt.Outcome.UPDATED : StorageManipulationOpt.Outcome.CREATED,
                    templateExists ? "mapping, settings or order re-put" : null);
            }
            opt.recordOutcome("template", esClient.formatIndexName(tableName),
                installInfo.isTableExist() ? StorageManipulationOpt.Outcome.UPDATED : StorageManipulationOpt.Outcome.CREATED,
                installInfo.isTableExist() ? "mapping, settings or order re-put" : null);

            if (esClient.isExistsIndex(indexName)) {
                Mappings historyMapping = esClient.getIndex(indexName)
                                                  .map(Index::getMappings)
                                                  .orElseGet(Mappings::new);
                Mappings appendMapping = structures.diffMappings(tableName, historyMapping);
                //update mapping
                if (appendMapping.getProperties() != null && !appendMapping.getProperties().isEmpty()) {
                    boolean isAcknowledged = esClient.updateIndexMapping(indexName, appendMapping);
                    log.debug("update {} index finished, isAcknowledged: {}, append mappings: {}", indexName,
                             isAcknowledged, appendMapping
                    );
                    if (!isAcknowledged) {
                        throw new StorageException("update " + indexName + " time series index failure");
                    }
                    opt.recordOutcome("index", esClient.formatIndexName(indexName), StorageManipulationOpt.Outcome.UPDATED,
                        "adds fields " + appendMapping.getProperties().keySet());
                }

                //needs to update settings
                if (installInfo.isTableExist() && !installInfo.isAllIndexSettingsExist()) {
                    log.debug(
                        "index template {} settings configuration has been updated to {}, it will applied on new index",
                        tableName, settings
                    );
                }
            } else {
                boolean isAcknowledged = esClient.createIndex(indexName);
                log.debug("create {} index finished, isAcknowledged: {}", indexName, isAcknowledged);
                if (!isAcknowledged) {
                    throw new StorageException("create " + indexName + " time series index failure");
                }
                opt.recordOutcome("index", esClient.formatIndexName(indexName), StorageManipulationOpt.Outcome.CREATED, null);
            }
            return table;
        } catch (IOException e) {
            throw new StorageException("cannot create " + tableName + " index template", e);
        }
    }

    @SuppressWarnings("unchecked")
    protected Map<String, Object> createSetting(Model model) throws StorageException {
        Map<String, Object> setting = new HashMap<>();
        Map<String, Object> indexSettings = new HashMap<>();
        setting.put("index", indexSettings);
        indexSettings.put("number_of_replicas", model.isSuperDataset()
            ? Integer.toString(config.getSuperDatasetIndexReplicasNumber())
            : Integer.toString(config.getIndexReplicasNumber()));
        indexSettings.put("number_of_shards", model.isSuperDataset()
            ? Integer.toString(config.getIndexShardsNumber() * config.getSuperDatasetIndexShardsFactor())
            : Integer.toString(config.getIndexShardsNumber()));
        indexSettings.put("refresh_interval", indexRefreshInterval + "s");
        indexSettings.put("analysis", getAnalyzerSetting(model));
        if (!StringUtil.isEmpty(config.getAdvanced())) {
            Map<String, Object> advancedSettings = gson.fromJson(config.getAdvanced(), Map.class);
            setting.putAll(advancedSettings);
        }

        //Set the config for the specific index, if has been configured.
        Map<String, Object> specificSettings = this.specificIndexesSettings.get(IndexController.INSTANCE.getTableName(model));
        if (!CollectionUtils.isEmpty(specificSettings)) {
            indexSettings.putAll(specificSettings);
        }

        if (IndexController.INSTANCE.isTimeSeriesIndexModel(model)) {
            final List<String> routingPath = new ArrayList<>(IndexController.TS_DIMENSIONS);
            if (!IndexController.INSTANCE.hasMetricTableColumn(model)) {
                routingPath.remove(IndexController.LogicIndicesRegister.METRIC_TABLE_NAME);
            }
            final Set<String> configured = new LinkedHashSet<>(timeSeriesKeys(setting));
            if (!CollectionUtils.isEmpty(specificSettings)) {
                // An index. prefixed key of the specific settings becomes index.index. in the merged settings.
                configured.addAll(timeSeriesKeys(specificSettings));
            }
            if (!configured.isEmpty()) {
                throw new StorageException(
                    "OAP sets " + configured + " of the time series index " + IndexController.INSTANCE.getTableName(
                        model) + ", remove them from advanced and the specific index settings");
            }
            // advanced may have replaced the index object
            final Map<String, Object> index = (Map<String, Object>) setting.get("index");
            index.put("mode", TIME_SERIES_MODE);
            index.put("routing_path", routingPath);
            if (disablesSyntheticId()) {
                // The mapping object can be the parsed specific settings, which every model of the table shares.
                final Map<String, Object> mapping =
                    new HashMap<>((Map<String, Object>) index.getOrDefault("mapping", Map.of()));
                mapping.put("synthetic_id", false);
                index.put("mapping", mapping);
            }
        }

        return setting;
    }

    /**
     * Synthetic _id is on by default since 9.4, which is the first version with the setting.
     */
    private boolean disablesSyntheticId() {
        return !config.isEnableTimeSeriesSyntheticId() && !((ElasticSearchClient) client).version().isEarlierThan(9, 4);
    }

    /**
     * @return the keys of the settings that OAP sets in the time series index templates
     */
    private List<String> timeSeriesKeys(final Map<String, Object> settings) {
        // Elasticsearch silently takes one of two spellings of a setting, so OAP's must be the only one.
        // A key without the index. prefix is the same setting as the one with it.
        final List<String> configured = new ArrayList<>();
        flattenKeys("", settings, configured);
        configured.replaceAll(key -> key.startsWith("index.") ? key : "index." + key);
        configured.retainAll(disablesSyntheticId()
            ? List.of("index.mode", "index.routing_path", "index.mapping.synthetic_id")
            : List.of("index.mode", "index.routing_path"));
        return configured;
    }

    /**
     * Adds the dotted path of every value of the nested settings.
     */
    @SuppressWarnings("unchecked")
    private static void flattenKeys(final String prefix, final Map<String, Object> settings, final List<String> keys) {
        settings.forEach((key, value) -> {
            if (value instanceof Map) {
                flattenKeys(prefix + key + ".", (Map<String, Object>) value, keys);
            } else {
                keys.add(prefix + key);
            }
        });
    }

    //In the `No-Sharding Mode`:
    //https://skywalking.apache.org/docs/main/next/en/faq/new-elasticsearch-storage-option-explanation-in-9.2.0/
    //Some of models require a analyzer to run match query, some others are not.
    //They are merged into the one physical index(metrics-all or record-all)
    //When adding a new model(with an analyzer) into an existed index by update will be failed, if the index is without analyzer settings.
    //To avoid this, add the analyzer settings to the template before index creation.
    private Map getAnalyzerSetting(Model model) throws StorageException {
        if (!model.isTimeSeries()) {
            return getAnalyzerSetting4MergedIndex(model);
        } else if (config.isLogicSharding()) {
            return getAnalyzerSettingByColumn(model);
        } else if (model.isRecord() && model.isSuperDataset()) {
            //SuperDataset doesn't merge index, the analyzer follow the column config.
            return getAnalyzerSettingByColumn(model);
        } else {
            return getAnalyzerSetting4MergedIndex(model);
        }
    }

    private Map getAnalyzerSettingByColumn(Model model) throws StorageException {
        AnalyzerSetting analyzerSetting = new AnalyzerSetting();
        List<ModelColumn> analyzerTypes = IndexController.LogicIndicesRegister.getPhysicalTableColumns(model);
        for (final ModelColumn column : analyzerTypes) {
            if (!column.getElasticSearchExtension().needMatchQuery()) {
                continue;
            }
            AnalyzerSetting setting = AnalyzerSetting.Generator.getGenerator(
                                                         column.getElasticSearchExtension().getAnalyzer())
                                                               .getGenerateFunc()
                                                               .generate(config);
            analyzerSetting.combine(setting);
        }
        return gson.fromJson(gson.toJson(analyzerSetting), Map.class);
    }

    //Indexes `metrics-all and records-all` are required `OAP_ANALYZER`
    private Map getAnalyzerSetting4MergedIndex(Model model) throws StorageException {
        AnalyzerSetting setting = AnalyzerSetting.Generator.getGenerator(
                                                     ElasticSearch.MatchQuery.AnalyzerType.OAP_ANALYZER)
                                                           .getGenerateFunc()
                                                           .generate(config);

        return gson.fromJson(gson.toJson(setting), Map.class);
    }

    protected Mappings createMapping(Model model) {
        final boolean timeSeries = IndexController.INSTANCE.isTimeSeriesIndexModel(model);
        final var properties = new HashMap<String, Object>();
        final var source = new Mappings.Source();
        for (ModelColumn columnDefine : model.getColumns()) {
            final var elasticSearchExtension = columnDefine.getElasticSearchExtension();
            final String type = columnTypeEsMapping.transform(columnDefine.getType(), columnDefine.getGenericType(),
                columnDefine.getLength(), columnDefine.isStorageOnly(),
                elasticSearchExtension);
            var columnName = columnDefine.getColumnName().getName();
            final var legacyName = elasticSearchExtension.getLegacyColumnName();
            final var columnProperties = new HashMap<>();
            if (config.isLogicSharding() && !Strings.isNullOrEmpty(legacyName)) {
                columnName = legacyName;
            }
            if (elasticSearchExtension.needMatchQuery()) {
                String matchCName = MatchCNameBuilder.INSTANCE.build(columnName);

                columnProperties.put("type", type);
                columnProperties.put("copy_to", matchCName);

                Map<String, Object> matchColumn = new HashMap<>();
                matchColumn.put("type", "text");
                matchColumn.put("analyzer", elasticSearchExtension.getAnalyzer().getName());
                properties.put(matchCName, matchColumn);
            } else {
                columnProperties.put("type", type);
                // no index parameter is allowed for binary type, since ES 8.0
                if (columnDefine.isStorageOnly() && !"binary".equals(type)) {
                    columnProperties.put("index", false);
                }
            }
            if (!timeSeries && !"text".equals(type) && !elasticSearchExtension.isDocValuesEnabled()) {
                columnProperties.put("doc_values", false);
            }
            if (timeSeries && ("binary".equals(type)
                || "text".equals(type) && Boolean.FALSE.equals(columnProperties.get("index")))) {
                // The synthetic _source rebuilds a text value from a keyword sub-field, as a text field alone can
                // read back the value of another document (https://github.com/elastic/elasticsearch/issues/123110).
                // With ignore_above 1 a value longer than 1 character goes to the fallback stored field, not to doc values.
                columnProperties.put("type", "text");
                columnProperties.put("index", false);
                columnProperties.put("fields", Map.of(STORED_TEXT_FIELD, Map.of(
                    "type", "keyword", "index", false, "ignore_above", STORED_TEXT_IGNORE_ABOVE)));
                // Before 8.9 the synthetic _source drops a value that ignore_above skips
                // (https://github.com/elastic/elasticsearch/issues/97320), so the text field stores it itself.
                if (((ElasticSearchClient) client).version().isEarlierThan(8, 9)) {
                    columnProperties.put("store", true);
                }
            }
            properties.put(columnName, columnProperties);

            if (elasticSearchExtension.isIndexOnly()) {
                source.getExcludes().add(columnName);
            }
        }

        if (!model.isTimeSeries()) {
            Map<String, Object> column = new HashMap<>();
            column.put("type", "keyword");
            properties.put(IndexController.LogicIndicesRegister.MANAGEMENT_TABLE_NAME, column);
        }

        if (IndexController.INSTANCE.hasMetricTableColumn(model)) {
            Map<String, Object> column = new HashMap<>();
            column.put("type", "keyword");
            if (timeSeries) {
                column.putAll(dimension());
            }
            properties.put(IndexController.LogicIndicesRegister.METRIC_TABLE_NAME, column);
        }
        if (timeSeries) {
            // A time series index rebuilds the _source from the fields, and has no _source excludes.
            if (!source.getExcludes().isEmpty()) {
                throw new IllegalArgumentException(
                    model.getName() + " excludes " + source.getExcludes() + " from _source, which a time series "
                        + "index does not support");
            }
            properties.put(IndexController.TS_TIMESTAMP, new HashMap<>(Map.of("type", "date")));
            properties.put(IndexController.TS_GRANULARITY, dimension());
            properties.put(IndexController.TS_SERIES_ID, dimension());
        }
        if (!config.isLogicSharding() && model.isRecord() && !model.isSuperDataset()) {
            Map<String, Object> column = new HashMap<>();
            column.put("type", "keyword");
            properties.put(IndexController.LogicIndicesRegister.RECORD_TABLE_NAME, column);
        }
        Mappings mappings = Mappings.builder()
                                    .type("type")
                                    .properties(properties)
                                    .source(source)
                                    .build();
        if (log.isDebugEnabled()) {
            log.debug("elasticsearch index template setting: {}", mappings.toString());
        }

        return mappings;
    }

    private static Map<String, Object> dimension() {
        return new HashMap<>(Map.of("type", "keyword", "time_series_dimension", true, "index", true));
    }

    @Getter
    @Setter
    public static class InstallInfoES extends InstallInfo {
        private String tableName;
        private boolean allFieldsExist;
        private boolean allIndexSettingsExist;
        /**
         * The table the model was compared with, null if it doesn't exist.
         */
        private InstalledTable installedTable;
        private StorageModuleElasticsearchConfig config;

        protected InstallInfoES(Model model, StorageModuleElasticsearchConfig config) {
            super(model);
            this.config = config;
        }

        @Override
        public String buildInstallInfoMsg() {
            String tableNameMsg = isTimeSeries() ? "indexTemplateName=" + tableName : "indexName=" + tableName;
            String tableExistMsg = isTimeSeries() ? "indexTemplateExists=" + isTableExist() : "indexExists=" + isTableExist();
            return "InstallInfoES:{" +
                "modelName=" + getModelName() +
                ", modelType=" + getModelType() +
                ", timeSeries=" + isTimeSeries() +
                ", superDataset=" + isSuperDataset() +
                ", logicSharding=" + config.isLogicSharding() +
                ", indexNamespace=" + config.getNamespace() +
                ", " + tableNameMsg +
                ", allResourcesExist=" + isAllExist() +
                " [" + tableExistMsg +
                ", allFieldsExist=" + allFieldsExist +
                ", allIndexSettingsExist=" + allIndexSettingsExist +
                "]}";
        }
    }
}
