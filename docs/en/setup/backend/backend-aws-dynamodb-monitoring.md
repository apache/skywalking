# AWS DynamoDb monitoring
SkyWalking leverages Amazon Kinesis Data Filehose with [Amazon CloudWatch](https://aws.amazon.com/cn/cloudwatch/) to transfer the metrics into the [Meter System](./../../concepts-and-designs/mal.md).

### Data flow
1. Amazon CloudWatch fetches metrics from DynamoDB and pushes metrics to SkyWalking OAP Server via Amazon Kinesis data firehose.
2. The SkyWalking OAP Server parses the expression with [MAL](../../concepts-and-designs/mal.md) to filter/calculate/aggregate and store the results.

### Set up
1. Create CloudWatch metrics configuration for DynamoDB, refer to [DynamoDB metrics configuration](https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/monitoring-cloudwatch.html)
   Create an Amazon Kinesis Data Firehose Delivery Stream, and set [AWS Kinesis Data Firehose receiver](./aws-firehose-receiver.md)'s address as HTTP(s) Destination, refer to [Create Delivery Stream](https://docs.aws.amazon.com/firehose/latest/dev/basic-create.html)3. Create a [metric stream](https://docs.aws.amazon.com/AmazonCloudWatch/latest/monitoring/CloudWatch-Metric-Streams.html), set namespace to DynanoDB, and set `Kinesis Data Firehose` to the firehose you just created.
2. Config [aws-firehose-receiver](aws-firehose-receiver.md) to receive data.
3. Create CloudWatch metric stream, and select the Firehose Delivery Stream which has been created above, set `Select namespaces` to `AWS/DynamoDB`, `Select output format` to `OpenTelemetry 0.7`. refer to [CloudWatch Metric Streams](https://docs.aws.amazon.com/AmazonCloudWatch/latest/monitoring/CloudWatch-Metric-Streams.html)

Read [Monitoring DynamoDB with SkyWalking](https://skywalking.apache.org/blog/2023-03-13-skywalking-aws-dynamodb/) for more details

### DynamoDB Monitoring
DynamoDB monitoring provides monitoring of the status and resources of the DynamoDB server. AWS user id is cataloged as a `Layer: AWS_DYNAMODB` `Service` in OAP.
Each DynamoDB table is cataloged as an `Endpoint` in OAP.

#### Supported Metrics
| Monitoring Panel | Unit | Metric Name | Description | Data Source |
|-----|-----|-----|-----|--|
| Read Usage |   unit/s  | aws_dynamodb_consumed_read_capacity_units <br /> aws_dynamodb_provisioned_read_capacity_units| The situation of read capacity units consumed and provisioned over the specified time period | Amazon CloudWatch |
| Write Usage |   unit/s  | aws_dynamodb_consumed_write_capacity_units <br /> aws_dynamodb_provisioned_write_capacity_units| The situation of write capacity units consumed and provisioned over the specified time period | Amazon CloudWatch |
| Successful Request Latency |  ms   | aws_dynamodb_get_successful_request_latency <br /> aws_dynamodb_put_successful_request_latency <br /> aws_dynamodb_query_successful_request_latency <br /> aws_dynamodb_scan_successful_request_latency | The latency of successful request | Amazon CloudWatch |
| TTL Deleted Item count |     | aws_dynamodb_time_to_live_deleted_item_count | The count of items deleted by TTL | Amazon CloudWatch |
| Throttle Events|     | aws_dynamodb_read_throttle_events <br /> aws_dynamodb_write_throttle_events | Requests to DynamoDB that exceed the provisioned read/write capacity units for a table or a global secondary index. | Amazon CloudWatch |
| Throttled Requests |     | aws_dynamodb_read_throttled_requests <br /> aws_dynamodb_write_throttled_requests | Requests to DynamoDB that exceed the provisioned throughput limits on a resource (such as a table or an index). | Amazon CloudWatch |
| Scan/Query Operation Returned Item Ccount |     | aws_dynamodb_scan_returned_item_count <br/>aws_dynamodb_query_returned_item_count<br /> | The number of items returned by Query, Scan or ExecuteStatement (select) operations during the specified time period. | Amazon CloudWatch |
| System Errors |    | aws_dynamodb_read_system_errors<br />aws_dynamodb_write_system_errors | The requests to DynamoDB or Amazon DynamoDB Streams that generate an HTTP 500 status code during the specified time period. | Amazon CloudWatch |
| User Errors |    | aws_dynamodb_user_errors | Requests to DynamoDB or Amazon DynamoDB Streams that generate an HTTP 400 status code during the specified time period.| Amazon CloudWatch |
| Condition Checked Fail Requests |     | aws_dynamodb_conditional_check_failed_requests  | The number of failed attempts to perform conditional writes.  | Amazon CloudWatch |
| Transaction Conflict |    | aws_dynamodb_transaction_conflict | Rejected item-level requests due to transactional conflicts between concurrent requests on the same items.  | Amazon CloudWatch |

### Customizations
You can customize your own metrics/expression/dashboard panel.
The metrics definition and expression rules are found in `/config/otel-rules/aws-dynamodb`.
The DynamoDB dashboard panel configurations ship from the SkyWalking Horizon UI bundle (apache/skywalking-horizon-ui); the OAP backend no longer hosts UI dashboard JSONs.
