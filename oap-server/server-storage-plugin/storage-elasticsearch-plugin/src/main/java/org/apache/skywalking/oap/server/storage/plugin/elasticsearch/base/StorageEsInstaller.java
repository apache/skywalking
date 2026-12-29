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
import org.apache.skywalking.oap.server.core.RunningMode;
import org.apache.skywalking.oap.server.core.analysis.FunctionCategory;
import org.apache.skywalking.oap.server.core.storage.StorageException;
import org.apache.skywalking.oap.server.core.storage.annotation.ElasticSearch;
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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;

@Slf4j
public class StorageEsInstaller extends ModelInstaller {
    private static final String TIME_SERIES_MODE = "time_series";
    private static final String STORED_TEXT_FIELD = "raw";
    private static final int STORED_TEXT_IGNORE_ABOVE = 1;
    private static final String METRICS_TIME_SERIES_AUTO = "auto";
    private static final List<String> METRICS_TABLE_PREFIXES = List.of("metrics-", "meter-");
    private static final int LISTED_NAMES = 3;
    private static final String DELETE_THE_TEMPLATES_TOO = " Delete the metrics index templates of the deleted indices "
        + "too, or start the OAP in the init or default mode first, which puts the templates again: until then, a "
        + "metrics index created from a template left is of the mode of the template.";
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
     * Decides whether the metrics with a time bucket are stored in time series indices, and sets it in
     * {@link IndexController}, before anything reads it to name or compare a table. Fails the start, before any
     * template or index is changed, when the metrics indices of the namespace don't fit: OAP wouldn't read the points
     * stored in an index of the other mode, and Elasticsearch rejects the updates of a time series index. The metrics
     * with a time bucket are in the indices whose table is one of the metrics tables, or starts with metrics- or
     * meter- but is not metrics-meta. The models known now are the ones of the core; the others are all of a
     * metrics- or meter- table.
     *
     * @param templates  the templates of the namespace, null when they can't be listed
     * @param indexNames the indices of the namespace without the namespace, null when they can't be listed
     */
    private void selectMetricsIndexMode(final String configured, final ElasticSearchVersion version,
                                        final Set<String> metricsTables,
                                        final Map<String, IndexTemplate> templates,
                                        final Set<String> indexNames) {
        final boolean auto = METRICS_TIME_SERIES_AUTO.equals(configured);
        if (auto && !supportsTimeSeries(version)) {
            useMetricsIndexMode(false, configured, "the cluster is " + version + ", which has no time series index");
            return;
        }
        if (indexNames == null) {
            useMetricsIndexMode(Boolean.parseBoolean(configured), configured,
                                "the namespace can't be listed, so its metrics indices are not checked");
            return;
        }
        final ElasticSearchClient esClient = (ElasticSearchClient) client;
        final List<String> timeSeriesIndices = new ArrayList<>();
        final List<String> plainIndices = new ArrayList<>();
        if (indexNames.stream().anyMatch(name -> isMetricsIndex(name, metricsTables))) {
            final Set<String> patterns = new LinkedHashSet<>();
            METRICS_TABLE_PREFIXES.forEach(prefix -> patterns.add(esClient.formatIndexName(prefix + "*")));
            metricsTables.stream()
                         .filter(table -> METRICS_TABLE_PREFIXES.stream().noneMatch(table::startsWith))
                         .forEach(table -> patterns.add(esClient.formatIndexName(table) + "-*"));
            final Map<String, Index> modes;
            try {
                modes = esClient.getIndexModes(patterns);
            } catch (Exception e) {
                if (auto) {
                    throw new IllegalStateException(
                        autoCannotRead("read the settings of its metrics indices " + patterns, e), e);
                }
                log.warn("enableMetricsTimeSeries is {}: can't read the modes of the metrics indices of namespace "
                             + "[{}].", configured, config.getNamespace(), e);
                useMetricsIndexMode(Boolean.parseBoolean(configured), configured,
                                    "the modes of the metrics indices can't be read, so they are not checked");
                return;
            }
            final String namespacePrefix = esClient.formatIndexName("");
            modes.forEach((name, index) -> {
                if (name.startsWith(namespacePrefix)
                    && isMetricsIndex(name.substring(namespacePrefix.length()), metricsTables)) {
                    (isTimeSeries(index.getSettings()) ? timeSeriesIndices : plainIndices).add(name);
                }
            });
            Collections.sort(timeSeriesIndices);
            Collections.sort(plainIndices);
        }
        if (!timeSeriesIndices.isEmpty() && !plainIndices.isEmpty()) {
            throw new IllegalStateException(
                "enableMetricsTimeSeries is " + configured + ", but the namespace has metrics indices of both modes, "
                    + listed(timeSeriesIndices) + " time series and " + listed(plainIndices) + " plain. Delete the "
                    + "metrics indices of one mode, or use another namespace." + DELETE_THE_TEMPLATES_TOO);
        }
        if (!auto) {
            final boolean timeSeries = Boolean.parseBoolean(configured);
            final List<String> otherMode = timeSeries ? plainIndices : timeSeriesIndices;
            if (!otherMode.isEmpty()) {
                throw new IllegalStateException(
                    "enableMetricsTimeSeries is " + timeSeries + ", but the namespace has " + otherMode.size() + " "
                        + (timeSeries ? "plain" : "time series") + " metrics indices, " + otherMode.get(0)
                        + (otherMode.size() > 1 ? " and others" : "") + ". Set enableMetricsTimeSeries to "
                        + !timeSeries + " or auto, use another namespace, or delete these indices."
                        + DELETE_THE_TEMPLATES_TOO);
            }
            useMetricsIndexMode(timeSeries, configured, timeSeries
                ? "the namespace has no plain metrics index and the cluster is " + version
                : "the namespace has no time series metrics index");
            return;
        }
        followMetricsIndexMode(version, metricsTables, templates, timeSeriesIndices, plainIndices);
    }

    /**
     * Follows the mode of the metrics indices of the namespace, of its metrics templates when it has no metrics index.
     */
    private void followMetricsIndexMode(final ElasticSearchVersion version, final Set<String> metricsTables,
                                        final Map<String, IndexTemplate> templates,
                                        final List<String> timeSeriesIndices, final List<String> plainIndices) {
        if (!timeSeriesIndices.isEmpty() || !plainIndices.isEmpty()) {
            final boolean timeSeries = !timeSeriesIndices.isEmpty();
            useMetricsIndexMode(timeSeries, METRICS_TIME_SERIES_AUTO,
                                "the metrics indices of the namespace are " + (timeSeries ? "time series" : "plain"));
            return;
        }
        final List<String> timeSeriesTemplates = new ArrayList<>();
        final List<String> plainTemplates = new ArrayList<>();
        new TreeMap<>(templates).forEach((table, template) -> {
            if (metricsTables.contains(table)) {
                (isTimeSeries(template.getSettings()) ? timeSeriesTemplates : plainTemplates).add(table);
            }
        });
        if (!timeSeriesTemplates.isEmpty() && !plainTemplates.isEmpty()) {
            throw new IllegalStateException(
                "enableMetricsTimeSeries is auto, but the namespace has no metrics index and metrics index templates "
                    + "of both modes, " + listed(timeSeriesTemplates) + " time series and " + listed(plainTemplates)
                    + " plain. Delete the metrics index templates of one mode, or set enableMetricsTimeSeries to the "
                    + "mode to keep.");
        }
        if (!timeSeriesTemplates.isEmpty() || !plainTemplates.isEmpty()) {
            final boolean timeSeries = !timeSeriesTemplates.isEmpty();
            useMetricsIndexMode(timeSeries, METRICS_TIME_SERIES_AUTO, "the namespace has no metrics index and its "
                + "metrics index templates are " + (timeSeries ? "time series" : "plain"));
            return;
        }
        useMetricsIndexMode(
            true, METRICS_TIME_SERIES_AUTO, "the namespace has no metrics index and the cluster is " + version);
    }

    private void useMetricsIndexMode(final boolean timeSeries, final String configured, final String basis) {
        // advanced applies to the templates of the plain indices too, which Elasticsearch rejects first.
        if (timeSeries && StringUtil.isNotEmpty(config.getAdvanced())) {
            final List<String> configuredKeys = timeSeriesKeys(gson.fromJson(config.getAdvanced(), Map.class));
            if (!configuredKeys.isEmpty()) {
                throw new IllegalStateException(
                    "OAP sets " + configuredKeys + " of the time series indices, remove them from advanced");
            }
        }
        IndexController.INSTANCE.setEnableMetricsTimeSeries(timeSeries);
        log.info("enableMetricsTimeSeries is {}: {}, so metrics are stored in {} indices",
                 configured, basis, timeSeries ? "time series" : "plain");
    }

    /**
     * @param operation the request that failed
     */
    private String autoCannotRead(final String operation, final Exception e) {
        return "enableMetricsTimeSeries is auto, which follows the metrics indices and templates of namespace ["
            + config.getNamespace() + "], but OAP can't " + operation + ": " + e.getMessage()
            + ". Grant OAP the permission to do so. Setting enableMetricsTimeSeries to true or false skips this check:"
            + " check first which mode the existing metrics indices are, time series or plain, and set that one.";
    }

    private static boolean supportsTimeSeries(final ElasticSearchVersion version) {
        return !version.isOpenSearch() && !version.isEarlierThan(8, 5);
    }

    /**
     * @param name an index name without the namespace
     */
    private static boolean isMetricsIndex(final String name, final Set<String> metricsTables) {
        final String table = IndexNames.tableOf(name);
        return !table.equals(name) && (metricsTables.contains(table) || !table.equals(
            IndexController.METRICS_META_TABLE_NAME) && METRICS_TABLE_PREFIXES.stream().anyMatch(table::startsWith));
    }

    /**
     * @return the count and the first names
     */
    private static String listed(final List<String> names) {
        return names.size() + " " + names.subList(0, Math.min(LISTED_NAMES, names.size()))
            + (names.size() > LISTED_NAMES ? " and others" : "");
    }

    private static boolean isTimeSeries(final Map<String, Object> settings) {
        final Object index = settings == null ? null : settings.get("index");
        return index instanceof Map && TIME_SERIES_MODE.equals(((Map<?, ?>) index).get("mode"));
    }

    /**
     * Reads what Elasticsearch has installed for this OAP in one go: all the templates of the namespace, and the names
     * of all its indices. The boot then installs the models against what was read here, instead of reading the shared
     * tables again for every model. First decides how the metrics are stored, after the metrics indices and templates
     * read. Before anything is installed, logs whether this is a clean install, and which tables differ from what this
     * version declares.
     */
    @Override
    public void preInstallCheck(final List<Model> models) {
        final ElasticSearchClient esClient = (ElasticSearchClient) client;
        final String configured = String.valueOf(config.getEnableMetricsTimeSeries()).toLowerCase(Locale.ROOT);
        if (!List.of(METRICS_TIME_SERIES_AUTO, "true", "false").contains(configured)) {
            throw new IllegalStateException("enableMetricsTimeSeries is " + config.getEnableMetricsTimeSeries()
                                                + ", which is none of auto, true and false");
        }
        // false doesn't depend on the version: a cluster without time series indices has no index.mode to read.
        final ElasticSearchVersion version = "false".equals(configured) ? null : esClient.version();
        if ("true".equals(configured)) {
            if (version.isOpenSearch()) {
                throw new IllegalStateException(
                    "enableMetricsTimeSeries does not support OpenSearch, the cluster is " + version
                        + ". Set enableMetricsTimeSeries to false or auto.");
            }
            if (version.isEarlierThan(8, 5)) {
                throw new IllegalStateException(
                    "enableMetricsTimeSeries requires Elasticsearch 8.5+, the cluster is " + version
                        + ". Set enableMetricsTimeSeries to false or auto.");
            }
        }
        final Set<String> functionTables =
            config.isLogicSharding() ? FunctionCategory.allUniqueFunctionNames() : Collections.emptySet();
        final Set<String> metricsTables = new LinkedHashSet<>();
        metricsTables.add(IndexController.METRICS_LOGIC_TABLE_NAME);
        metricsTables.addAll(functionTables);
        models.stream()
              .filter(model -> model.isMetric() && model.isTimeRelativeID())
              .forEach(model -> metricsTables.add(IndexController.INSTANCE.getTableName(model)));
        metricsTables.remove(IndexController.METRICS_META_TABLE_NAME);

        final Map<String, IndexTemplate> templates;
        final Set<String> indexNames;
        try {
            templates = esClient.getTemplates();
            indexNames = esClient.getIndexNames();
        } catch (Exception e) {
            if (METRICS_TIME_SERIES_AUTO.equals(configured) && supportsTimeSeries(version)) {
                throw new IllegalStateException(autoCannotRead("list its index templates and indices", e), e);
            }
            // Such as a proxy that lets only requests with a table's name pass. The install doesn't depend on the check.
            log.warn("Elasticsearch pre-install check of namespace [{}] can't list the index templates and the indices. "
                         + "OAP reads each table by its name instead.", config.getNamespace(), e);
            selectMetricsIndexMode(configured, version, metricsTables, null, null);
            installedTables = new ConcurrentHashMap<>();
            return;
        }
        selectMetricsIndexMode(configured, version, metricsTables, templates, indexNames);

        final Map<String, List<Model>> modelsByTable = new TreeMap<>();
        models.forEach(model -> modelsByTable.computeIfAbsent(
            IndexController.INSTANCE.getTableName(model), table -> new ArrayList<>()).add(model));
        final Set<String> plannedTables = new TreeSet<>(modelsByTable.keySet());
        // The metrics of OAL and MAL, registered later, are stored in one table per function.
        plannedTables.addAll(functionTables);

        final Map<String, InstalledTable> readTables = new ConcurrentHashMap<>();
        for (final String table : plannedTables) {
            final List<Model> tableModels = modelsByTable.get(table);
            if (tableModels == null || tableModels.get(0).isTimeSeries()) {
                final IndexTemplate template = templates.get(table);
                if (template != null) {
                    readTables.put(table, installedTemplate(table, template));
                }
            } else if (indexNames.contains(table)) {
                esClient.getIndex(table).ifPresent(index -> readTables.put(table, installedIndex(table, index)));
            }
        }
        installedTables = readTables;

        // The init OAP installs the tables and may be doing so right now, so what this OAP sees tells nothing.
        if (RunningMode.isNoInitMode()) {
            return;
        }
        final Set<String> existingTables = new TreeSet<>(templates.keySet());
        indexNames.stream().map(IndexNames::tableOf).forEach(existingTables::add);
        existingTables.retainAll(plannedTables);
        if (existingTables.isEmpty()) {
            log.info("Elasticsearch pre-install check of namespace [{}]: clean install, none of the {} planned tables exists: {}",
                     config.getNamespace(), plannedTables.size(), plannedTables);
            return;
        }
        final Set<String> absentTables = new TreeSet<>(plannedTables);
        absentTables.removeAll(existingTables);
        log.info("Elasticsearch pre-install check of namespace [{}]: existing environment, {} of the {} planned tables exist. "
                     + "Not installed yet: {}",
                 config.getNamespace(), existingTables.size(), plannedTables.size(), absentTables);
        modelsByTable.forEach((table, tableModels) -> {
            final InstalledTable installed = readTables.get(table);
            if (installed != null) {
                logDifferences(table, installed.getMapping().getProperties(), tableModels);
            }
        });
    }

    /**
     * Logs how the installed table differs from what all its models together declare. New fields are added by the
     * install. A field installed with another type is an incompatible change, which Elasticsearch can't apply to an
     * existing index.
     */
    private void logDifferences(final String tableName, final Map<String, Object> installedFields,
                                final List<Model> models) {
        final Set<String> newFields = new TreeSet<>();
        final Map<String, Set<String>> declaredTypes = new TreeMap<>();
        for (final Model model : models) {
            createMapping(model).getProperties().forEach((field, mapping) -> {
                if (installedFields.containsKey(field)) {
                    declaredTypes.computeIfAbsent(field, name -> new TreeSet<>()).add(typeOf(mapping));
                } else {
                    newFields.add(field);
                }
            });
        }
        if (!newFields.isEmpty()) {
            log.info("Elasticsearch pre-install check: table [{}] gets the new fields {}.", tableName, newFields);
        }
        declaredTypes.forEach((field, types) -> {
            final String installedType = typeOf(installedFields.get(field));
            if (!types.contains(installedType)) {
                log.error("Elasticsearch pre-install check: table [{}] is not compatible with this version. Field [{}] is "
                              + "installed as type [{}], but declared as {}. Elasticsearch doesn't change the type of a "
                              + "field in an existing index.",
                          tableName, field, installedType, types);
            }
        });
    }

    /**
     * Returns the type of a field's mapping. Elasticsearch leaves out the type of a field that holds other fields.
     */
    private static String typeOf(final Object fieldMapping) {
        final Object type = fieldMapping instanceof Map ? ((Map<?, ?>) fieldMapping).get("type") : null;
        return type == null ? "object" : type.toString();
    }

    /**
     * Ends the reuse of what {@link #preInstallCheck} read. After the boot, runtime rules change the tables from
     * any OAP, so every check reads the table again.
     */
    public void forgetInstalledTables() {
        installedTables = null;
    }

    @Override
    public InstallInfo checkCompatible(Model model, StorageManipulationOpt opt) throws StorageException {
        final InstallInfoES installInfo = new InstallInfoES(model, config);
        final ElasticSearchClient esClient = (ElasticSearchClient) client;
        final String tableName = IndexController.INSTANCE.getTableName(model);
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
        // A template of one mode can have all the fields of the other, and the settings don't compare the mode when
        // the time series indices are off, but Elasticsearch rejects the writes of the other mode.
        final boolean ofTheMode = !model.isMetric() || !model.isTimeRelativeID()
            || isTimeSeries(table.settings) == IndexController.INSTANCE.isTimeSeriesIndexModel(model);
        if (RunningMode.isNoInitMode()) {
            // Do not check index settings and field types in the "no-init mode",
            // because the no-init mode OAP server doesn't take responsibility for index settings
            // or updating field types, it just cares about whether the data can be ingested without
            // reporting errors.
            installInfo.setAllFieldsExist(table.containsFieldNames(createMapping(model)));
            installInfo.setAllExist(installInfo.isAllFieldsExist() && ofTheMode);
            return;
        }
        installInfo.setAllFieldsExist(table.containsMapping(createMapping(model)));
        installInfo.setAllIndexSettingsExist(table.hasSettings(createSetting(model)));
        installInfo.setAllExist(installInfo.isAllFieldsExist() && installInfo.isAllIndexSettingsExist()
                                    && table.isConfiguredOrder() && ofTheMode);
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
            structures.putStructure(tableName, mapping, settings);
            final InstalledTable table = new InstalledTable(
                tableName, structures.getMapping(tableName), settings, true);
            boolean templateAcknowledged = esClient.createOrUpdateTemplate(
                tableName, settings, table.getMapping(), config.getIndexTemplateOrder());
            log.debug("create {} index template finished, isAcknowledged: {}", tableName, templateAcknowledged);
            if (!templateAcknowledged) {
                throw new IOException("create " + tableName + " index template failure");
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
        final List<String> configured = new ArrayList<>(IndexStructures.flattenSettings(settings).keySet());
        configured.retainAll(disablesSyntheticId()
            ? List.of("index.mode", "index.routing_path", "index.mapping.synthetic_id")
            : List.of("index.mode", "index.routing_path"));
        return configured;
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

    /**
     * One table as Elasticsearch has it at the moment of a read or a write. It never changes, so a check isn't
     * disturbed by the check of another model of the same table.
     */
    static final class InstalledTable {
        private final String name;
        private final Map<String, Object> settings;
        private final IndexStructures structure = new IndexStructures();
        /**
         * False when the installed template has another order than the configured one. An index has no order.
         */
        @Getter
        private final boolean configuredOrder;

        private InstalledTable(final String name, final Mappings mapping, final Map<String, Object> settings,
                               final boolean configuredOrder) {
            this.name = name;
            this.settings = settings;
            this.configuredOrder = configuredOrder;
            structure.putStructure(name, mapping, settings);
        }

        private Mappings getMapping() {
            return structure.getMapping(name);
        }

        private boolean containsMapping(final Mappings mapping) {
            return structure.containsMapping(name, mapping);
        }

        private boolean containsFieldNames(final Mappings mapping) {
            return structure.containsFieldNames(name, mapping);
        }

        private boolean hasSettings(final Map<String, Object> expected) {
            return structure.compareIndexSetting(name, expected);
        }

        private InstalledTable withNewFields(final Mappings newFields) {
            final InstalledTable table = new InstalledTable(name, getMapping(), settings, configuredOrder);
            table.structure.putStructure(name, newFields, Collections.emptyMap());
            return table;
        }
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
