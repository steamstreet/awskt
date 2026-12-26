# Deploying a native awskt Lambda

An AWS SAM example. The same settings apply in CDK, Terraform or CloudFormation.

```yaml
AWSTemplateFormatVersion: "2010-09-09"
Transform: AWS::Serverless-2016-10-31

Globals:
  Function:
    Runtime: provided.al2023
    Handler: bootstrap
    Architectures: [arm64]
    MemorySize: 256
    Timeout: 30
    Layers: [!Ref NativeLayer]
    Environment:
      Variables:
        LD_LIBRARY_PATH: /opt/lib:/lib64:/usr/lib64
        TABLE_NAME: !Ref Table

Resources:
  NativeLayer:
    Type: AWS::Serverless::LayerVersion
    Properties:
      ContentUri: order-stream/build/lambda/order-stream-native-layer.zip
      CompatibleRuntimes: [provided.al2023]
      CompatibleArchitectures: [arm64]

  Table:
    Type: AWS::DynamoDB::Table
    DeletionPolicy: Retain
    UpdateReplacePolicy: Retain
    Properties:
      BillingMode: PAY_PER_REQUEST
      AttributeDefinitions:
        - { AttributeName: pk, AttributeType: S }
        - { AttributeName: sk, AttributeType: S }
      KeySchema:
        - { AttributeName: pk, KeyType: HASH }
        - { AttributeName: sk, KeyType: RANGE }
      StreamSpecification: { StreamViewType: NEW_AND_OLD_IMAGES }
      TimeToLiveSpecification: { AttributeName: expiresAt, Enabled: true }

  Bus:
    Type: AWS::Events::EventBus
    Properties: { Name: orders }

  # DynamoDB stream -> events
  OrderStream:
    Type: AWS::Serverless::Function
    Properties:
      CodeUri: order-stream/build/lambda/order-stream.zip
      Environment:
        Variables:
          EventBusArn: !GetAtt Bus.Arn
          EventPosterSource: orders
      Policies:
        - EventBridgePutEventsPolicy: { EventBusName: !Ref Bus }
      Events:
        Stream:
          Type: DynamoDB
          Properties:
            Stream: !GetAtt Table.StreamArn
            StartingPosition: TRIM_HORIZON
            BatchSize: 100
            MaximumRetryAttempts: 10
            BisectBatchOnFunctionError: true
            DestinationConfig:
              OnFailure: { Type: SQS, Destination: !GetAtt StreamFailures.Arn }

  StreamFailures:
    Type: AWS::SQS::Queue
    Properties: { MessageRetentionPeriod: 1209600 }

  # Events -> queue -> worker
  FulfillmentQueue:
    Type: AWS::SQS::Queue
    Properties:
      VisibilityTimeout: 180        # at least six times the function timeout
      RedrivePolicy:
        deadLetterTargetArn: !GetAtt FulfillmentDeadLetters.Arn
        maxReceiveCount: 5

  FulfillmentDeadLetters:
    Type: AWS::SQS::Queue
    Properties: { MessageRetentionPeriod: 1209600 }

  FulfillmentRule:
    Type: AWS::Events::Rule
    Properties:
      EventBusName: !Ref Bus
      EventPattern: { detail-type: [OrderPlaced] }
      Targets:
        - { Id: queue, Arn: !GetAtt FulfillmentQueue.Arn }

  FulfillmentQueuePolicy:
    Type: AWS::SQS::QueuePolicy
    Properties:
      Queues: [!Ref FulfillmentQueue]
      PolicyDocument:
        Statement:
          - Effect: Allow
            Principal: { Service: events.amazonaws.com }
            Action: sqs:SendMessage
            Resource: !GetAtt FulfillmentQueue.Arn
            Condition: { ArnEquals: { "aws:SourceArn": !GetAtt FulfillmentRule.Arn } }

  Fulfillment:
    Type: AWS::Serverless::Function
    Properties:
      CodeUri: fulfillment/build/lambda/fulfillment.zip
      Policies:
        - DynamoDBCrudPolicy: { TableName: !Ref Table }
      Events:
        Queue:
          Type: SQS
          Properties:
            Queue: !GetAtt FulfillmentQueue.Arn
            FunctionResponseTypes: [ReportBatchItemFailures]
```

## Handler and event source must agree

A handler that reports partial failures returns normally. If the event source mapping does not have
`ReportBatchItemFailures`, Lambda ignores the response, and the failed records are lost.

| Entry point | `FunctionResponseTypes` on the mapping |
|---|---|
| `sqsBatchLambda` | **Required:** `ReportBatchItemFailures` |
| `sqsLambda`, `sqsRawLambda` | Leave out. One failure retries the batch |
| `eventBridgeLambda(batchSqs = true)` behind SQS | **Required:** `ReportBatchItemFailures` |
| `eventBridgeLambda()` behind SQS | Leave out |
| `dynamoKtStreamLambda(enableBatchItemFailures = false)` | Leave out. One failure retries the batch |
| `dynamoKtStreamLambda()` on a Kinesis stream | **Required:** `ReportBatchItemFailures` |

## Names awskt reads

| Variable | Used by |
|---|---|
| `EventBusArn` | `events`: the bus name or ARN. An `event-busv2` ARN selects the EventBridge v2 client |
| `EventPosterSource` | `events`: the default `source` of published events |
| `LogIncomingData` | `false` turns off the request log line |
| `AWS_REGION` and the credential variables | every client. Lambda sets them |
