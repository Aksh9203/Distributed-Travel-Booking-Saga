# Assess Risk: a pre-payment risk step

## Intent

This is a personal learning project, and it must cost $0. The goal of this step is to learn how payment systems screen a booking *before* money moves, and how to keep that check safe under retries.

The saga today starts at `Process Payment`. This adds a new first state, `Assess Risk`, that can stop a booking before anything is charged.

It also cleans up an old rule. `PaymentHandler` declines amounts over 1000. That cap was a test trick to fake a declined card, from when the project had a different goal. The owner decided 1000 is now a **risk signal**, so it moves out of payment and into Assess Risk.

## Goals

- A new `Assess Risk` Task runs first and stops a risky booking at a new `Fraud Rejected` Fail state, before payment.
- Two rules. Either one rejects:
  1. **Amount:** the amount is over 1000. Exactly 1000 passes.
  2. **Velocity:** this `userId` has more than 3 booking attempts in the last 10 minutes, counting the current one. So the 4th attempt within 10 minutes is rejected.
- Retries never count one booking twice.
- If Assess Risk itself cannot run (its retries run out), the booking stops at a new `Risk Check Failed` Fail state. Nothing is charged. This is **fail closed**, decided by the owner.
- `PaymentHandler` drops the 1000 cap and keeps "0 or below → decline".
- Everything stays inside AWS always-free limits.

## Non-goals

- Redis. That is step 6c, which swaps this DynamoDB log for a Redis sorted set.
- Card fingerprint. That comes with Stripe in 6a.
- Counting by IP address or email.
- Risk scores, a manual review queue, or configurable limits.
- Telling the customer about a rejection. No email is sent for `Fraud Rejected` or `Risk Check Failed`, since nothing was charged.
- An ops alert for `Risk Check Failed`. The existing EventBridge rule stays on `CompensationFailed` only.
- Changes to travel-api.

## Anti-goals

These would make the work a failure even if it technically runs:

- Anything that costs money: no ElastiCache, no VPC, no NAT, no Secrets Manager, no customer KMS key.
- A retried Assess Risk call that counts the same booking twice.
- Losing a live way to drive the payment-fail path. Amount `0` still reaches `Process Payment` and ends at `Payment Fail`.
- README claims that no test backs.

## Constraints

- Java 21, the AWS SDK v2 DynamoDB client, and the existing handler pattern: a `RequestHandler<Map<String, Object>, …>` with a no-arg constructor that builds the client, plus a constructor that takes a `DynamoDbClient` for tests.
- The live system is built by hand in the console, in us-east-1. The owner runs every AWS step and every live test. The repo ships `step-function.json.example` with `<AWS_ACCOUNT_ID>` placeholders.
- One jar, `travel-workers-1.0-SNAPSHOT.jar`, serves every Lambda.
- No new dependencies.
- README claim changes need the owner's approval when the PR is ready.

## Approaches considered

| Approach | Tradeoff |
|---|---|
| **A. Booking log (picked).** One row per attempt; the count is the user's rows from the last 10 minutes. | Exact over any 10 minutes. A retry writes the same row, so nothing counts twice. Maps 1:1 to a Redis sorted set in 6c. |
| B. Counter per fixed 10-minute block | One write. A burst across a block boundary gets up to twice the limit. |
| C. Token bucket | Hardest to make safe under retries. Too much machinery for one rule. |

The owner picked A.

For routing a rejection, the design follows the existing `DuplicateBookingException` pattern: the handler throws, and a `Catch` routes to a Fail state. The test interpreter only supports `IsPresent` Choice rules, so a Choice on a decision field would need interpreter work for no gain.

## Design

### State machine

```
Assess Risk ──ok──> Process Payment ──> (unchanged from here)
     │
     ├─ RiskRejectedException ──> Fraud Rejected     (Fail, Error "FraudRejected")
     └─ States.ALL ─────────────> Risk Check Failed  (Fail, Error "RiskCheckError")
```

- `StartAt` becomes `Assess Risk`.
- **Assess Risk Task**
  - Resource: `TravelRiskFunction`.
  - Parameters: `userId.$`, `amount.$`, `executionId.$: $$.Execution.Id`, `startTime.$: $$.Execution.StartTime`.
  - `ResultPath: $.riskResult`, so the booking input passes through to Process Payment unchanged.
- **Retry** (builder's call, after the review). Retry everything except a rejection. Two retriers, in this order:
  1. `com.travel.workers.RiskRejectedException` with `MaxAttempts: 0`.
  2. `States.ALL`: interval 1 s, backoff 2, 3 attempts.

  This is safe because the write is idempotent. It matters because a DynamoDB error, a throttle for example, reaches Step Functions under its Java class name, not a `Lambda.*` name. With fail closed, a short DynamoDB blip must not turn a good booking away.
- **Catch, in this order.**
  1. `com.travel.workers.RiskRejectedException` → `Fraud Rejected`, with `ResultPath: $.errorInfo`.
  2. `States.ALL` → `Risk Check Failed`, with `ResultPath: $.errorInfo`.
- **Fail states.**
  - `Fraud Rejected`: Error `FraudRejected`, Cause "The risk check rejected this booking. Nothing was charged or booked."
  - `Risk Check Failed`: Error `RiskCheckError`, Cause "The risk check could not run. Nothing was charged or booked."
- The ASL goes from 7 to 8 copies of `<AWS_ACCOUNT_ID>` and of `us-east-1`.

### `RiskHandler` (new, `com.travel.workers`)

**Input:** `userId`, `amount`, `executionId`, `startTime` (ISO 8601, from `$$.Execution.StartTime`).

**Steps:**

1. If `userId` is null or blank, throw `RiskRejectedException("missing userId")` and write nothing. travel-api sends `"userId": null` when the field is left out.

   A request with no `userId` key at all never reaches the handler: `"userId.$": "$.userId"` raises `States.Runtime`, which no Catch handles, so the run fails at Assess Risk. Nothing is charged. That matches how every other missing field behaves today, so the design accepts it and the README says so. Builder's call.
2. Parse `startTime` to an `Instant`. This is the run's own clock, not the Lambda's, so a retry makes the same decision on the same data.
3. **Record the attempt.** `PutItem` into `Travel_RiskEvents` with no condition. The same execution always writes the same key, so a retry overwrites its own row with identical values.
   - `user_id` (S): the partition key.
   - `attempt_key` (S): the sort key, `String.format("%013d#%s", startMillis, executionId)`. Zero-padded epoch millis sort correctly as text; `Instant.toString()` does not have a fixed width.
   - `amount` (S): the raw amount as text, for reading the log by hand.
   - `expires_at` (N): `startTime` plus 1 day, in epoch seconds. This is the TTL attribute.
4. **Count.** `Query` on `user_id = :u AND attempt_key >= :from`, where `:from` is `String.format("%013d", startMillis - 10 minutes)`. Use `Select.COUNT` and `ConsistentRead(true)`.
   - The count includes this attempt.
   - It can include attempts that started *after* this one, if this call is a retry. That's accepted: they're still attempts within 10 minutes.
   - Rejected attempts count too, which is how card-testing bursts get caught.
5. **Rules.** Collect the reasons that apply:
   - The amount parses as a number and is greater than 1000 → `"amount over 1000"`. If the amount is missing or not a number, skip this rule; `PaymentHandler` declines it next.
   - The count is greater than 3 → `"more than 3 attempts in 10 minutes"`.
6. If any reasons apply, throw `RiskRejectedException` with the reasons joined by `"; "`. That message appears as the `Cause` in `$.errorInfo`. Otherwise return `RiskResponse{decision: "ALLOW", attemptsInWindow: n}`.

**Limits** are `static final` constants in `RiskHandler`: `MAX_ATTEMPTS = 3`, `WINDOW = Duration.ofMinutes(10)`, `AMOUNT_LIMIT = 1000`.

**Exceptions.** `RiskRejectedException` is a new public class extending `RuntimeException`, like `DuplicateBookingException`. Any DynamoDB error is left to propagate. Step Functions sees it under its class name, retries it through `States.ALL`, and then ends at `Risk Check Failed`.

### `PaymentHandler`

- Remove the `amount > 1000` check.
- Keep `amount.signum() <= 0 → RuntimeException("Amount must be greater than 0")`.

### Table `Travel_RiskEvents` (the owner creates it by hand)

- Partition key `user_id` (String), sort key `attempt_key` (String).
- TTL enabled on `expires_at`.
- The guide recommends provisioned capacity of 1 read / 1 write unit, which stays inside always-free.
- Turn console auto scaling off, because it creates CloudWatch alarms.
- `template.yaml` uses the same provisioned 1/1 for this table.

### IAM

The `TravelRiskFunction` role needs:

- `dynamodb:PutItem` and `dynamodb:Query` on `Travel_RiskEvents`;
- the basic CloudWatch Logs permissions.

The state machine role needs `lambda:InvokeFunction` on `TravelRiskFunction`.

### Tests

**`RiskHandlerTest`** (new). Uses a mock `DynamoDbClient` that keeps rows in memory and answers `putItem` and `query` with the key condition above.

- Attempts 1 to 3 within 10 minutes are allowed; the 4th is rejected.
- A retry of the same execution doesn't change the count.
- An attempt older than 10 minutes isn't counted.
- An amount of 1000.5 is rejected and 1000 is allowed.
- A null or non-numeric amount isn't rejected by Assess Risk.
- A missing `userId` is rejected and writes nothing.
- `expires_at` is the start time plus 1 day.

**`SagaCompensationTest`**

- Register `TravelRiskFunction`.
- Teach the in-memory DynamoDB `putItem` and `query` for `Travel_RiskEvents`.
- Make the interpreter resolve `$$.Execution.StartTime`, with a settable clock per `run()`.
- Change `amountOver1000UndoesNothingAndFails` to end at `FAILED(FraudRejected)`, with no payment row and no outbox row.
- Add:
  - the 4th run by one user in 10 minutes ends at `FraudRejected`;
  - Assess Risk failing every attempt ends at `RiskCheckError` with no rows;
  - Assess Risk failing once with a DynamoDB exception, such as `ProvisionedThroughputExceededException`, is retried and the booking succeeds;
  - an amount of 0 still ends at `PaymentError`.
- Existing tests that run several bookings for one `userId` must stay under the limit, or use different `userId`s.
- `declinedPaymentLeavesBookingIdFree` uses amount 2000 to force a decline, so it switches to 0.
- Path assertions gain `Assess Risk` at the front.

**`PaymentAmountTest`**

- The over-1000 test becomes "payment no longer caps": 1000.5 is accepted.
- The 0 and negative tests stay.

### Docs (README wording goes to the owner before the PR is marked ready)

**README**

- The flow and Mermaid diagram start at Assess Risk.
- The failure-trigger table:
  - amount over 1000 → `Fraud Rejected`;
  - amount 0 or less → `Payment Fail`;
  - a new row for velocity.
- Known limitations:
  - `userId` is supplied by the caller, so the velocity rule is easy to get around until 6a adds a card fingerprint;
  - live tests that reuse one `userId` hit the limit after 3 runs in 10 minutes.

**infrastructure/README**

- How to create the table with TTL, the new Lambda and its role.
- 8 placeholder copies instead of 7.
- Step 10's live checks A–D each get their own `userId`, so test D doesn't hit the velocity limit.
- The line "Deploy the jar before you save a new state machine definition" is rewritten to match the deploy order below.
- The ops-alert test uses amount `0` instead of "above 1000".
- **Deploy order.** The new jar removes the cap from payment, so the new state machine must be live before payment gets the new jar:
  1. Create the table.
  2. Create `TravelRiskFunction` from the new jar.
  3. Save the new state machine definition.
  4. Upload the new jar to the other four Lambdas.

**Other files**

- `template.yaml`: the table, the function and its policy, kept consistent with the guide. It's still marked never deployed.
- `docs-private/CLAIMS.md`: the changed claims. It is excluded from git, so this edit happens in the main checkout, outside the PR.

### Cost

Each booking adds one Lambda call, one `PutItem`, one `Query` and two state transitions. All of that sits inside the free tiers at this project's traffic. TTL deletes are free.

### Live tests for the owner after deploy

Use a fresh `userId` for each test, except V.

| Test | Input | Expected |
|---|---|---|
| R1 | Amount 1500 | `Fraud Rejected`, no payment row, no email |
| R2 | Amount 1000 | `Booking Success` |
| V | One `userId`, 4 runs within 10 minutes | Runs 1–3 pass Assess Risk; run 4 ends at `Fraud Rejected` |
| E | Amount 0 | `Payment Fail` |

## Left to the builder

- Class layout inside `RiskHandler` and the exact log lines.
- How the test mock evaluates the query.
- The README sentences, before they go to the owner for approval.
