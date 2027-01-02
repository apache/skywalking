# Use Grafana As The UI
SkyWalking provides [PromQL Service](../../api/promql-service.md), [LogQL Service](../../api/logql-service.md) and [TraceQL Service](../../api/traceql-service.md). You can choose [Grafana](https://grafana.com/) 
as the SkyWalking UI. About the installation and how to use please refer to the [official document](https://grafana.com/docs/grafana/v9.3/).

Notice <1>, Gafana is [AGPL-3.0 license](https://github.com/grafana/grafana/blob/main/LICENSE), which is very different from Apache 2.0.
Please follow AGPL 3.0 license requirements.

Notice <2>, SkyWalking always uses its native UI as first class. All visualization features are only available on native UI.
Grafana UI is an extension on our support of PromQL APIs. We don't maintain or promise the complete Grafana UI dashboard setup.

The [SkyWalking Showcase](https://github.com/apache/skywalking-showcase) runs Grafana with the setup this document
describes. Its data sources are in
[datasources.yaml](https://github.com/apache/skywalking-showcase/blob/main/deploy/platform/docker/config/grafana/datasources.yaml)
and its dashboards, General Service, General Relation, Service Mesh, Virtual-Database, Log, SkyWalking Trace, Zipkin
Trace and OTLP Trace, are JSON files in
[deploy/platform/config/grafana/dashboards](https://github.com/apache/skywalking-showcase/tree/main/deploy/platform/config/grafana/dashboards),
which you can import as a starting point. Each dashboard picks its data sources by name: `SkyWalkingPromQL`,
`SkyWalkingLogQL`, `SkywalkingTraceQL`, `ZipkinTraceQL` or `OTLPTraceQL`. Give your data sources the same names, or
change the dashboard's data source variable after importing it.

## Configure Data Source
### Prometheus Data Source
In the data source config panel, choose the `Prometheus` and set the url to the OAP server address, the default port is `9090`.
<img src="https://skywalking.apache.org/screenshots/9.6.0/promql/grafana-datasource.jpg"/>

### SkyWalking Data Source
Before you start, please install the [SkyWalking data source plugin](https://github.com/apache/skywalking-grafana-plugins).
In the data source config panel, choose the `SkyWalking` and set the url to the OAP server `graphql` service address, the default port is `12800`.
<img src="https://skywalking.apache.org/screenshots/9.7.0/promql/grafana-skywalking-datasource.jpg"/>

### Loki Data Source
In the data source config panel, choose the `Loki` and set the url to the OAP server address, the default port is `3100`.
<img src="https://skywalking.apache.org/screenshots/9.6.0/logql/grafana-loki-datasource.jpg"/>

### Tempo Data Source
In the data source config panel, choose the `Tempo` and set the url to the full OAP trace API address, including the context path. The default port is `3200`, for example `http://<oap-host>:3200/skywalking` for SkyWalking native trace, `http://<oap-host>:3200/zipkin` for Zipkin trace, or `http://<oap-host>:3200/otlp` for natively stored OTLP trace.
The SkyWalking native trace API context path is `/skywalking`, the Zipkin trace API context path is `/zipkin`, and the OTLP trace API context path is `/otlp`.
You can customize them via `SW_TRACEQL_REST_CONTEXT_PATH_SKYWALKING`, `SW_TRACEQL_REST_CONTEXT_PATH_ZIPKIN` and `SW_TRACEQL_REST_CONTEXT_PATH_OTLP` respectively. If you customize a path, use the customized path in the Grafana Tempo data source URL.
The OTLP data source serves the spans `receiver-otel` stores with `otlpTraceStorage: otlp`, the default, see [OpenTelemetry Trace Format](otlp-trace.md).

***Notice:*** The feature requires version `Grafana 12 or later`. And require disabling the Streaming option for the Tempo data source in the following configuration.

***Notice:*** OR (`||`) is not supported in TraceQL. Grafana's query builder emits `{(a || b)}` when several values of one
filter are selected, so select one value per filter; a query with `||` is refused with `400 OR (||) is not supported`.
The supported TraceQL subset is listed in [TraceQL Service](../../api/traceql-service.md#details-of-supported-traceql).
<img src="https://skywalking.apache.org/screenshots/10.4.0/traceql/grafana-tempo-datasource-streaming.png"/>

#### SkyWalking Native Trace
<img src="https://skywalking.apache.org/screenshots/10.4.0/traceql/grafana-tempo-skywalking-datasource.png"/>

#### Zipkin Trace
<img src="https://skywalking.apache.org/screenshots/10.4.0/traceql/grafana-tempo-zipkin-datasource.png"/>

#### OTLP Trace
Same as the Zipkin trace, with the URL `http://<oap-host>:3200/otlp`, for example a data source named `OTLPTraceQL`.
The `/otlp` data source is enabled by `SW_TRACEQL_ENABLE_DATASOURCE_OTLP`.

## Configure Metric Dashboards

### Dashboards Settings
The following steps are the example of config a `General Service` dashboard:
1. Create a dashboard named `General Service`. A [layer](../../../../oap-server/server-core/src/main/java/org/apache/skywalking/oap/server/core/analysis/Layer.java) is recommended as a dashboard.
2. Configure variables for the dashboard:
<img src="https://skywalking.apache.org/screenshots/9.6.0/promql/grafana-variables.jpg"/>
After configure, you can select the service/instance/endpoint on the top of the dashboard:
<img src="https://skywalking.apache.org/screenshots/9.6.0/promql/grafana-variables2.jpg"/>

### Add Panels
The following contents show how to add several typical metrics panels.
General settings:
1. Chose the metrics and chart. 
2. Set `Query options --> Min interval = 1m`, because the metrics min time bucket in SkyWalking is 1m.
3. Add PromQL expressions, use the variables configured above for the labels then you can select the labels value from top.
   **Note: Some metrics values may be required calculations to match units.**
4. Select the returned labels you want to show on panel.
5. Test query and save the panel.

#### Common Value Metrics
1. For example `service_apdex` and `Time series chart`.
2. Add PromQL expression, the metric scope is `Service`, so add labels `service` and `layer` for match.
3. Set `Connect null values --> Always` and `Show points --> Always` because when the query interval > 1hour or 1day SkyWalking return 
   the hour/day step metrics values.
<img src="https://skywalking.apache.org/screenshots/9.6.0/promql/grafana-panels.jpg"/>
#### Labeled Value Metrics
1. For example `service_percentile` and `Time series chart`.
2. Add PromQL expressions, the metric scope is `Service`, add labels `service` and `layer` for match.
   And it's a labeled value metric, add `labels='0,1,2,3,4'` filter the result label, and add`relabels='P50,P75,P90,P95,P99'` rename the result label.
3. Set `Connect null values --> Always` and `Show points --> Always` because when the query interval > 1hour or 1day SkyWalking return
   the hour/day step metrics values.
<img src="https://skywalking.apache.org/screenshots/9.6.0/promql/grafana-panels2.jpg"/>

#### Sort Metrics
1. For example `service_instance_cpm` and `Bar gauge chart`.
2. Add PromQL expressions, add labels `parent_service` and `layer` for match, add `top_n='10'` and `order='DES'` filter the result.
3. Set the `Calculation --> Latest*`.
<img src="https://skywalking.apache.org/screenshots/9.6.0/promql/grafana-panels3.jpg"/>

#### Sampled Records
Same as the Sort Metrics.

## Configure Topology Dashboards

### Dashboards Settings
For now, SkyWalking support `General Service` and `Service Mesh` topology dashboards, the layer is `GENERAL` and `MESH` respectively.
The following configuration can reuse the above `General Service` dashboard and add a new variable `Plugin_SkyWalking` for the dashboard:
<img src="https://skywalking.apache.org/screenshots/9.7.0/promql/grafana-variables-plugin-sw.jpg"/>

### Add Topology Panel
1. Chose the Node Graph chart.
2. Set `Layer` and `Service` by the variables. If you want to show all services in this layer, set `Service` empty.
3. Set `Node Metrics` and `Edge Metrics` which you want to show on the topology.
<img src="https://skywalking.apache.org/screenshots/9.7.0/promql/grafana-panels-topology.jpg"/>

## Configure Log Dashboard
### Dashboards Settings
The following steps are the example of config a log dashboard:
1. Create a dashboard named `Log`.
2. Configure variables for the dashboard:
<img src="https://skywalking.apache.org/screenshots/9.6.0/logql/grafana-loki-variables1.jpg"/>
3. Please make sure `service_instance` and `endpoint` variable enabled `Include All` option and set `Custom all value` to * or blank (typed by space button on the keyboard):
<img src="https://skywalking.apache.org/screenshots/9.6.0/logql/grafana-loki-variables2.jpg"/>
4. `Tags` variable is a little different from others, for more details, please refer [Ad hoc filters](https://grafana.com/docs/grafana/latest/visualizations/dashboards/build-dashboards/filter-group-by/), which Grafana 13.1 renamed to `Filter and Group by`:
<img src="https://skywalking.apache.org/screenshots/9.6.0/logql/grafana-loki-variables3.jpg"/>
5. After configure, you can select log query variables on the top of the dashboard:
<img src="https://skywalking.apache.org/screenshots/9.6.0/logql/grafana-loki-variables4.jpg"/>

### Add Log Panel
The following steps show how to add a log panel.
1. Choose `Logs` chart.
2. Set the `Line limit` value (The max number of logs to return in a query) and `Order` value (Determines the sort order of logs).
3. Add LogQL expressions, use the variables configured above for the labels and searching keyword.
Put the `service_instance` and `endpoint` variables in backticks and use the raw [format](https://grafana.com/docs/grafana/latest/dashboards/variables/variable-syntax/#advanced-variable-format-options),
such as ``{service="$service", endpoint=`${endpoint:raw}`}``. Without the raw format, Grafana escapes characters such as `.` and `{`
in the value, and no log is found. In double quotes, a double quote in the raw value ends it too early, and
a `\t` or `\n` in it is read as an escape.
4. Test query and save the panel.
<img src="https://skywalking.apache.org/screenshots/9.6.0/logql/grafana-logs-panel.jpg"/>

## Configure Relation Dashboards
### Dashboards Settings
The following steps are the example of config a `General Relation` dashboard:
1. Create a dashboard named `General Relation`.
2. Configure variables for the dashboard:
   <img src="https://skywalking.apache.org/screenshots/10.1.0/promql/grafana-relation-variables1.png"/>
   After configure, you can select the service/instance/endpoint and the dest service/instance/endpoint on the top of the dashboard:
   <img src="https://skywalking.apache.org/screenshots/10.1.0/promql/grafana-relation-variables2.png"/>
### Add Relation Metrics Panel
The following contents show how to add relation metric panels.
1. Chose the metrics and chart.
2. Set `Query options`, `Connect null values`, `Show points` and `Returned Labels`. Please refer `Configure Metric Dashboards` part.
3. Add PromQL expression, For all scopes, set `Layer`, `Dest Layer`, `Service` and `Dest Service` by the variables. For service instance relation scope, extra set `Service Instance` and `Dest Service Instance`.
For endpoint relation scope, extra set `Endpoint` and `Dest Endpoint`.
4. Test query and save the panel.
<img src="https://skywalking.apache.org/screenshots/10.1.0/promql/grafana-relation-panel.png"/>

## Configure Trace Dashboard
### SkyWalking Native Trace
#### Dashboards Settings
The following steps are an example of configuring a `Trace` dashboard for SkyWalking native trace:
1. Go to the `Explore` page, select the `Tempo` data source named `SkyWalkingTraceQL` (the name you configured). Add it to the dashboard and save it as `SkyWalking Trace`.
<img src="https://skywalking.apache.org/screenshots/10.4.0/traceql/grafana-tempo-skywalking-explore.png"/>
2. Configure variables for the dashboard:
***Notice:*** The variables (Service/Instance/Endpoint) querying leverage the Prometheus data source `SkyWalkingPromQL(DS_SW_Prometheus)`.
<img src="https://skywalking.apache.org/screenshots/10.5.0/traceql/grafana-tempo-skywalking-variables.png"/>
3. If you want the Service/Instance/Endpoint variables to support the `All` option,
enable `Allow custom values` and set `Custom all value` to `*` so it matches the backend wildcard.
<img src="https://skywalking.apache.org/screenshots/10.5.0/traceql/grafana-tempo-skywalking-variables-all.png"/>

#### Add Trace Panel
The following steps show how to add a trace panel for SkyWalking native trace.
1. Choose `Table` chart or edit your saved panel.
2. Set `Query type` to `Search` and set the query condition to variables, such as `Service Name` to `$Service`.
3. Set other query conditions if needed.
4. Test query and save the panel.
<img src="https://skywalking.apache.org/screenshots/10.5.0/traceql/grafana-tempo-skywalking-panel.png"/>
5. If you click the trace ID on the trace panel, it will jump to the explore page and show the trace details.
<img src="https://skywalking.apache.org/screenshots/10.4.0/traceql/grafana-tempo-skywalking-trace-detail.png"/>

### Zipkin Trace
Same as the SkyWalking native trace, but use the Zipkin Tempo data source you configured.
The following are the variables and trace panel configuration screenshots for Zipkin trace:
<img src="https://skywalking.apache.org/screenshots/10.5.0/traceql/grafana-tempo-zipkin-variables.png"/>
<img src="https://skywalking.apache.org/screenshots/10.5.0/traceql/grafana-tempo-zipkin-panel.png"/>

### OTLP Trace
The following steps are an example of configuring a `Trace` dashboard for the OTLP traces stored natively, using the
`OTLPTraceQL` data source configured in [OTLP Trace](#otlp-trace). The showcase's
[trace-otlp.json](https://github.com/apache/skywalking-showcase/blob/main/deploy/platform/config/grafana/dashboards/trace-otlp.json)
is this dashboard.
1. Go to the `Explore` page, select the `OTLPTraceQL` data source, add it to the dashboard and save it as `OTLP Trace`.
2. Add an `Ad hoc filters` variable named `filters` on the `OTLPTraceQL` data source. A viewer adds conditions from
   drop-downs, for example `resource.service.name`, `name`, `resource.service.instance.id`, `kind`, `status` or a span
   attribute such as `span.http.request.method`, and Grafana adds them to the panel's query. The values listed for a
   key are those of the spans the other filters match, so add `resource.service.name` first and `name` lists that
   service's span names. Services are listed by the name OAP stores them under, `group::name` when
   [service grouping](otlp-trace.md#service-group) is on. Only the `=` operator is supported; `!=` and the regex
   operators are refused.
3. Add `Text box` variables `min_duration` and `max_duration`, for example `100ms` or `1s`.
4. Choose `Table` chart, set `Query type` to `Search`, add a `Duration` condition `>` `$min_duration` and another `<`
   `$max_duration`, test the query and save the panel. An empty duration box adds no condition.

The `Service` and `Name` columns of the panel are those of each trace's root span, so a trace that matches the
filters may be listed under the service that started it. Expand a row to see the matched spans, or click the trace ID
to open the whole trace.

## Preview in the Showcase
The `grafana` feature of the [SkyWalking Showcase](https://skywalking.apache.org/docs/skywalking-showcase/next/readme/) sets up Grafana with the data sources above and dashboards for the `General` and `Service Mesh` layers, logs and traces. It is at http://localhost:3000 on Docker Compose, and on Kubernetes after `kubectl -n skywalking-showcase port-forward svc/grafana 3000:3000`.
Deploy it on your own machine, or let your AI coding agent deploy it with the [Showcase skill](https://skywalking.apache.org/get-started/#showcase-skill).

Notice, the Showcase doesn't provide all setups, as our monitoring targets expand fast. It is for helping you understand the above documents only.
