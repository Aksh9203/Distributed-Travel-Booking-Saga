# Deploy the travel booking saga

This guide deploys the saga and the email pipeline by hand in the AWS console. The live deployment was built this way.

The guide does not set up the API Gateway that `travel-api` calls. In the live deployment, that API Gateway was set up by hand, and its settings are not in this repository. To test a deployment without it, start runs in the Step Functions console as [step 10](#10-check-the-deployment) describes.

`template.yaml` is an AWS Serverless Application Model (SAM) template that has never been deployed. It has known problems, which are listed in [The SAM template](#the-sam-template). Don't rely on it without fixing and testing it first.

Use one region for every resource. The live deployment uses `us-east-1`.

## Before you start

You need these things:

- An AWS account and console access.
- The AWS CLI, for the commands in [Redrive the DLQ](#redrive-the-dlq).
- Java 21 and Maven 3.9 or later.
- An email address you can verify in SES.

## 1. Build the Lambda jar

From the repository root, run:

```bash
cd travel-workers
mvn -B package
```

Maven writes `travel-workers/target/travel-workers-1.0-SNAPSHOT.jar`, which is about 21 MB and contains every dependency. All six Lambda functions use this one jar. Don't upload `original-travel-workers-1.0-SNAPSHOT.jar`, because it has no dependencies.

## 2. Create the DynamoDB tables

Create five tables:

| Table | Partition key | Extra settings |
| :--- | :--- | :--- |
| `Travel_Payments` | `booking_id`, String | None |
| `Travel_Flights` | `booking_id`, String | None |
| `Travel_Hotels` | `booking_id`, String | None |
| `TravelOutbox` | `eventId`, String | DynamoDB stream with view type **New image**. TTL on the attribute `ttl`. |
| `Travel_RiskEvents` | `user_id`, String | Sort key `attempt_key`, String. TTL on the attribute `expires_at`. Provisioned capacity of 1 read and 1 write unit, which the AWS free tier covers. Turn auto scaling off, because it creates CloudWatch alarms. |

## 3. Create the SNS topic

Create a **Standard** topic named `TravelBookingAlerts`.

## 4. Create the SQS queues

1. Create a **Standard** queue named `TravelNotificationDLQ`. Set **Message retention period** to **14 days**. Leave its own dead-letter queue setting off.
2. Create a **Standard** queue named `TravelNotificationQueue` with these settings:
   - **Visibility timeout:** 60 seconds.
   - **Dead-letter queue:** on, set to `TravelNotificationDLQ`.
   - **Maximum receives:** 3.
3. Open `TravelNotificationQueue` and choose **Subscribe to Amazon SNS topic**. Pick `TravelBookingAlerts` and save. The console also adds the queue policy that lets SNS deliver.
4. Leave **raw message delivery** off on the subscription. The consumer expects the SNS envelope.
5. Create a **Standard** queue named `TravelOutboxRelayFailures`. Set **Message retention period** to **14 days**. The relay's trigger sends a note here about each batch it gives up on. Step 7 explains what the note holds.

## 5. Verify the sender in SES

1. In SES, open **Identities** and choose **Create identity**. Choose **Email address** and enter the sender address.
2. Open the link that SES emails to that address.

If your account is in the SES sandbox, also verify every address that receives booking emails.

## 6. Create the Lambda functions

Create six functions with runtime **Java 21**, a 30 second timeout, and 512 MB of memory. Upload the jar from step 1 to each one, and set the handler:

| Function | Handler |
| :--- | :--- |
| `TravelRiskFunction` | `com.travel.workers.RiskHandler::handleRequest` |
| `TravelPaymentFunction` | `com.travel.workers.PaymentHandler::handleRequest` |
| `TravelFlightFunction` | `com.travel.workers.FlightHandler::handleRequest` |
| `TravelHotelFunction` | `com.travel.workers.HotelHandler::handleRequest` |
| `TravelOutboxRelayFunction` | `com.travel.workers.OutboxRelayHandler::handleRequest` |
| `TravelNotificationConsumerFunction` | `com.travel.workers.NotificationConsumerHandler::handleRequest` |

Set these environment variables:

| Function | Variable | Value |
| :--- | :--- | :--- |
| `TravelOutboxRelayFunction` | `SNS_TOPIC_ARN` | The ARN of `TravelBookingAlerts`. The fallback ARN in the code does not exist. |
| `TravelNotificationConsumerFunction` | `SES_FROM_EMAIL` | The sender you verified in step 5 |

The table names default to the names in step 2. Set `RISK_TABLE_NAME`, `PAYMENT_TABLE_NAME`, `FLIGHT_TABLE_NAME`, `HOTEL_TABLE_NAME`, or `OUTBOX_TABLE_NAME` only if you used other names. Don't set `AWS_REGION`, because Lambda sets it.

When you create each function, choose to create a new role with basic Lambda permissions. That role lets the function write logs to CloudWatch Logs. Then add these permissions to each function's role:

| Function | Permissions |
| :--- | :--- |
| `TravelRiskFunction` | `dynamodb:PutItem` and `dynamodb:Query` on `Travel_RiskEvents` |
| `TravelPaymentFunction` | `dynamodb:PutItem` and `dynamodb:UpdateItem` on `Travel_Payments` and `TravelOutbox` |
| `TravelFlightFunction` | `dynamodb:PutItem` and `dynamodb:UpdateItem` on `Travel_Flights` and `TravelOutbox` |
| `TravelHotelFunction` | `dynamodb:PutItem` and `dynamodb:UpdateItem` on `Travel_Hotels` and `TravelOutbox` |
| `TravelOutboxRelayFunction` | The managed policy `AWSLambdaDynamoDBExecutionRole`, `sns:Publish` on `TravelBookingAlerts`, and `sqs:SendMessage` on `TravelOutboxRelayFailures` |
| `TravelNotificationConsumerFunction` | The managed policy `AWSLambdaSQSQueueExecutionRole`, and `ses:SendEmail` and `ses:SendRawEmail` |

## 7. Add the triggers

Add the permissions in step 6 first. Otherwise the console rejects the trigger.

Without the relay's trigger, nothing reads the `TravelOutbox` stream, so no email is ever sent. The saga still runs and writes its event records.

1. On `TravelOutboxRelayFunction`, add a **DynamoDB** trigger on the `TravelOutbox` stream:
   - **Batch size:** 10.
   - **Starting position:** Latest. Event records written before the trigger existed are never sent.
   - **On-failure destination:** `TravelOutboxRelayFailures`. Without one, Lambda drops a batch after its retries run out.
   - **Retry attempts:** 3.
   - **Split batch on error:** on. Lambda halves a failing batch, so one bad record doesn't hold back the others.
   - **Report batch item failures:** off. The relay doesn't report single failed records.

   A note in `TravelOutboxRelayFailures` names the shard and sequence numbers of the failed batch. It does not contain the event. DynamoDB keeps stream records for 24 hours, so read the events from the stream within that time.
2. On `TravelNotificationConsumerFunction`, add an **SQS** trigger on `TravelNotificationQueue`:
   - **Batch size:** 10.
   - **Report batch item failures:** on. With it, SQS delivers only the failed message again instead of the whole batch.

## 8. Create the state machine

1. In Step Functions, create a **Standard** state machine named `TravelBookingSaga`.
2. Copy all of `step-function.json.example` into the code editor.
3. Replace the 8 copies of `<AWS_ACCOUNT_ID>` with your account ID.
4. If you deploy outside `us-east-1`, replace the 8 copies of `us-east-1` with your region. Do the same in the event pattern in step 9.
5. The console creates a role for the state machine when you create it. Add `lambda:InvokeFunction` on `TravelRiskFunction`, `TravelPaymentFunction`, `TravelFlightFunction`, and `TravelHotelFunction` to that role.

When you update an existing deployment, follow this order:
1. Create the `Travel_RiskEvents` table.
2. Create `TravelRiskFunction` from the jar in step 1, and give its role the step 6 permissions. Upload the same jar to `TravelFlightFunction`, `TravelHotelFunction`, `TravelOutboxRelayFunction`, and `TravelNotificationConsumerFunction`.
3. Add `lambda:InvokeFunction` on `TravelRiskFunction` to the state machine's role, then save the new state machine definition. Without that permission, every booking ends at `Risk Check Failed`.
4. Upload the jar to `TravelPaymentFunction`.

The flight and hotel functions get the new jar before the definition because the definition calls them with `CANCEL`, and an older jar handles `CANCEL` differently. The payment function gets it last because the new jar no longer caps the amount at 1000, so it must not run before the risk check does. Do steps 3 and 4 close together: until step 4, the payment function runs its older jar, and a payment jar built before commit `8287aa3` can refund a booking that another execution paid for.

## 9. Get an email when a rollback fails

A run that ends with the error `CompensationFailed` needs a person to repair the records. The Step Functions metric `ExecutionsFailed` cannot tell these runs apart from declined payments, so use an EventBridge rule:

1. Create a **Standard** SNS topic named `TravelBookingOpsAlerts`. Leave encryption off. Add an **Email** subscription to your address and confirm it from your inbox. Don't use `TravelBookingAlerts`, because the notification queue reads that topic.
2. In EventBridge, open **Event buses**, open the `default` bus, and create a rule named `TravelSagaCompensationFailed`. Make it a rule with an event pattern. Don't use **Scheduled rules**, because those rules only run on a timer.
3. Use this event pattern. Replace the ARN with your state machine's ARN:
   ```json
   {
     "source": ["aws.states"],
     "detail-type": ["Step Functions Execution Status Change"],
     "detail": {
       "status": ["FAILED"],
       "error": ["CompensationFailed"],
       "stateMachineArn": ["arn:aws:states:us-east-1:<AWS_ACCOUNT_ID>:stateMachine:TravelBookingSaga"]
     }
   }
   ```
4. Set the target to the SNS topic `TravelBookingOpsAlerts`.

To test the rule, change `CompensationFailed` to `PaymentError` and start a run with an amount of 0. An email from AWS Notifications should arrive within about a minute. Then change the pattern back.

## 10. Check the deployment

In Step Functions, open `TravelBookingSaga` and choose **Start execution**. Each input needs all five fields, or the run fails with `States.Runtime` at the first step that reads the missing one. A run missing `destination` passes `Assess Risk` first, so it uses up one of that `userId`'s 3 attempts. Use a recipient address that SES accepts, a new `bookingId` for each run except test D, and a new `userId` for each test except tests D and V. Four runs by one `userId` within 10 minutes trip the velocity rule.

| Test | Input change | Expected end | Expected emails |
| :--- | :--- | :--- | :--- |
| A. Success | `"destination": "Paris"` | `Booking Success` | 1: `BOOKING_CONFIRMED`, with flight, hotel, and payment details |
| B. Hotel full | `"destination": "Atlantis"` | `Saga Fail`, error `SagaRollbackComplete` | 1: `PAYMENT_REFUNDED` |
| C. Flight fails | `"destination": "Mars"` | `Saga Fail`, error `SagaRollbackComplete` | 1: `PAYMENT_REFUNDED` |
| D. Reused ID | Test A's input again, with the same `bookingId` | `Duplicate Booking`, error `DuplicateBooking` | 0. Test A's rows stay unchanged. |
| E. Zero amount | `"amount": 0` | `Payment Fail`, error `PaymentError` | 0 |
| R1. Large amount | `"amount": 1500` | `Fraud Rejected`, error `FraudRejected`. No payment row. | 0 |
| R2. Limit amount | `"amount": 1000` | `Booking Success` | 1: `BOOKING_CONFIRMED` |
| V. Too many attempts | Four runs with one `userId` within 10 minutes, each with a new `bookingId` | Runs 1 to 3: `Booking Success`. Run 4: `Fraud Rejected`. | 3: `BOOKING_CONFIRMED` |

Start from this input for test A:

```json
{
  "bookingId": "bk-manual-001",
  "userId": "user-101",
  "userEmail": "you@example.com",
  "destination": "Paris",
  "amount": 250
}
```

## Redrive the DLQ

SQS does not move messages out of `TravelNotificationDLQ` on its own. Fix the cause first, and then move the messages back by hand.

1. Look at the messages:
   ```bash
   aws sqs receive-message \
     --queue-url <TravelNotificationDLQ_URL> \
     --attribute-names All \
     --max-number-of-messages 10
   ```
2. Move every message back to the main queue:
   ```bash
   aws sqs start-message-move-task \
     --source-arn <TravelNotificationDLQ_ARN> \
     --destination-arn <TravelNotificationQueue_ARN>
   ```
3. Check the move:
   ```bash
   aws sqs list-message-move-tasks \
     --source-arn <TravelNotificationDLQ_ARN>
   ```

You can also choose **Start DLQ redrive** on the DLQ's page in the SQS console.

## The SAM template

`template.yaml` describes the five tables, an SNS topic, the two notification queues, the six functions, and the state machine. The tables keep the names in step 2. The topic is named `TravelBookingEventsTopic-${Environment}`, not `TravelBookingAlerts`. The queues, the functions, and the state machine have an `-${Environment}` suffix. The template has no `TravelOutboxRelayFailures` queue, no `TravelBookingOpsAlerts` topic, and no EventBridge rule.

The table names have no suffix, so only one stage fits in each account and region. The `Environment` parameter's description still lists `dev`, `staging`, and `prod`.

The template has never been deployed, and these problems are known:

- `DefinitionUri` points at `step-function.json`, which is gitignored. Only the `.example` file is in the repository.
- The ARNs in the `.example` file name functions without the `-${Environment}` suffix, and they ignore the template's `DefinitionSubstitutions`.
- The template sets the `AWS_REGION` environment variable, which Lambda reserves. Deployment is expected to fail. This comes from the AWS documentation and was not tried.
- The template creates no API Gateway.
- The stream trigger on `TravelOutbox` has no `OnFailure` destination.
- `TravelNotificationDLQAlarm` has no `AlarmActions`, so it notifies no one.
