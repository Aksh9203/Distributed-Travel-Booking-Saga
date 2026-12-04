# Distributed travel booking saga

[![CI](https://github.com/Aksh9203/Distributed-Travel-Booking-Saga/actions/workflows/ci.yml/badge.svg)](https://github.com/Aksh9203/Distributed-Travel-Booking-Saga/actions/workflows/ci.yml)
[![Java](https://img.shields.io/badge/Java-21-orange?logo=openjdk)](https://openjdk.org/)
[![Spring Boot](https://img.shields.io/badge/Spring_Boot-4.0-brightgreen?logo=springboot)](https://spring.io/projects/spring-boot)
[![AWS Step Functions](https://img.shields.io/badge/AWS-Step_Functions-FF4F8B?logo=amazonaws)](https://aws.amazon.com/step-functions/)
[![DynamoDB](https://img.shields.io/badge/Amazon-DynamoDB-4053D6?logo=amazondynamodb)](https://aws.amazon.com/dynamodb/)
[![License](https://img.shields.io/badge/License-MIT-blue.svg)](LICENSE)

Three AWS Lambda functions run a travel booking: one takes the payment, one books the flight, and one books the hotel. AWS Step Functions calls them in that order. When a later step fails, the state machine undoes the steps that already finished.

Each step writes its business record and an event record in one DynamoDB transaction. A separate pipeline of two more Lambda functions reads the event records and emails the customer through SNS, SQS, and SES.

The payment, flight, and hotel services are simulations. No card is charged and no supplier is called. Fixed inputs make a step fail, so you can watch a rollback. See [Failure triggers](#failure-triggers).

The live deployment in `us-east-1` was created by hand in the AWS console. The AWS Serverless Application Model (SAM) template in `infrastructure/template.yaml` has never been deployed. See [Known limitations](#known-limitations).

## Contents

- [The problem](#the-problem)
- [Architecture](#architecture)
- [How the saga runs](#how-the-saga-runs)
- [How events become emails](#how-events-become-emails)
- [Failure triggers](#failure-triggers)
- [Known limitations](#known-limitations)
- [Repository layout](#repository-layout)
- [Build and test](#build-and-test)
- [Run travel-api](#run-travel-api)
- [Deploy](#deploy)
- [License](#license)

## The problem

One booking touches three services, and each service owns its own table: `Travel_Payments`, `Travel_Flights`, and `Travel_Hotels`. No single database transaction covers all three. This design has to handle three problems:

1. **Partial bookings.** The payment can succeed and the hotel can then fail. Something has to refund the payment and cancel the flight.
2. **Dual writes.** A dual write saves a record and then publishes an event in two separate calls. The service can crash between the two calls. The record then exists, but no one hears about it.
3. **Reservations for unpaid bookings.** If the flight and hotel are booked before the payment, a declined card leaves reservations that someone has to cancel.

The design answers the first problem with a saga, the second with a transactional outbox, and the third by taking the payment first. A saga is a series of steps, each with its own local write. When a step fails, the saga runs undo steps that reverse the earlier writes. A transactional outbox writes the event to an outbox table in the same transaction as the record, and a separate process publishes the event later.

## Architecture

```mermaid
flowchart TD
    Client["travel-api (Spring Boot)"] -->|"POST with x-api-key"| APIGW["API Gateway"]
    APIGW -->|"Start execution"| SFN["Step Functions: TravelBookingSaga"]

    subgraph Booking["Booking path (synchronous)"]
        SFN -->|"check"| Risk["TravelRiskFunction"]
        Risk -->|"PutItem, Query"| RiskT[("Travel_RiskEvents")]
        SFN -->|"PAY"| Pay["TravelPaymentFunction"]
        SFN -->|"BOOK"| Flight["TravelFlightFunction"]
        SFN -->|"BOOK"| Hotel["TravelHotelFunction"]
        Pay -->|"TransactWriteItems"| PayT[("Travel_Payments")]
        Flight -->|"TransactWriteItems"| FlightT[("Travel_Flights")]
        Hotel -->|"TransactWriteItems"| HotelT[("Travel_Hotels")]
        Pay --> Outbox[("TravelOutbox")]
        Flight --> Outbox
        Hotel --> Outbox
    end

    subgraph Notify["Notification path (asynchronous)"]
        Outbox -.->|"DynamoDB Stream, NEW_IMAGE"| Relay["TravelOutboxRelayFunction"]
        Relay -->|"Publish"| SNS["SNS topic: TravelBookingAlerts"]
        SNS --> SQS["SQS queue: TravelNotificationQueue"]
        SQS -.->|"after 3 failed deliveries"| DLQ["SQS queue: TravelNotificationDLQ"]
        SQS --> Consumer["TravelNotificationConsumerFunction"]
        Consumer -->|"SendEmail"| SES["SES"]
    end
```

## How the saga runs

### Risk check first

The state machine definition is in [`infrastructure/step-function.json.example`](infrastructure/step-function.json.example). It starts at `Assess Risk`, then runs `Process Payment`, `Book Flight`, and `Book Hotel`, and ends at `Booking Success`.

`Assess Risk` runs `RiskHandler` before anything is charged. It rejects a booking if either rule applies:
- The amount is over 1000. An amount of exactly 1000 passes.
- The same `userId` has made more than 3 booking attempts in the last 10 minutes, counting this one. Rejected attempts count too, so someone who keeps retrying stays blocked until they stop for 10 minutes.

A rejected booking ends at `Fraud Rejected` with the error `FraudRejected`. Nothing is charged or booked, and no email is sent.

Each attempt is one row in the `Travel_RiskEvents` table. The row is keyed by `user_id` and by the run's start time plus its execution ID, and it expires after a day: DynamoDB's TTL deletes expired rows, usually within a few days. Old rows never affect the count, because the check reads only the last 10 minutes. The check counts that user's rows from the 10 minutes before the run started. A retried call writes the same row again, so it never counts one booking twice.

If `Assess Risk` itself keeps failing, for example while DynamoDB is unavailable, it is retried 3 times and then the run ends at `Risk Check Failed` with the error `RiskCheckError`. Nothing is charged. The check fails closed: while it cannot run, no booking goes through unchecked.

### Payment first

The payment runs first so that a declined payment ends the run before any flight or hotel is booked. In that case `Undo Payment` finds no payment and does nothing, the run ends at `Payment Fail` with the error `PaymentError`, and no table has a new row.

A payment can commit and its Lambda call can then fail, for example on a timeout. `Process Payment` retries up to 3 times on a Lambda service error or a function timeout (`Sandbox.Timedout`), and a retry returns the payment that is already written. If the step still fails, `Undo Payment` refunds the payment, and the run ends at `Payment Fail`. If `Undo Payment` fails after all its retries, the run ends with `CompensationFailed`.

### One booking per booking ID

`Process Payment` claims the booking ID. It writes the payment row only if no row has that `bookingId` yet, using the DynamoDB condition `attribute_not_exists(booking_id)`. The row also stores the Step Functions execution ID. A refund changes the row only if the row has the refunding execution's ID.

A later run with the same `bookingId`, an amount above 0, and a booking that passes the risk check ends at `Duplicate Booking` with the error `DuplicateBooking`. It stops before it charges, books, or undoes anything, so the first booking stays as it was. If one execution runs `Process Payment` twice, the second call returns the first transaction and writes nothing.

A declined payment writes no row, so its `bookingId` can be used again. A booking that was rolled back keeps its `bookingId`. In the live deployment, the hand-built API Gateway starts each run with `StartExecution` and does not wait for the run to end. A `travel-api` caller therefore does not see `DuplicateBooking`. The error shows on the execution in Step Functions.

### Compensation

Each booking step has a `Catch` that starts the undo steps for everything that ran before it, in reverse order:

| Failed step | Undo steps that run |
| :--- | :--- |
| `Book Flight` | `Undo Flight`, then `Refund Payment` |
| `Book Hotel` | `Undo Hotel`, then `Undo Flight`, then `Refund Payment` |

The undo steps also cover the step that failed. A Lambda function can commit its write and then fail before it returns, so the state machine cannot tell whether the failed step wrote anything. An undo step on a booking that was never written does nothing. The cancel uses a DynamoDB condition, `attribute_exists(booking_id)`, so it writes no row and no event.

Each undo step retries up to 6 times on any error. The waits start at 1 second and double each time. If `Undo Hotel` or `Undo Flight` still fails, `Refund Payment` runs anyway, so the customer gets the money back. The run then ends in one of two ways:

- **`SagaRollbackComplete`.** Every undo step succeeded. The records are consistent.
- **`CompensationFailed`.** At least one undo step failed after all its retries. A person has to repair the records. The live deployment emails an operations address for these runs through an EventBridge rule. The rule was tested by hand on the live deployment, by changing its pattern to match `PaymentError` as [step 9 of the deployment guide](infrastructure/README.md#9-get-an-email-when-a-rollback-fails) describes.

```mermaid
sequenceDiagram
    autonumber
    participant SFN as Step Functions
    participant Pay as PaymentHandler
    participant Flight as FlightHandler
    participant Hotel as HotelHandler

    SFN->>Pay: PAY
    Pay-->>SFN: PAYMENT PROCESSED
    SFN->>Flight: BOOK
    Flight-->>SFN: CONFIRMED
    SFN->>Hotel: BOOK, destination "Atlantis"
    Hotel-->>SFN: error "Hotel is full. Try Later"
    Note over SFN: Catch starts the undo steps
    SFN->>Hotel: CANCEL (no hotel row, so nothing changes)
    SFN->>Flight: CANCEL
    Flight-->>SFN: CANCELLED
    SFN->>Pay: REFUND
    Pay-->>SFN: REFUNDED
    Note over SFN: Run ends at Saga Fail, error SagaRollbackComplete
```

### Transactional outbox

Every action, including each undo, sends one DynamoDB `TransactWriteItems` request with two items:

1. The business record in `Travel_Payments`, `Travel_Flights`, or `Travel_Hotels`.
2. An event record in `TravelOutbox`.

DynamoDB applies both items or neither. A crash cannot leave a business record without its event.

[`OutboxHelper`](travel-workers/src/main/java/com/travel/workers/OutboxHelper.java) builds the event record. It has the attributes `eventId`, `bookingId`, `eventType`, `payload`, `createdAt`, and `ttl`. The `ttl` is 7 days after `createdAt`, so DynamoDB deletes old event records when TTL is enabled on the table.

## How events become emails

The booking path does not wait for email. The state machine has no SNS or SES step.

1. The `TravelOutbox` table streams each new item (`NEW_IMAGE`) to [`OutboxRelayHandler`](travel-workers/src/main/java/com/travel/workers/OutboxRelayHandler.java).
2. The relay skips every stream record that is not an `INSERT`. It publishes the payload to SNS with the message attributes `eventType`, `bookingId`, and `eventId`.
3. `TravelNotificationQueue` is subscribed to the topic.
4. [`NotificationConsumerHandler`](travel-workers/src/main/java/com/travel/workers/NotificationConsumerHandler.java) reads batches from the queue, removes the SNS envelope, and sends an HTML and text email through SES. It escapes every payload field before it puts the field in the HTML.

The consumer emails only two event types, so each booking sends one email:

- `BOOKING_CONFIRMED`, written by `Book Hotel`, the last booking step. It carries the destination, flight number, hotel reference, transaction ID, and amount.
- `PAYMENT_REFUNDED`, written by `Refund Payment`, the last undo step, or by `Undo Payment`. It carries the destination and amount. The event from `Refund Payment` also carries the transaction ID.

The other events (`PAYMENT_COMPLETED`, `FLIGHT_BOOKED`, `FLIGHT_CANCELLED`, `HOTEL_CANCELLED`) still go to SNS, and the consumer does not email them. A declined payment sends no email.

A message with no `userEmail` is skipped. When one send fails, the consumer reports only that message as failed (`ReportBatchItemFailures`). SQS then delivers only that message again. After 3 failed deliveries, SQS moves the message to `TravelNotificationDLQ`, the dead-letter queue (DLQ).

Moving messages from the DLQ back to the main queue is a manual step. See [Redrive the DLQ](infrastructure/README.md#redrive-the-dlq).

## Failure triggers

These inputs make a step fail on purpose:

| Input | What fails | How the run ends |
| :--- | :--- | :--- |
| `"amount"` above `1000` | `RiskHandler` rejects the booking | `Fraud Rejected`, error `FraudRejected`. No payment row. |
| A 4th run by one `userId` within 10 minutes | `RiskHandler` rejects the booking | `Fraud Rejected`, error `FraudRejected`. No payment row. |
| `"amount"` `0` or less | `PaymentHandler` throws before it writes anything | `Undo Payment` does nothing, and the run ends at `Payment Fail` with `PaymentError`. No rows. |
| A `bookingId` that an earlier run used | `PaymentHandler`'s conditional write fails | `Duplicate Booking`, error `DuplicateBooking`. No row changes. |
| `"destination": "Mars"` | `FlightHandler` throws | `Undo Flight` does nothing, `Refund Payment` runs, and the run ends at `Saga Fail` with `SagaRollbackComplete` |
| `"destination": "Atlantis"` | `HotelHandler` throws | `Undo Hotel` does nothing, `Undo Flight` and `Refund Payment` run, and the run ends at `Saga Fail` with `SagaRollbackComplete` |

An amount of exactly `1000` is accepted.

## Known limitations

- **The relay can lose events.** The SAM template's stream mapping retries a failed batch 3 times and has no `OnFailure` destination. After the retries run out, those records are dropped.
- **A customer can get a confirmation and then a refund email.** If `Book Hotel` writes its records and its task then fails, for example on a timeout, the run rolls back after the `BOOKING_CONFIRMED` event is already written.
- **The relay can send an event twice.** A retried batch publishes again the records that already went out, so a customer can get a duplicate email.
- **Two runs with the same `bookingId` at the same moment can end at `Payment Fail`, not `Duplicate Booking`.** DynamoDB can cancel one of the two payment writes with a transaction conflict instead of a failed condition. That run refunds nothing, because its refund is limited to its own execution ID, and nothing is charged twice.
- **Missing input fields fail the run.** If the input has no `destination`, for example, Step Functions raises `States.Runtime`. A `Catch` cannot handle that error. The run fails at the first step that reads the field, without calling its Lambda function: `Assess Risk` reads `userId` and `amount`, and `Process Payment` reads the rest. Nothing is charged. A `userId` that is present but empty or null ends at `Fraud Rejected`.
- **The velocity rule is easy to get around.** It counts by `userId`, which the caller supplies, so a different `userId` starts a fresh count.
- **Manual tests that reuse one `userId` hit the velocity limit.** The 4th run within 10 minutes ends at `Fraud Rejected`.
- **The SAM template is unverified.** It has never been deployed. Four problems are known:
  - It points at `step-function.json`, which is gitignored, so the file is missing.
  - The ARNs in the `.example` file do not match the template's function names, which end in `-${Environment}`.
  - It sets `AWS_REGION`, which Lambda reserves. Deployment is expected to fail. This comes from the AWS documentation and was not tried.
  - It creates no API Gateway, so `travel-api` has nothing to call.
- **The template's DLQ alarm notifies no one.** `TravelNotificationDLQAlarm` has no `AlarmActions`.
- **The tests mock AWS.** No test calls a real AWS service. `SagaCompensationTest` runs the real state machine definition against the real handlers, but it uses a small interpreter in the test code. That interpreter matches `Retry` and `Catch` on `States.ALL` or an exact error name, and does not wait between retries.

## Repository layout

The tree below matches `git ls-files`, with the IDE files, the dotfiles, and `travel-api/.mvn/` left out.

```
.
├── .github/workflows/ci.yml          # Runs mvn -B verify for both Maven projects
├── LICENSE
├── README.md
├── booking.json                      # Sample state machine input
├── infrastructure/
│   ├── README.md                     # Deployment steps and DLQ redrive
│   ├── step-function.json.example    # State machine definition (Amazon States Language)
│   └── template.yaml                 # AWS SAM template, never deployed
├── travel-api/                       # Spring Boot 4 app that forwards bookings to API Gateway
│   ├── mvnw, mvnw.cmd, pom.xml
│   └── src/
│       ├── main/java/com/travel/api/
│       │   ├── TravelApiApplication.java
│       │   ├── config/CorsConfig.java
│       │   ├── controller/BookingController.java
│       │   ├── dto/BookingRequest.java
│       │   └── service/TravelService.java
│       ├── main/resources/application.properties.example
│       └── test/java/com/travel/api/TravelApiApplicationTests.java
└── travel-workers/                   # Java 21 Lambda handlers
    ├── pom.xml
    └── src/
        ├── main/java/com/travel/workers/
        │   ├── RiskHandler.java
        │   ├── RiskRejectedException.java  # Error for a rejected booking
        │   ├── PaymentHandler.java
        │   ├── DuplicateBookingException.java  # Error for a reused booking ID
        │   ├── FlightHandler.java
        │   ├── HotelHandler.java
        │   ├── OutboxHelper.java
        │   ├── OutboxRelayHandler.java
        │   └── NotificationConsumerHandler.java
        └── test/java/com/travel/workers/
            ├── CancelNothingBookedTest.java
            ├── CompensationNotificationTest.java
            ├── HandlerActionTest.java
            ├── NotificationConsumerHandlerTest.java
            ├── OutboxRelayHandlerTest.java
            ├── PaymentAmountTest.java
            ├── RiskHandlerTest.java
            ├── RiskTableMock.java          # In-memory Travel_RiskEvents for tests
            ├── SagaCompensationTest.java
            └── WorkersOutboxTest.java
```

## Build and test

You need Java 21 and Maven 3.9 or later. Run each project's tests from its own directory:

```bash
cd travel-workers
mvn -B verify
cd ../travel-api
mvn -B verify
```

CI runs the same two commands on every pull request and on every push to `main`. The worker tests check these things:

- `SagaCompensationTest` runs the state machine definition against the real handlers and an in-memory DynamoDB mock. It covers the success path, each failure trigger, and undo steps that fail once or keep failing. It also feeds each booking's events through the consumer and checks that the success path and both rollbacks send exactly one email. It checks that a reused `bookingId` stops at `Duplicate Booking` without changing the first booking, and that a repeated `Process Payment` in one execution charges once. It checks that an undo step that commits and is then retried writes its event once, so the customer gets one refund email. It checks that a payment that commits and then fails once is retried into one booking, that a payment whose every attempt fails is refunded once, and that a run that reused a booked ID does not refund that booking. It checks that an amount over 1000 and a 4th run by one user within 10 minutes end at `Fraud Rejected` before payment, that a risk check that keeps failing ends at `Risk Check Failed` with nothing charged, and that a risk check throttled once by DynamoDB is retried into one booking.
- `RiskHandlerTest` checks both risk rules, that a retried call counts its attempt once, the edges of the 10-minute window, start times with and without milliseconds, amounts sent as text, and that an empty `userId` writes nothing.
- `WorkersOutboxTest` checks that a payment, a refund, a flight booking, and a hotel booking each send one `TransactWriteItems` request with the business record and the event record. It also checks that `ttl` is 7 days after `createdAt`.
- `OutboxRelayHandlerTest` checks that the relay publishes `INSERT` records with the three message attributes, and skips `MODIFY` records.
- `NotificationConsumerHandlerTest` checks SNS envelope removal, HTML escaping, skipped messages with no email, events that are not emailed, and per-message failure reports.
- `PaymentAmountTest`, `HandlerActionTest`, `CompensationNotificationTest`, and `CancelNothingBookedTest` check decimal amounts, unknown actions, that only `Refund Payment` emails the customer during a rollback, and undo steps on bookings that were never written.

## Run travel-api

`travel-api` accepts `POST /api/book` and forwards the JSON body to the API Gateway URL in `aws.api.url`. It sends `aws.api.key` in the `x-api-key` header.

The deployment guide does not set up the API Gateway that `travel-api` calls. In the live deployment, that API Gateway was set up by hand, and its settings are not in this repository. For a test you can reproduce, start runs in the Step Functions console as [step 10 of the deployment guide](infrastructure/README.md#10-check-the-deployment) describes.

1. Copy `travel-api/src/main/resources/application.properties.example` to `application.properties` in the same directory. Git ignores that file.
2. Set the environment variables `AWS_API_URL` and `AWS_API_KEY`, or write the values into `application.properties`.
3. Start the app from the `travel-api` directory:
   ```bash
   ./mvnw spring-boot:run
   ```
   On Windows, run `mvnw.cmd spring-boot:run`.
4. Send a booking to port 8080:
   ```bash
   curl -X POST http://localhost:8080/api/book \
     -H "Content-Type: application/json" \
     -d '{"bookingId":"bk-001","userId":"user-101","userEmail":"you@example.com","destination":"Paris","amount":250}'
   ```

## Deploy

[`infrastructure/README.md`](infrastructure/README.md) has the steps for deploying the saga and the email pipeline by hand in the AWS console, checking the deployment, and moving messages out of the DLQ.

## License

[MIT](LICENSE)
