# Elasticsearch and OpenSearch
Elasticsearch and OpenSearch are supported as storage. The storage provider is **elasticsearch**.
This storage option is recommended for a large scale production environment, such as more than 1000 services, 10000 endpoints, and 100000 traces per minute, 
and plan to 100% sampling rate for the persistent in the storage. 

## OpenSearch

OpenSearch is a fork from ElasticSearch 7.11 but licensed in Apache 2.0.
OpenSearch storage shares the same configurations as ElasticSearch.
In order to activate OpenSearch as storage, set the storage provider to **elasticsearch**.

We support and tested the following versions of OpenSearch:

- 1.3.20
- 2.4.0, 2.8.0, 3.0.0

## Elasticsearch

**NOTE:** Elastic announced through their blog that Elasticsearch will be moving over to a Server Side Public
License (SSPL) and/or Elastic License 2.0(ELv2), since Feb. 2021, which is **incompatible with Apache License 2.0**.
Both of these licenses are not OSS licenses approved by the Open Source Initiative (OSI).
This license change is effective from Elasticsearch version 7.11.
So please choose the suitable ElasticSearch version according to your usage.
If you have concerns about SSPL/ELv2, choose the versions before 7.11 or switch to OpenSearch.

By default, SkyWalking uses following indices for various telemetry data.

* sw_management (All SkyWalking management data, e.g. UI dashboard settings, UI Menu, Continuous profiling policy)
* sw_metrics-all-`${day-format}` (All metrics/meters generated through MAL and OAL engines, and metadata of service/instance/endpoint)
* sw_log-`${day-format}` (Collected logs, exclude browser logs)
* sw_segment-`${day-format}` (Native trace segments)
* sw_browser_error_log-`${day-format}` (Collected browser logs)
* sw_zipkin_span-`${day-format}` (Zipkin trace spans)
* sw_records-all-`${day-format}` (All sampled records, e.g. slow SQLs, agent profiling, and ebpf profiling)

With [metrics in time series indices](#metrics-in-time-series-indices) on and `logicSharding` off, the metadata of service/instance/endpoint
and the other metrics whose model is not marked `timeRelativeID` are kept in sw_metrics-meta-`${day-format}` instead of sw_metrics-all-`${day-format}`.

SkyWalking rebuilds the ElasticSearch client on top of ElasticSearch REST API and automatically picks up
correct request formats according to the server-side version, hence you don't need to download different binaries
and don't need to configure different storage selectors for different ElasticSearch server-side versions anymore.

For now, SkyWalking supports ElasticSearch 7.x, ElasticSearch 8.x, ElasticSearch 9.x, and OpenSearch 1.x. On
Elasticsearch 8.5 and later, a new environment stores the metrics in
[time series indices](#metrics-in-time-series-indices) by default. The configurations are as follows:

_Notice, ElasticSearch 6 worked and is not promised due to end of life officially._

```yaml
storage:
  selector: ${SW_STORAGE:elasticsearch}
  elasticsearch:
    namespace: ${SW_NAMESPACE:""}
    clusterNodes: ${SW_STORAGE_ES_CLUSTER_NODES:localhost:9200}
    protocol: ${SW_STORAGE_ES_HTTP_PROTOCOL:"http"}
    trustStorePath: ${SW_STORAGE_ES_SSL_JKS_PATH:""}
    trustStorePass: ${SW_STORAGE_ES_SSL_JKS_PASS:""}
    keyStorePath: ${SW_STORAGE_ES_SSL_KEY_STORE_PATH:""} # Path to client certificate keystore for mutual TLS (OpenSearch/Elasticsearch client cert auth). Supports PKCS12 (.p12, .pfx) and JKS (.jks) formats.
    keyStorePass: ${SW_STORAGE_ES_SSL_KEY_STORE_PASS:""} # Password for the client certificate keystore. Can be managed via secretsManagementFile.
    user: ${SW_ES_USER:""}
    password: ${SW_ES_PASSWORD:""}
    secretsManagementFile: ${SW_ES_SECRETS_MANAGEMENT_FILE:""} # Secrets management file in the properties format includes the username, password, which are managed by 3rd party tool.
    dayStep: ${SW_STORAGE_DAY_STEP:1} # Represent the number of days in the one minute/hour/day index.
    indexShardsNumber: ${SW_STORAGE_ES_INDEX_SHARDS_NUMBER:1} # Shard number of new indexes
    indexReplicasNumber: ${SW_STORAGE_ES_INDEX_REPLICAS_NUMBER:1} # Replicas number of new indexes
    # Specify the settings for each index individually.
    # If configured, this setting has the highest priority and overrides the generic settings.
    specificIndexSettings: ${SW_STORAGE_ES_SPECIFIC_INDEX_SETTINGS:""}
    # Super data set has been defined in the codes, such as trace segments.The following 3 config would be improve es performance when storage super size data in es.
    superDatasetDayStep: ${SW_STORAGE_ES_SUPER_DATASET_DAY_STEP:-1} # Represent the number of days in the super size dataset record index, the default value is the same as dayStep when the value is less than 0
    superDatasetIndexShardsFactor: ${SW_STORAGE_ES_SUPER_DATASET_INDEX_SHARDS_FACTOR:5} #  This factor provides more shards for the super data set, shards number = indexShardsNumber * superDatasetIndexShardsFactor. Also, this factor effects Zipkin traces.
    superDatasetIndexReplicasNumber: ${SW_STORAGE_ES_SUPER_DATASET_INDEX_REPLICAS_NUMBER:0} # Represent the replicas number in the super size dataset record index, the default value is 0.
    indexTemplateOrder: ${SW_STORAGE_ES_INDEX_TEMPLATE_ORDER:0} # the order of index template
    bulkActions: ${SW_STORAGE_ES_BULK_ACTIONS:5000} # Execute the async bulk record data every ${SW_STORAGE_ES_BULK_ACTIONS} requests
    flushInterval: ${SW_STORAGE_ES_FLUSH_INTERVAL:5} # flush the bulk every 5 seconds whatever the number of requests
    concurrentRequests: ${SW_STORAGE_ES_CONCURRENT_REQUESTS:2} # the number of concurrent requests
    resultWindowMaxSize: ${SW_STORAGE_ES_QUERY_MAX_WINDOW_SIZE:10000}
    metadataQueryMaxSize: ${SW_STORAGE_ES_QUERY_MAX_SIZE:10000}
    segmentQueryMaxSize: ${SW_STORAGE_ES_QUERY_SEGMENT_SIZE:200}
    profileTaskQueryMaxSize: ${SW_STORAGE_ES_QUERY_PROFILE_TASK_SIZE:200}
    profileDataQueryBatchSize: ${SW_STORAGE_ES_QUERY_PROFILE_DATA_BATCH_SIZE:100}
    oapAnalyzer: ${SW_STORAGE_ES_OAP_ANALYZER:"{\"analyzer\":{\"oap_analyzer\":{\"type\":\"stop\"}}}"} # the oap analyzer.
    oapLogAnalyzer: ${SW_STORAGE_ES_OAP_LOG_ANALYZER:"{\"analyzer\":{\"oap_log_analyzer\":{\"type\":\"standard\"}}}"} # the oap log analyzer. It could be customized by the ES analyzer configuration to support more language log formats, such as Chinese log, Japanese log and etc.
    advanced: ${SW_STORAGE_ES_ADVANCED:""}
    # Set it to `true` could shard metrics indices into multi-physical indices
    # as same as the versions(one index template per metric/meter aggregation function) before 9.2.0.
    logicSharding: ${SW_STORAGE_ES_LOGIC_SHARDING:false}
    # Store the metrics in time series indices, which take less storage. auto: a new environment uses them on Elasticsearch 8.5 and later,
    # an existing one keeps its indices; plain indices on older Elasticsearch and on OpenSearch. true: always, needs Elasticsearch 8.5 or later. false: never.
    enableMetricsTimeSeries: ${SW_STORAGE_ES_ENABLE_METRICS_TIME_SERIES:"auto"}
    # Takes effect only when enableMetricsTimeSeries is on and Elasticsearch is 9.4+. false: OAP sets index.mapping.synthetic_id to false in the time series index templates. true: OAP doesn't set it, so a configured value or the Elasticsearch default applies.
    enableTimeSeriesSyntheticId: ${SW_STORAGE_ES_ENABLE_TIME_SERIES_SYNTHETIC_ID:false}
    # Custom routing can reduce the impact of searches. Instead of having to fan out a search request to all the shards in an index, the request can be sent to just the shard that matches the specific routing value (or values).
    enableCustomRouting: ${SW_STORAGE_ES_ENABLE_CUSTOM_ROUTING:false}
```

### ElasticSearch/OpenSearch With HTTPS SSL Encrypting Communications

#### Basic HTTPS with Server Certificate Verification

Example:

```yaml
storage:
  selector: ${SW_STORAGE:elasticsearch}
  elasticsearch:
    namespace: ${SW_NAMESPACE:""}
    user: ${SW_ES_USER:""} # User needs to be set when Http Basic authentication is enabled
    password: ${SW_ES_PASSWORD:""} # Password to be set when Http Basic authentication is enabled
    clusterNodes: ${SW_STORAGE_ES_CLUSTER_NODES:localhost:443}
    trustStorePath: ${SW_STORAGE_ES_SSL_JKS_PATH:"../es_keystore.jks"}
    trustStorePass: ${SW_STORAGE_ES_SSL_JKS_PASS:""}
    protocol: ${SW_STORAGE_ES_HTTP_PROTOCOL:"https"}
    ...
```
- File at `trustStorePath` is being monitored. Once it is changed, the ElasticSearch client will reconnect.
- `trustStorePass` could be changed in the runtime through [**Secrets Management File Of ElasticSearch Authentication**](#secrets-management-file-of-elasticsearch-authentication).

#### Mutual TLS (mTLS) with Client Certificate Authentication

For enhanced security, you can configure mutual TLS where the client presents a certificate to the server. This is commonly used with OpenSearch security plugin's client certificate authentication.

Example:

```yaml
storage:
  selector: ${SW_STORAGE:elasticsearch}
  elasticsearch:
    namespace: ${SW_NAMESPACE:""}
    clusterNodes: ${SW_STORAGE_ES_CLUSTER_NODES:localhost:9200}
    protocol: ${SW_STORAGE_ES_HTTP_PROTOCOL:"https"}
    trustStorePath: ${SW_STORAGE_ES_SSL_JKS_PATH:"../truststore.jks"}
    trustStorePass: ${SW_STORAGE_ES_SSL_JKS_PASS:"changeit"}
    keyStorePath: ${SW_STORAGE_ES_SSL_KEY_STORE_PATH:"../client.p12"}
    keyStorePass: ${SW_STORAGE_ES_SSL_KEY_STORE_PASS:"changeit"}
    ...
```

- `keyStorePath` points to the client certificate keystore file. Supports both PKCS12 (`.p12`, `.pfx`) and JKS (`.jks`) formats.
- `keyStorePass` is the password for the client keystore. Use empty string `""` for keystores without password.
- Both `trustStorePath` and `keyStorePath` files are being monitored. Once they are changed, the ElasticSearch client will reconnect.
- `trustStorePass` and `keyStorePass` could be changed in the runtime through [**Secrets Management File Of ElasticSearch Authentication**](#secrets-management-file-of-elasticsearch-authentication).
- When `keyStorePath` is configured, `keyStorePass` must also be provided (can be empty string for no password).

### Pre-install Check
Before OAP creates or updates anything, it reads the index templates and the index names of its [namespace](#about-namespace) and logs what it found.

- `clean install` means none of the tables OAP plans to install exists.
- `existing environment` means at least one exists, such as after a restart or an upgrade. The log lists the tables not installed yet. With `logicSharding`, a table of an OAL or MAL function is installed when the first metric uses the function, so some of them may stay in this list.
- `gets the new fields` lists the fields that this version adds to an installed table.
- An error with `is not compatible with this version` means that a field is installed with another type than this version declares. Elasticsearch doesn't change the type of a field in an existing index. OAP still starts.

The last two cover the fields of OAP's own entities, such as traffic, traces and logs, not those of the metrics that OAL and MAL generate, because OAP registers these metrics later.

If Elasticsearch, or a proxy in front of it, refuses to list the templates or the indices, OAP logs a warning and starts without this check.
With `enableMetricsTimeSeries: auto` on Elasticsearch 8.5+, OAP fails to boot instead, see [Choosing The Kind Of Indices](#choosing-the-kind-of-indices).

In the [no-init mode](../backend-start-up-mode.md#no-init-mode), OAP logs none of these, because the OAP in the init mode installs the tables.

### Daily Index Step
Daily index step(`storage/elasticsearch/dayStep`, default 1) represents the index creation period. In this period, metrics for several days (dayStep value) are saved.

In most cases, users don't need to change the value manually, as SkyWalking is designed to observe large-scale distributed systems.
But in some cases, users may want to set a long TTL value, such as more than 60 days. However, their ElasticSearch cluster may not be powerful enough due to low traffic in the production environment.
This value could be increased to 5 (or more) if users could ensure a single index could support the metrics and traces for these days (5 in this case).

For example, if dayStep == 11,
1. Data in [2000-01-01, 2000-01-11] will be merged into the index-20000101.
1. Data in [2000-01-12, 2000-01-22] will be merged into the index-20000112.

`storage/elasticsearch/superDatasetDayStep` overrides the `storage/elasticsearch/dayStep` if the value is positive.
This would affect the record-related entities, such as trace segments. In some cases, the size of metrics is much smaller than the record (trace). This would improve the shards balance in the ElasticSearch cluster.

NOTE: TTL deletion would be affected by these steps. You should set an extra dayStep in your TTL. For example, if you want to have TTL == 30 days and dayStep == 10, you are recommended to set TTL = 40.

### Secrets Management File Of ElasticSearch Authentication
The value of `secretsManagementFile` should point to the secrets management file absolute path.
The file includes the username, password, JKS password, and keystore password of the ElasticSearch server in the properties format.
```properties
user=xxx
password=yyy
trustStorePass=zzz
keyStorePass=aaa
```

The major difference between using `user, password, trustStorePass, keyStorePass` configs in the `application.yml` file is that the **Secrets Management File** is being watched by the OAP server.
Once it is changed manually or through a 3rd party tool, such as [Vault](https://github.com/hashicorp/vault),
the storage provider will use the new username, password, JKS password, and keystore password to establish the connection and close the old one. If the information exists in the file,
the `user/password/trustStorePass/keyStorePass` will be overridden.
If the new connection can't be established, for example because the ElasticSearch server doesn't accept the new password yet,
the OAP server keeps the old connection and tries again after 10 seconds, until it succeeds.


### Index Settings
The following settings control the number of shards and replicas for new and existing index templates. The update only got applied after OAP reboots.
```yaml
storage:
  elasticsearch:
    # ......
    indexShardsNumber: ${SW_STORAGE_ES_INDEX_SHARDS_NUMBER:1}
    indexReplicasNumber: ${SW_STORAGE_ES_INDEX_REPLICAS_NUMBER:1}
    specificIndexSettings: ${SW_STORAGE_ES_SPECIFIC_INDEX_SETTINGS:""}
    superDatasetIndexShardsFactor: ${SW_STORAGE_ES_SUPER_DATASET_INDEX_SHARDS_FACTOR:5}
    superDatasetIndexReplicasNumber: ${SW_STORAGE_ES_SUPER_DATASET_INDEX_REPLICAS_NUMBER:0}
```
The following table shows the relationship between those config items and Elasticsearch `index number_of_shards/number_of_replicas`.
And also you can [specify the settings for each index individually.](#specify-settings-for-each-elasticsearch-index-individually)

| index                                | number_of_shards | number_of_replicas   |
|--------------------------------------|------------------|----------------------|
| sw_ui_template                       | indexShardsNumber | indexReplicasNumber  |
| sw_metrics-all-`${day-format}`       | indexShardsNumber | indexReplicasNumber  |
| sw_metrics-meta-`${day-format}` (only with `enableMetricsTimeSeries` on and `logicSharding` off) | indexShardsNumber | indexReplicasNumber  |
| sw_log-`${day-format}`               | indexShardsNumber * superDatasetIndexShardsFactor | superDatasetIndexReplicasNumber  |
| sw_segment-`${day-format}`           | indexShardsNumber * superDatasetIndexShardsFactor | superDatasetIndexReplicasNumber  |
| sw_browser_error_log-`${day-format}` | indexShardsNumber * superDatasetIndexShardsFactor | superDatasetIndexReplicasNumber  |
| sw_zipkin_span-`${day-format}`       | indexShardsNumber * superDatasetIndexShardsFactor | superDatasetIndexReplicasNumber  |
| sw_ai_agent_session_data-`${day-format}` | indexShardsNumber * superDatasetIndexShardsFactor | superDatasetIndexReplicasNumber  |
| sw_ai_agent_session_flow-`${day-format}` | indexShardsNumber * superDatasetIndexShardsFactor | superDatasetIndexReplicasNumber  |
| sw_records-all-`${day-format}`       | indexShardsNumber | indexReplicasNumber  |

#### Advanced Configurations For Elasticsearch Index
You can add advanced configurations in `JSON` format to set `ElasticSearch index settings` by following [ElasticSearch doc](https://www.elastic.co/guide/en/elasticsearch/reference/current/index-modules.html)

For example, set [translog](https://www.elastic.co/guide/en/elasticsearch/reference/current/index-modules-translog.html) settings:

```yaml
storage:
  elasticsearch:
    # ......
    advanced: ${SW_STORAGE_ES_ADVANCED:"{\"index.translog.durability\":\"request\",\"index.translog.sync_interval\":\"5s\"}"}
```

#### Specify Settings For Each Elasticsearch Index Individually
You can specify the settings for one or more indexes individually by using `SW_STORAGE_ES_SPECIFIC_INDEX_SETTINGS`.

**NOTE:**
Supported settings:
- number_of_shards
- number_of_replicas

**NOTE:** These settings have the highest priority and will override the existing
generic settings mentioned in [index settings doc](#index-settings).

The settings are in `JSON` format. The index name here is logic entity name, which should exclude the `${SW_NAMESPACE}` which is `sw` by default, e.g.
```json
{
  "metrics-all":{
    "number_of_shards":"3",
    "number_of_replicas":"2"
  },
  "segment":{
    "number_of_shards":"6",
    "number_of_replicas":"1"
  }
}
```

This configuration in the YAML file is like this,
```yaml
storage:
  elasticsearch:
    # ......
    specificIndexSettings: ${SW_STORAGE_ES_SPECIFIC_INDEX_SETTINGS:"{\"metrics-all\":{\"number_of_shards\":\"3\",\"number_of_replicas\":\"2\"},\"segment\":{\"number_of_shards\":\"6\",\"number_of_replicas\":\"1\"}}"}
```

### Recommended ElasticSearch server-side configurations
You could add the following configuration to `elasticsearch.yml`, and set the value based on your environment.

```yml
# In tracing scenario, consider to set more than this at least.
thread_pool.index.queue_size: 1000 # Only suitable for ElasticSearch 6
thread_pool.write.queue_size: 1000 # Suitable for ElasticSearch 6 and 7

# When you face a query error on the traces page, remember to check this.
index.max_result_window: 1000000
```

We strongly recommend that you read more about these configurations from ElasticSearch's official documentation since they directly impact the performance of ElasticSearch.

### Metrics In Time Series Indices
OAP can store metrics in Elasticsearch [time series indices](https://www.elastic.co/guide/en/elasticsearch/reference/current/tsds.html)
(`index.mode: time_series`) to save storage. `enableMetricsTimeSeries` chooses the kind of the metrics indices. With the
default, `auto`, OAP chooses by the server and the environment:

| Server | New environment | Existing environment |
|---|---|---|
| Elasticsearch 8.5 and later, including 9.x | time series indices | keeps the kind it has |
| Elasticsearch 7.x and 8.0 to 8.4 | plain indices | plain indices |
| OpenSearch, all versions | plain indices | plain indices |

An environment is new when its namespace has no metrics index and no metrics index template. OAP never converts existing
indices, also not after an upgrade of OAP or Elasticsearch.

| Value | Metrics indices | OAP fails to boot when |
|---|---|---|
| `auto` (default) | as in the table above | on Elasticsearch 8.5 and later, the namespace has metrics indices of both kinds, or OAP can't read them |
| `true` | time series | the server is OpenSearch or Elasticsearch before 8.5, or the namespace has plain metrics indices |
| `false` | plain | the namespace has time series metrics indices |

The value is case-insensitive. OAP fails to boot on any other value, except the YAML booleans such as `yes` and `off` in
`application.yml` or in the environment variable, which the configuration loader reads as `true` and `false`. The details
are in [Choosing The Kind Of Indices](#choosing-the-kind-of-indices).

```yaml
storage:
  elasticsearch:
    # ......
    enableMetricsTimeSeries: ${SW_STORAGE_ES_ENABLE_METRICS_TIME_SERIES:"auto"}
    enableTimeSeriesSyntheticId: ${SW_STORAGE_ES_ENABLE_TIME_SERIES_SYNTHETIC_ID:false}
```

With time series indices, the minute, hour and day points of the metrics whose model is marked `timeRelativeID` (the
OAL, MAL and meter metrics, and the built-in relation metrics) are stored in time series indices. Records, traces, logs, management
data and the other metrics, such as the service/instance/endpoint traffic, stay in plain indices. With
`logicSharding: false` these other metrics move from `metrics-all` to a new plain table `metrics-meta`
(sw_metrics-meta-`${day-format}`); give their `specificIndexSettings` under the `metrics-meta` key. Writing a point
again overwrites it, and TTL deletes whole daily indices as before.

The `@timestamp` of a point is its time bucket read as a UTC time, whatever the time zone of OAP: the point of the minute
`202612281030` has `2026-12-28T10:30:00Z`, and stays in the daily index of its time bucket. When OAP doesn't run in UTC,
the `@timestamp` is not the real time of the point but differs from it by the UTC offset of OAP, which matters when you
read these indices directly, e.g. in Kibana.

OAP is tested with time series indices on Elasticsearch 8.5.0, 8.6.2, 8.7.1, 8.8.2, 8.9.2, 8.12.2, 8.13.4, 8.18.8, 9.3.0 and 9.6.0.
Elasticsearch before 8.5 and OpenSearch have no time series index mode.

The saving depends on the license. From Elasticsearch 8.17 on, the synthetic `_source` needs an Enterprise subscription;
without it the `_source` is stored in full, and a time series index is still smaller through a smaller `_id` and the
documents sorted by series. With the default metrics of OAP at 1000 services, 120 minutes of data and the indices merged
into one segment, a time series index took about 60% to 70% of the storage of a plain index with a basic license and
about 25% to 30% with a trial license on Elasticsearch 9.6.0, and about 65% to 78% and 33% to 40% on 8.18.8. The saving
grows with the points of each series: a whole day of data at 100 services took about half with a basic license. A new
daily index saves little at first, and may take more storage than a plain index until Elasticsearch merges its segments.
Data with only a few metric tables may take more storage than in a plain index. In the same test, writing took about
0.65 to 0.75 times the Elasticsearch CPU of a plain index, and `top_n` queries were about 6 to 8 times faster.

`enableTimeSeriesSyntheticId` applies to Elasticsearch 9.4+. Off by default, OAP sets `index.mapping.synthetic_id: false`
in the templates, so Elasticsearch stores the `_id`. On, OAP doesn't set it, and a configured value or the Elasticsearch
default applies: on 9.6.0 the index above took about 45% to 55% and 20% to 25% of a plain index instead of about 60% to
70% and 25% to 30%, at the cost of about 1.2 to 1.5 times the Elasticsearch CPU of a plain index to write (instead of
0.65 to 0.75 times) and slower reads of points.

OAP sets `index.mode` and `index.routing_path` in the templates of these tables, and `index.mapping.synthetic_id` on 9.4+ while
`enableTimeSeriesSyntheticId` is off. Don't set them in `advanced` or `specificIndexSettings`: when OAP uses time series
indices, it fails to boot when they are set in `advanced`. It also fails to boot when they are set in the
`specificIndexSettings` of these tables, but an OAP in the [no-init mode](../backend-start-up-mode.md#no-init-mode)
doesn't check this, because it doesn't install the templates.

OAP reads points by `_mget` with the `_id` it computes the way Elasticsearch generates it, in the layout it learns for
each index from the `_id`s Elasticsearch answers with; until then it looks up all three layouts, those of the indices
created by Elasticsearch 8.5 to 8.12, by 8.13 and later, and with the synthetic `_id` of 9.4 and later. An index whose
`_id` matches none is read by search instead (each OAP node writing to the index logs an ERROR once for it), which
is slower and doesn't see the points written since the last refresh.
OAP keeps the layout it learns for each index until it restarts, or until a read finds the index deleted. Restart all
OAP nodes after changing `enableTimeSeriesSyntheticId`, after an Elasticsearch upgrade that changes the default of the
synthetic `_id`, or after deleting the metrics indices of the current day while OAP runs: otherwise, when the index
created again under the same name has another layout, OAP doesn't read its points until it restarts or the day changes.

When some documents fail in the `_mget`, or the search of an index fails (the request fails or times out, or a shard
fails), OAP leaves out these points and logs one WARN for the read, starting with `Failed to get N documents of metric`;
the read doesn't fail. As with the documents of a plain index that fail in the `_mget`, the points left out are written
as new points in this round.

#### Choosing The Kind Of Indices
OAP decides between plain and time series indices in the [pre-install check](#pre-install-check), before it installs
any table, from the value of `enableMetricsTimeSeries` and the metrics indices of the [namespace](#about-namespace)
from any day, open or closed:

- `false`: plain indices. OAP fails to boot when the namespace has a time series metrics index. OAP reads the
  `index.mode` of the metrics indices in one request, only when the namespace has a metrics index, so a new
  environment needs no extra request.
- `true`: time series indices. OAP fails to boot on OpenSearch and on Elasticsearch before 8.5 (use `false` or `auto`
  there), and when the namespace has a plain metrics index.
- `auto`:
  - On OpenSearch and on Elasticsearch before 8.5, OAP uses plain indices, whatever the namespace has.
  - When all the metrics indices are of one kind, OAP keeps that kind.
  - When there are metrics indices of both kinds, OAP fails to boot; the error gives the number of each kind and up to
    the first three names.
  - When there is no metrics index but there are metrics templates, the templates of the metrics tables that OAP
    installs (not that of `metrics-meta`), OAP follows the kind of the templates. When there are templates of both
    kinds, OAP fails to boot.
  - When there is neither, as in a new environment, OAP uses time series indices.

An OAP in the [no-init mode](../backend-start-up-mode.md#no-init-mode) decides by the same rules by itself, then waits
as usual until the OAP in the init mode has installed the tables. All the OAP nodes must use the same value: otherwise
a no-init OAP keeps waiting for tables that the init OAP doesn't install, and logs that not all required resources of
a model exist, `OAP is running in 'no-init' mode, waiting create or update... retry 3s later`.

On Elasticsearch 8.5+, `auto` needs OAP to list the templates and the indices of the namespace, and to read the index
mode of its metrics indices (the settings of the indices): when Elasticsearch, or a proxy in front of it, refuses, OAP
fails to boot, and the error names the request that failed. Grant OAP the permission of that request. If you can't, check
which kind the existing metrics indices are, and set `enableMetricsTimeSeries` to `true` or `false` to match. With these
values, OAP still checks the metrics indices and fails to boot on the other kind. Only when it can't read them, it logs a
warning and starts without checking them, as in the [pre-install check](#pre-install-check).

The kind of indices is only for a new environment: choose it before OAP stores metrics in the namespace, and don't
switch it afterwards, as OAP wouldn't show the metrics stored before. When OAP fails to boot because the namespace has
metrics indices of the other kind, the error gives their number and the name of the first. Set
`enableMetricsTimeSeries` to the other of `true` and `false` or to `auto`, use a new namespace, or delete the metrics
indices (including `metrics-meta`). When
the namespace has metrics indices of both kinds, every value fails: delete the metrics indices of one kind, or use a
new namespace. When deleting metrics indices, also delete the metrics index templates of their kind, or start the OAP
in the init or default mode first, which puts the templates of its kind again: until then, a metrics index that
Elasticsearch creates from a template left behind is of the kind of that template. A no-init OAP waits until the template of a
metrics table is of its kind. Switching only `enableTimeSeriesSyntheticId` doesn't need any
of these.

### About Namespace
When a namespace is set, all index names in ElasticSearch will use it as the prefix.
