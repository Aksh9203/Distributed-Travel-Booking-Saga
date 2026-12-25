package com.travel.workers;

import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.LambdaLogger;
import com.amazonaws.services.lambda.runtime.events.SQSEvent;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.CancellationReason;
import software.amazon.awssdk.services.dynamodb.model.ReturnValuesOnConditionCheckFailure;
import software.amazon.awssdk.services.dynamodb.model.TransactionCanceledException;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItem;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItemsRequest;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItemsResponse;
import software.amazon.awssdk.services.ses.SesClient;
import software.amazon.awssdk.services.ses.model.SendEmailRequest;
import software.amazon.awssdk.services.ses.model.SendEmailResponse;

import java.io.File;
import java.lang.reflect.InvocationTargetException;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * Walks the real ASL (../infrastructure/step-function.json.example) against the real handlers and an
 * in-memory DynamoDB, injecting task failures per state, to check how the saga compensates.
 */
public class SagaCompensationTest {

    static final ObjectMapper M = new ObjectMapper();
    static final int PERMANENT = Integer.MAX_VALUE;

    JsonNode asl;
    Map<String, Map<String, Map<String, AttributeValue>>> db; // table -> booking_id -> item
    Map<String, Object> handlers;
    Context ctx;
    List<String> path;
    int executions;
    RiskTableMock riskTable;
    Instant clock = Instant.parse("2026-12-01T10:00:00Z"); // $$.Execution.StartTime of the next run()
    Duration runSpacing = Duration.ofMinutes(11); // past the risk window by default, so tests with several runs stay under the limit
    Set<String> paymentConflicts = new HashSet<>(); // bookingIds whose PAY transaction DynamoDB cancels with TransactionConflict

    @BeforeEach
    void setUp() throws Exception {
        asl = M.readTree(new File("../infrastructure/step-function.json.example"));
        db = new HashMap<>();
        path = new ArrayList<>();
        DynamoDbClient ddb = mock(DynamoDbClient.class);
        when(ddb.transactWriteItems(any(TransactWriteItemsRequest.class))).thenAnswer(inv -> {
            TransactWriteItemsRequest r = inv.getArgument(0);
            // as when another transaction holds the row: DynamoDB cancels with TransactionConflict and writes nothing
            if (r.transactItems().stream().anyMatch(t -> t.put() != null && "Travel_Payments".equals(t.put().tableName())
                    && paymentConflicts.contains(t.put().item().get("booking_id").s())))
                throw TransactionCanceledException.builder().message("Transaction cancelled").cancellationReasons(
                        CancellationReason.builder().code("TransactionConflict").build(),
                        CancellationReason.builder().code("None").build()).build();
            // the only conditions the handlers use; a failed check cancels the whole transaction, as in DynamoDB
            List<CancellationReason> reasons = r.transactItems().stream().map(t -> {
                if (t.update() != null && t.update().conditionExpression() != null
                        && !holds(t.update().conditionExpression(), db.getOrDefault(t.update().tableName(), Map.of()).get(t.update().key().get("booking_id").s()),
                                t.update().expressionAttributeNames(), t.update().expressionAttributeValues()))
                    return CancellationReason.builder().code("ConditionalCheckFailed").build();
                if (t.put() != null && "attribute_not_exists(booking_id)".equals(t.put().conditionExpression())) {
                    Map<String, AttributeValue> old = db.getOrDefault(t.put().tableName(), Map.of()).get(t.put().item().get("booking_id").s());
                    if (old != null) return CancellationReason.builder().code("ConditionalCheckFailed")
                            .item(t.put().returnValuesOnConditionCheckFailure() == ReturnValuesOnConditionCheckFailure.ALL_OLD ? old : null).build();
                }
                return CancellationReason.builder().code("None").build();
            }).collect(Collectors.toList());
            if (reasons.stream().anyMatch(c -> !c.code().equals("None")))
                throw TransactionCanceledException.builder().message("Transaction cancelled").cancellationReasons(reasons).build();
            for (TransactWriteItem t : r.transactItems()) {
                if (t.put() != null) {
                    Map<String, AttributeValue> item = t.put().item();
                    String key = item.containsKey("booking_id") ? item.get("booking_id").s() : item.get("eventId").s();
                    db.computeIfAbsent(t.put().tableName(), k -> new HashMap<>()).put(key, new HashMap<>(item));
                } else if (t.update() != null) { // handlers only use "SET #s = :newStatus" (UpdateItem upserts)
                    String key = t.update().key().get("booking_id").s();
                    db.computeIfAbsent(t.update().tableName(), k -> new HashMap<>())
                            .computeIfAbsent(key, k -> new HashMap<>(t.update().key()))
                            .put("status", t.update().expressionAttributeValues().get(":newStatus"));
                }
            }
            return TransactWriteItemsResponse.builder().build();
        });
        ctx = mock(Context.class);
        when(ctx.getLogger()).thenReturn(mock(LambdaLogger.class));
        riskTable = RiskTableMock.install(ddb);
        handlers = Map.of("TravelRiskFunction", new RiskHandler(ddb),
                "TravelPaymentFunction", new PaymentHandler(ddb),
                "TravelFlightFunction", new FlightHandler(ddb),
                "TravelHotelFunction", new HotelHandler(ddb));
    }

    /** Evaluates the update conditions the handlers use: clauses joined by AND, each attribute_exists(booking_id), "#n = :v" or "#n <> :v". */
    static boolean holds(String condition, Map<String, AttributeValue> item, Map<String, String> names, Map<String, AttributeValue> values) {
        for (String clause : condition.split(" AND ")) {
            String[] t = clause.split(" ");
            AttributeValue actual = item == null || t.length != 3 ? null : item.get(names.get(t[0]));
            boolean ok;
            if (clause.equals("attribute_exists(booking_id)")) ok = item != null;
            // as in DynamoDB, a comparison with a missing attribute is false, "<>" included
            else if (t.length == 3 && t[1].equals("=")) ok = actual != null && actual.equals(values.get(t[2]));
            else if (t.length == 3 && t[1].equals("<>")) ok = actual != null && !actual.equals(values.get(t[2]));
            else throw new IllegalArgumentException("mock cannot evaluate condition: " + clause);
            if (!ok) return false;
        }
        return true;
    }

    /** A Lambda invocation error, reported to Step Functions under its error name rather than a Java class name. */
    static class LambdaError extends RuntimeException {
        final String name;
        LambdaError(String name, String message) { super(message); this.name = name; }
    }

    static String errorName(Exception error) {
        return error instanceof LambdaError e ? e.name : error.getClass().getName();
    }

    static boolean matches(JsonNode errorEquals, Exception error) {
        for (JsonNode name : errorEquals) {
            if (name.asText().equals("States.ALL") || name.asText().equals(errorName(error))) return true;
        }
        return false;
    }

    /**
     * Minimal ASL interpreter for the subset this definition uses: Task (Parameters, ResultPath, Retry, Catch),
     * Choice (IsPresent), Fail, Succeed. failures[state] = how many attempts of that state throw Lambda.ServiceException
     * before the handler runs. Retry and Catch match States.ALL or the error name: a Java exception's class name, as Lambda
     * reports it, or a LambdaError's name. The first matching retrier retries up to its MaxAttempts (default 3), then Catch
     * runs. $$.Execution.Id is a new id per run(), and $$.Execution.StartTime is the clock, which each run() advances by runSpacing. shortcut: backoff is not slept, fine while no test measures time.
     * failAfterCommit[state] = how many attempts of that state run their handler (committing its writes) and then fail
     * with Sandbox.Timedout, like a function timeout after commit; failAfterCommit as a Set fails the first attempt only.
     * A missing ".$" path throws out of run(): States.Runtime fails the execution and no Catch can handle it.
     * Returns "SUCCEEDED", "FAILED(<Error>)" for a Fail state, or "FAILED(States.TaskFailed)" for an uncaught error.
     */
    String run(Map<String, Object> input, Map<String, Integer> failures) throws Exception {
        return run(input, failures, Map.of());
    }

    String run(Map<String, Object> input, Map<String, Integer> failures, Set<String> failAfterCommit) throws Exception {
        return run(input, failures, failAfterCommit.stream().collect(Collectors.toMap(s -> s, s -> 1)));
    }

    String run(Map<String, Object> input, Map<String, Integer> failures, Map<String, Integer> failAfterCommit) throws Exception {
        ObjectNode data = M.valueToTree(input);
        String executionId = "arn:aws:states:us-east-1:000000000000:execution:TravelBookingSaga:run-" + (++executions);
        String startTime = clock.toString();
        clock = clock.plus(runSpacing);
        Map<String, Integer> remaining = new HashMap<>(failures);
        Map<String, Integer> remainingAfterCommit = new HashMap<>(failAfterCommit);
        String cur = asl.get("StartAt").asText();
        while (true) {
            path.add(cur);
            JsonNode s = asl.get("States").get(cur);
            switch (s.get("Type").asText()) {
                case "Succeed": return "SUCCEEDED";
                case "Fail": return "FAILED(" + s.get("Error").asText() + ")";
                case "Choice": cur = choose(s, data); continue;
                case "Task": break;
                default: throw new IllegalStateException("unsupported state type in " + cur);
            }
            Map<String, Object> params = new HashMap<>();
            for (Iterator<Map.Entry<String, JsonNode>> it = s.get("Parameters").fields(); it.hasNext(); ) {
                Map.Entry<String, JsonNode> e = it.next();
                if (e.getKey().endsWith(".$") && e.getValue().asText().equals("$$.Execution.Id")) {
                    params.put(e.getKey().substring(0, e.getKey().length() - 2), executionId);
                } else if (e.getKey().endsWith(".$") && e.getValue().asText().equals("$$.Execution.StartTime")) {
                    params.put(e.getKey().substring(0, e.getKey().length() - 2), startTime);
                } else if (e.getKey().endsWith(".$")) {
                    JsonNode v = at(data, e.getValue().asText());
                    if (v.isMissingNode()) throw new IllegalStateException("States.Runtime: " + e.getValue() + " in " + cur);
                    params.put(e.getKey().substring(0, e.getKey().length() - 2), M.treeToValue(v, Object.class));
                } else params.put(e.getKey(), e.getValue().asText());
            }
            Object handler = handlers.get(s.get("Resource").asText().replaceAll(".*:function:", ""));
            int[] retriesUsed = new int[s.path("Retry").size()];
            Exception error;
            while (true) {
                try {
                    if (remaining.merge(cur, -1, Integer::sum) >= 0)
                        throw new LambdaError("Lambda.ServiceException", "injected transient error in " + cur);
                    Object out = handler.getClass().getMethod("handleRequest", Map.class, Context.class).invoke(handler, params, ctx);
                    if (remainingAfterCommit.merge(cur, -1, Integer::sum) >= 0)
                        throw new LambdaError("Sandbox.Timedout", "injected failure after commit in " + cur);
                    data.set(field(s.get("ResultPath")), M.valueToTree(out));
                    error = null;
                    break;
                } catch (InvocationTargetException ex) {
                    error = (Exception) ex.getCause();
                } catch (Exception ex) {
                    error = ex;
                }
                int r = 0;
                while (r < retriesUsed.length && !matches(s.get("Retry").get(r).get("ErrorEquals"), error)) r++;
                if (r == retriesUsed.length || retriesUsed[r] >= s.get("Retry").get(r).path("MaxAttempts").asInt(3)) break;
                retriesUsed[r]++;
            }
            if (error == null) {
                cur = s.get("Next").asText();
            } else {
                JsonNode c = matchingCatch(s, error);
                if (c == null) return "FAILED(States.TaskFailed)";
                data.put(field(c.get("ResultPath")), String.valueOf(error));
                cur = c.get("Next").asText();
            }
        }
    }

    static JsonNode matchingCatch(JsonNode state, Exception error) {
        for (JsonNode c : state.path("Catch")) {
            if (matches(c.get("ErrorEquals"), error)) return c;
        }
        return null;
    }

    String choose(JsonNode s, JsonNode data) {
        for (JsonNode rule : s.get("Choices")) {
            if (!rule.has("IsPresent")) throw new IllegalStateException("unsupported Choice rule " + rule);
            if (!at(data, rule.get("Variable").asText()).isMissingNode() == rule.get("IsPresent").asBoolean())
                return rule.get("Next").asText();
        }
        return s.get("Default").asText();
    }

    static JsonNode at(JsonNode data, String jsonPath) {
        return data.at(jsonPath.substring(1).replace('.', '/'));
    }

    static String field(JsonNode resultPath) {
        return resultPath.asText().substring(2); // "$.x" -> "x"
    }

    Map<String, Object> input(String bookingId, String destination, int amount) {
        return new HashMap<>(Map.of("userId", "u1", "userEmail", "u1@example.com",
                "bookingId", bookingId, "destination", destination, "amount", amount));
    }

    String status(String table, String bookingId) {
        Map<String, AttributeValue> item = db.getOrDefault(table, Map.of()).get(bookingId);
        return item == null ? "<none>" : item.get("status").s();
    }

    List<String> outboxEvents(String bookingId) {
        return db.getOrDefault(OutboxHelper.OUTBOX_TABLE_NAME, Map.of()).values().stream()
                .filter(e -> e.get("bookingId").s().equals(bookingId)).map(e -> e.get("eventType").s())
                .sorted().collect(Collectors.toList());
    }

    /** Feeds every outbox event of a booking through the real consumer, as SNS would deliver it, and returns the emails sent. */
    List<SendEmailRequest> emailsFor(String bookingId) throws Exception {
        SesClient ses = mock(SesClient.class);
        when(ses.sendEmail(any(SendEmailRequest.class))).thenReturn(SendEmailResponse.builder().messageId("m").build());
        List<SQSEvent.SQSMessage> messages = new ArrayList<>();
        for (Map<String, AttributeValue> e : db.getOrDefault(OutboxHelper.OUTBOX_TABLE_NAME, Map.of()).values()) {
            if (!e.get("bookingId").s().equals(bookingId)) continue;
            SQSEvent.SQSMessage m = new SQSEvent.SQSMessage();
            m.setMessageId(e.get("eventId").s());
            m.setBody(M.writeValueAsString(Map.of("Type", "Notification", "Message", e.get("payload").s())));
            messages.add(m);
        }
        SQSEvent event = new SQSEvent();
        event.setRecords(messages);
        assertTrue(new NotificationConsumerHandler(ses, "noreply@example.com").handleRequest(event, ctx).getBatchItemFailures().isEmpty());
        ArgumentCaptor<SendEmailRequest> sent = ArgumentCaptor.forClass(SendEmailRequest.class);
        verify(ses, atLeast(0)).sendEmail(sent.capture());
        return sent.getAllValues();
    }

    static String html(SendEmailRequest email) {
        return email.message().body().html().data();
    }

    /** States the execution ran work in or ended at; Choice states route only, so they are left out. */
    List<String> taskAndTerminalStates() {
        return path.stream().filter(n -> !asl.get("States").get(n).get("Type").asText().equals("Choice"))
                .collect(Collectors.toList());
    }

    String outcome(String result, String id) {
        String o = result + " path=" + path + " payment=" + status("Travel_Payments", id)
                + " flight=" + status("Travel_Flights", id) + " hotel=" + status("Travel_Hotels", id) + " outbox=" + outboxEvents(id);
        System.out.println("OUTCOME " + id + " " + o);
        return o;
    }

    @Test
    void transientUndoFlightFailureIsRetriedAndRollbackCompletes() throws Exception {
        String r = run(input("b1", "Atlantis", 200), Map.of("Undo Flight", 1));
        String why = outcome(r, "b1");
        assertEquals("FAILED(SagaRollbackComplete)", r, why);
        assertEquals("CANCELLED", status("Travel_Flights", "b1"), why);
        assertEquals("REFUNDED", status("Travel_Payments", "b1"), why);
    }

    @Test
    void permanentUndoFlightFailureStillRefundsAndEndsCompensationFailed() throws Exception {
        String r = run(input("b2", "Atlantis", 200), Map.of("Undo Flight", PERMANENT));
        String why = outcome(r, "b2");
        assertEquals("REFUNDED", status("Travel_Payments", "b2"), why);
        assertEquals("FAILED(CompensationFailed)", r, why);
    }

    @Test
    void permanentRefundFailureEndsCompensationFailed() throws Exception {
        String r = run(input("b3", "Mars", 200), Map.of("Refund Payment", PERMANENT));
        assertEquals("FAILED(CompensationFailed)", r, outcome(r, "b3"));
    }

    @Test
    void successSendsOneEmailWithPaymentFlightAndHotel() throws Exception {
        String r = run(input("e1", "Paris", 250), Map.of());
        String why = outcome(r, "e1");
        List<SendEmailRequest> emails = emailsFor("e1");
        assertEquals(1, emails.size(), why);
        String body = html(emails.get(0));
        Map<String, AttributeValue> payment = db.get("Travel_Payments").get("e1");
        Map<String, AttributeValue> flight = db.get("Travel_Flights").get("e1");
        Map<String, AttributeValue> hotel = db.get("Travel_Hotels").get("e1");
        assertTrue(emails.get(0).message().subject().data().contains("BOOKING_CONFIRMED"), why);
        for (String expected : List.of("Paris", "250", payment.get("transaction_id").s(),
                flight.get("flight_number").s(), hotel.get("hotel_number").s())) {
            assertTrue(body.contains(expected), "email body lacks " + expected + ": " + body);
        }
    }

    @Test
    void hotelFailureSendsOneRefundEmail() throws Exception {
        String r = run(input("e2", "Atlantis", 250), Map.of());
        List<SendEmailRequest> emails = emailsFor("e2");
        assertEquals(1, emails.size(), outcome(r, "e2"));
        assertTrue(emails.get(0).message().subject().data().contains("PAYMENT_REFUNDED"));
        assertTrue(html(emails.get(0)).contains("Atlantis"));
        assertTrue(html(emails.get(0)).contains("250"));
    }

    @Test
    void flightFailureSendsOneRefundEmail() throws Exception {
        String r = run(input("e3", "Mars", 250), Map.of());
        List<SendEmailRequest> emails = emailsFor("e3");
        assertEquals(1, emails.size(), outcome(r, "e3"));
        assertTrue(emails.get(0).message().subject().data().contains("PAYMENT_REFUNDED"));
        assertTrue(html(emails.get(0)).contains("Mars"));
    }

    @Test
    void reusedBookingIdStopsBeforeTouchingTheFirstBooking() throws Exception {
        assertEquals("SUCCEEDED", run(input("d1", "Paris", 200), Map.of()));
        Map<String, AttributeValue> firstPayment = new HashMap<>(db.get("Travel_Payments").get("d1"));
        List<String> firstEvents = outboxEvents("d1");
        path.clear();

        String r = run(input("d1", "Atlantis", 300), Map.of()); // would roll back and refund if it got past payment
        String why = outcome(r, "d1");
        assertEquals("FAILED(DuplicateBooking)", r, why);
        assertEquals(List.of("Assess Risk", "Process Payment", "Duplicate Booking"), taskAndTerminalStates(), why);
        assertEquals(firstPayment, db.get("Travel_Payments").get("d1"), why);
        assertEquals("CONFIRMED", status("Travel_Flights", "d1"), why);
        assertEquals("CONFIRMED", status("Travel_Hotels", "d1"), why);
        assertEquals(firstEvents, outboxEvents("d1"), why);
    }

    @Test
    void bookingIdOfARolledBackBookingStaysTaken() throws Exception {
        assertEquals("FAILED(SagaRollbackComplete)", run(input("d2", "Mars", 200), Map.of()));
        path.clear();
        String r = run(input("d2", "Paris", 200), Map.of());
        String why = outcome(r, "d2");
        assertEquals("FAILED(DuplicateBooking)", r, why);
        assertEquals("REFUNDED", status("Travel_Payments", "d2"), why);
    }

    @Test
    void declinedPaymentLeavesBookingIdFree() throws Exception {
        assertEquals("FAILED(PaymentError)", run(input("d3", "Paris", 0), Map.of()));
        path.clear();
        String r = run(input("d3", "Paris", 200), Map.of());
        assertEquals("SUCCEEDED", r, outcome(r, "d3"));
    }

    @Test
    void paymentStepRunTwiceInOneExecutionChargesOnce() {
        PaymentHandler payment = (PaymentHandler) handlers.get("TravelPaymentFunction");
        Map<String, Object> pay = input("d4", "Paris", 200);
        pay.put("action", "PAY");
        pay.put("executionId", "arn:aws:states:us-east-1:000000000000:execution:TravelBookingSaga:same");

        PaymentResponse first = payment.handleRequest(pay, ctx);
        PaymentResponse second = payment.handleRequest(pay, ctx);

        assertEquals(first.transactionId, second.transactionId);
        assertEquals(0, first.amount.compareTo(second.amount));
        assertEquals(List.of("PAYMENT_COMPLETED"), outboxEvents("d4"));
    }

    @Test
    void happyPathUnchanged() throws Exception {
        String r = run(input("b4", "Paris", 200), Map.of());
        String why = outcome(r, "b4");
        assertEquals("SUCCEEDED", r, why);
        assertEquals(List.of("Assess Risk", "Process Payment", "Book Flight", "Book Hotel", "Booking Success"), taskAndTerminalStates(), why);
        assertEquals("PAYMENT PROCESSED", status("Travel_Payments", "b4"), why);
        assertEquals("CONFIRMED", status("Travel_Flights", "b4"), why);
        assertEquals("CONFIRMED", status("Travel_Hotels", "b4"), why);
    }

    @Test
    void missingOrNonNumericAmountIsADeclineNotACompensationFailure() throws Exception {
        // travel-api sends "amount": null when the request has none
        for (Object bad : java.util.Arrays.asList(null, "abc")) {
            Map<String, Object> in = input("bad-" + bad, "Paris", 1);
            in.put("amount", bad);
            String r = run(in, Map.of());
            String why = outcome(r, "bad-" + bad);
            assertEquals("FAILED(PaymentError)", r, why);
            assertEquals("<none>", status("Travel_Payments", "bad-" + bad), why);
            assertEquals(0, emailsFor("bad-" + bad).size(), why);
        }
    }

    @Test
    void amountOver1000IsFraudRejectedBeforePayment() throws Exception {
        String r = run(input("b5", "Paris", 2000), Map.of());
        String why = outcome(r, "b5");
        assertEquals("FAILED(FraudRejected)", r, why);
        assertEquals(List.of("Assess Risk", "Fraud Rejected"), taskAndTerminalStates(), why);
        assertEquals("<none>", status("Travel_Payments", "b5"), why);
        assertEquals("<none>", status("Travel_Flights", "b5"), why);
        assertEquals("<none>", status("Travel_Hotels", "b5"), why);
        assertEquals(List.of(), outboxEvents("b5"), why);
        assertEquals(0, emailsFor("b5").size(), why);
    }

    @Test
    void amountOf1000Books() throws Exception {
        String r = run(input("r2", "Paris", 1000), Map.of());
        assertEquals("SUCCEEDED", r, outcome(r, "r2"));
    }

    @Test
    void fourthRunByOneUserInTenMinutesIsFraudRejected() throws Exception {
        runSpacing = Duration.ofMinutes(1);
        for (String id : List.of("v1", "v2", "v3")) {
            String r = run(input(id, "Paris", 200), Map.of());
            assertEquals("SUCCEEDED", r, outcome(r, id));
        }
        String r = run(input("v4", "Paris", 200), Map.of());
        String why = outcome(r, "v4");
        assertEquals("FAILED(FraudRejected)", r, why);
        assertEquals("<none>", status("Travel_Payments", "v4"), why);
    }

    @Test
    void riskCheckFailingEveryAttemptEndsRiskCheckError() throws Exception {
        String r = run(input("r3", "Paris", 200), Map.of("Assess Risk", PERMANENT));
        String why = outcome(r, "r3");
        assertEquals("FAILED(RiskCheckError)", r, why);
        assertEquals(List.of("Assess Risk", "Risk Check Failed"), taskAndTerminalStates(), why);
        assertEquals("<none>", status("Travel_Payments", "r3"), why);
        assertTrue(riskTable.rows.isEmpty(), why);
    }

    @Test
    void riskTableThrottledOnceIsRetriedAndBooks() throws Exception {
        riskTable.failPuts = 1;
        String r = run(input("r4", "Paris", 200), Map.of());
        String why = outcome(r, "r4");
        assertEquals("SUCCEEDED", r, why);
        assertEquals(List.of("Assess Risk", "Process Payment"), taskAndTerminalStates().subList(0, 2), why);
        assertEquals(1, riskTable.rows.size(), why);
    }

    @Test
    void emptyUserIdIsFraudRejected() throws Exception {
        Map<String, Object> in = input("r5", "Paris", 200);
        in.put("userId", "");
        String r = run(in, Map.of());
        String why = outcome(r, "r5");
        assertEquals("FAILED(FraudRejected)", r, why);
        assertEquals("<none>", status("Travel_Payments", "r5"), why);
    }

    @Test
    void numericUserIdIsFraudRejected() throws Exception {
        Map<String, Object> in = input("r7", "Paris", 200);
        in.put("userId", 101);
        String r = run(in, Map.of());
        String why = outcome(r, "r7");
        assertEquals("FAILED(FraudRejected)", r, why);
        assertEquals(List.of("Assess Risk", "Fraud Rejected"), taskAndTerminalStates(), why);
        assertEquals("<none>", status("Travel_Payments", "r7"), why);
        assertEquals(0, riskTable.putCalls, why);
    }

    @Test
    void fraudRejectionIsNotRetried() throws Exception {
        String r = run(input("r8", "Paris", 2000), Map.of());
        String why = outcome(r, "r8");
        assertEquals("FAILED(FraudRejected)", r, why);
        assertEquals(1, riskTable.putCalls, why);
    }

    @Test
    void zeroAmountStillEndsAtPaymentFail() throws Exception {
        String r = run(input("r6", "Paris", 0), Map.of());
        String why = outcome(r, "r6");
        assertEquals("FAILED(PaymentError)", r, why);
        assertEquals(List.of("Assess Risk", "Process Payment", "Undo Payment", "Payment Fail"), taskAndTerminalStates(), why);
    }

    @Test
    void paymentCommittedThenTaskFailsOnceIsRetriedAndBooks() throws Exception {
        String r = run(input("p1", "Paris", 200), Map.of(), Map.of("Process Payment", 1));
        String why = outcome(r, "p1");
        assertEquals("SUCCEEDED", r, why);
        assertEquals(1, db.get("Travel_Payments").size(), why);
        assertEquals(1, Collections.frequency(outboxEvents("p1"), "PAYMENT_COMPLETED"), why);
        List<SendEmailRequest> emails = emailsFor("p1");
        assertEquals(1, emails.size(), why);
        assertTrue(emails.get(0).message().subject().data().contains("BOOKING_CONFIRMED"), why);
        assertTrue(html(emails.get(0)).contains(db.get("Travel_Payments").get("p1").get("transaction_id").s()), why);
    }

    @Test
    void paymentCommittedThenEveryAttemptFailsIsRefunded() throws Exception {
        String r = run(input("p2", "Paris", 200), Map.of(), Map.of("Process Payment", PERMANENT));
        String why = outcome(r, "p2");
        assertEquals("FAILED(PaymentError)", r, why);
        assertEquals(List.of("Assess Risk", "Process Payment", "Undo Payment", "Payment Fail"), taskAndTerminalStates(), why);
        assertEquals("REFUNDED", status("Travel_Payments", "p2"), why);
        assertEquals(List.of("PAYMENT_COMPLETED", "PAYMENT_REFUNDED"), outboxEvents("p2"), why);
        List<SendEmailRequest> emails = emailsFor("p2");
        assertEquals(1, emails.size(), why);
        assertTrue(emails.get(0).message().subject().data().contains("PAYMENT_REFUNDED"), why);
        assertTrue(html(emails.get(0)).contains("Paris") && html(emails.get(0)).contains("200"), html(emails.get(0)));
        assertFalse(html(emails.get(0)).contains("null"), html(emails.get(0)));
    }

    @Test
    void reusedBookingIdWhosePaymentFailsOtherwiseLeavesTheFirstBooking() throws Exception {
        assertEquals("SUCCEEDED", run(input("p3", "Paris", 200), Map.of()));
        Map<String, AttributeValue> firstPayment = new HashMap<>(db.get("Travel_Payments").get("p3"));
        List<String> firstEvents = outboxEvents("p3");
        path.clear();
        paymentConflicts.add("p3");

        String r = run(input("p3", "Atlantis", 300), Map.of());
        String why = outcome(r, "p3");
        assertEquals("FAILED(PaymentError)", r, why);
        assertEquals(List.of("Assess Risk", "Process Payment", "Undo Payment", "Payment Fail"), taskAndTerminalStates(), why);
        assertEquals(firstPayment, db.get("Travel_Payments").get("p3"), why);
        assertEquals(firstEvents, outboxEvents("p3"), why);
    }

    @Test
    void undoPaymentFailureEndsCompensationFailed() throws Exception {
        String r = run(input("p4", "Paris", 200), Map.of("Undo Payment", PERMANENT), Map.of("Process Payment", PERMANENT));
        String why = outcome(r, "p4");
        assertEquals("FAILED(CompensationFailed)", r, why);
        assertEquals("PAYMENT PROCESSED", status("Travel_Payments", "p4"), why);
    }

    @Test
    void marsRollbackUnchanged() throws Exception {
        String r = run(input("b6", "Mars", 200), Map.of());
        String why = outcome(r, "b6");
        assertEquals("FAILED(SagaRollbackComplete)", r, why);
        assertEquals(List.of("Assess Risk", "Process Payment", "Book Flight", "Undo Flight", "Refund Payment", "Saga Fail"),
                taskAndTerminalStates(), why);
        assertEquals("REFUNDED", status("Travel_Payments", "b6"), why);
        assertEquals("<none>", status("Travel_Flights", "b6"), why); // undoing a flight that was never booked writes nothing
        assertFalse(outboxEvents("b6").contains("FLIGHT_CANCELLED"), why);
    }

    @Test
    void atlantisRollbackUnchanged() throws Exception {
        String r = run(input("b7", "Atlantis", 200), Map.of());
        String why = outcome(r, "b7");
        assertEquals("FAILED(SagaRollbackComplete)", r, why);
        assertEquals(List.of("Assess Risk", "Process Payment", "Book Flight", "Book Hotel", "Undo Hotel", "Undo Flight", "Refund Payment",
                "Saga Fail"), taskAndTerminalStates(), why);
        assertEquals("REFUNDED", status("Travel_Payments", "b7"), why);
        assertEquals("CANCELLED", status("Travel_Flights", "b7"), why);
        assertEquals("<none>", status("Travel_Hotels", "b7"), why);
        assertFalse(outboxEvents("b7").contains("HOTEL_CANCELLED"), why);
    }

    @Test
    void flightCommittedThenTaskFailsIsCancelled() throws Exception {
        String r = run(input("b8", "Paris", 200), Map.of(), Set.of("Book Flight"));
        String why = outcome(r, "b8");
        assertEquals("FAILED(SagaRollbackComplete)", r, why);
        assertEquals("CANCELLED", status("Travel_Flights", "b8"), why);
        assertEquals("REFUNDED", status("Travel_Payments", "b8"), why);
    }

    @Test
    void hotelCommittedThenTaskFailsIsCancelled() throws Exception {
        String r = run(input("b9", "Paris", 200), Map.of(), Set.of("Book Hotel"));
        String why = outcome(r, "b9");
        assertEquals("FAILED(SagaRollbackComplete)", r, why);
        assertEquals("CANCELLED", status("Travel_Hotels", "b9"), why);
        assertEquals("CANCELLED", status("Travel_Flights", "b9"), why);
        assertEquals("REFUNDED", status("Travel_Payments", "b9"), why);
    }

    @Test
    void permanentUndoHotelFailureStillUndoesFlightRefundsAndEndsCompensationFailed() throws Exception {
        String r = run(input("b10", "Paris", 200), Map.of("Undo Hotel", PERMANENT), Set.of("Book Hotel"));
        String why = outcome(r, "b10");
        assertEquals("FAILED(CompensationFailed)", r, why);
        assertEquals("CONFIRMED", status("Travel_Hotels", "b10"), why);
        assertEquals("CANCELLED", status("Travel_Flights", "b10"), why);
        assertEquals("REFUNDED", status("Travel_Payments", "b10"), why);
    }

    @Test
    void refundCommittedThenRetriedSendsOneRefundEmail() throws Exception {
        String r = run(input("u1", "Mars", 250), Map.of(), Set.of("Refund Payment"));
        String why = outcome(r, "u1");
        assertEquals("FAILED(SagaRollbackComplete)", r, why);
        assertEquals("REFUNDED", status("Travel_Payments", "u1"), why);
        assertEquals(1, emailsFor("u1").size(), why);
        assertEquals(List.of("PAYMENT_COMPLETED", "PAYMENT_REFUNDED"), outboxEvents("u1"), why);
    }

    @Test
    void flightCancelCommittedThenRetriedWritesOneCancelEvent() throws Exception {
        String r = run(input("u2", "Atlantis", 200), Map.of(), Set.of("Undo Flight"));
        String why = outcome(r, "u2");
        assertEquals("FAILED(SagaRollbackComplete)", r, why);
        assertEquals("CANCELLED", status("Travel_Flights", "u2"), why);
        assertEquals(1, Collections.frequency(outboxEvents("u2"), "FLIGHT_CANCELLED"), why);
    }

    @Test
    void hotelCancelCommittedThenRetriedWritesOneCancelEvent() throws Exception {
        String r = run(input("u3", "Paris", 200), Map.of(), Set.of("Book Hotel", "Undo Hotel"));
        String why = outcome(r, "u3");
        assertEquals("FAILED(SagaRollbackComplete)", r, why);
        assertEquals("CANCELLED", status("Travel_Hotels", "u3"), why);
        assertEquals(1, Collections.frequency(outboxEvents("u3"), "HOTEL_CANCELLED"), why);
    }
}
