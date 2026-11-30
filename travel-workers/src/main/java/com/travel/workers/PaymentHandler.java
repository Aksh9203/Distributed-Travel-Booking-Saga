package com.travel.workers;

import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.RequestHandler;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.CancellationReason;
import software.amazon.awssdk.services.dynamodb.model.Put;
import software.amazon.awssdk.services.dynamodb.model.ReturnValuesOnConditionCheckFailure;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItem;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItemsRequest;
import software.amazon.awssdk.services.dynamodb.model.TransactionCanceledException;
import software.amazon.awssdk.services.dynamodb.model.Update;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

class PaymentResponse {
    public String bookingId;
    public String status;
    public String message;
    public String transactionId;
    public BigDecimal amount;

    public PaymentResponse(String bookingId, String status, String message, String transactionId, BigDecimal amount) {
        this.bookingId = bookingId;
        this.status = status;
        this.message = message;
        this.transactionId = transactionId;
        this.amount = amount;
    }
}

public class PaymentHandler implements RequestHandler<Map<String, Object>, PaymentResponse> {

    private final DynamoDbClient dynamoDb;
    private final String tableName = System.getenv().getOrDefault("PAYMENT_TABLE_NAME", "Travel_Payments");

    public PaymentHandler() {
        String regionStr = System.getenv().getOrDefault("AWS_REGION", "us-east-1");
        this.dynamoDb = DynamoDbClient.builder()
                .region(Region.of(regionStr))
                .httpClient(UrlConnectionHttpClient.create())
                .build();
    }

    public PaymentHandler(DynamoDbClient dynamoDb) {
        this.dynamoDb = dynamoDb;
    }

    @Override
    public PaymentResponse handleRequest(Map<String, Object> input, Context context) {
        String action = (String) input.getOrDefault("action", "PAY");

        if ("REFUND".equalsIgnoreCase(action)) {
            return paymentRefunded(input, context);
        }
        if ("PAY".equalsIgnoreCase(action)) {
            return paymentSuccessful(input, context);
        }
        throw new IllegalArgumentException("Unknown payment action: " + action);
    }

    private PaymentResponse paymentSuccessful(Map<String, Object> input, Context context) {
        String bookingId = (String) input.getOrDefault("bookingId", UUID.randomUUID().toString());
        String userId = (String) input.get("userId");
        String userEmail = (String) input.getOrDefault("userEmail", input.get("email"));
        // Any JSON number (travel-api sends a Double); toString keeps 100 as 100 and 100.5 exact.
        BigDecimal amount = new BigDecimal(input.getOrDefault("amount", 150).toString());

        context.getLogger().log("Payment processing for: " + userId + ", bookingId: " + bookingId);

        if (amount.compareTo(BigDecimal.valueOf(1000)) > 0) {
            throw new RuntimeException("Amount must not exceed 1000");
        }
        if (amount.signum() <= 0) {
            throw new RuntimeException("Amount must be greater than 0");
        }

        String transactionId = "TX-" + UUID.randomUUID().toString();
        context.getLogger().log("Payment processed successfully. Transaction ID: " + transactionId);

        String executionId = (String) input.get("executionId");
        try {
            savePaymentAndOutbox(bookingId, userId, userEmail, transactionId, amount, "PAYMENT PROCESSED", executionId);
        } catch (TransactionCanceledException e) {
            // the payment row is the booking's claim on its ID; item 0 is that row, conditioned on not existing yet
            CancellationReason claim = e.hasCancellationReasons() ? e.cancellationReasons().get(0) : null;
            if (claim == null || !"ConditionalCheckFailed".equals(claim.code())) throw e;
            Map<String, AttributeValue> existing = claim.item();
            if (executionId != null && existing != null && existing.containsKey("execution_id")
                    && executionId.equals(existing.get("execution_id").s())) {
                context.getLogger().log("Payment already recorded by this execution for bookingId: " + bookingId);
                return new PaymentResponse(bookingId, "SUCCESS", "PAYMENT PROCESSED",
                        existing.get("transaction_id").s(), new BigDecimal(existing.get("amount").n()));
            }
            throw new DuplicateBookingException(bookingId);
        }
        return new PaymentResponse(bookingId, "SUCCESS", "PAYMENT PROCESSED", transactionId, amount);
    }

    private PaymentResponse paymentRefunded(Map<String, Object> input, Context context) {
        String bookingId = (String) input.get("bookingId");
        String transactionId = (String) input.get("transactionId");
        String userEmail = (String) input.getOrDefault("userEmail", input.get("email"));
        // the amount only goes in the email; a bad amount was already declined by PAY, so it must not fail the undo
        BigDecimal amount = null;
        try {
            amount = new BigDecimal(String.valueOf(input.get("amount")));
        } catch (NumberFormatException e) {
            context.getLogger().log("Refund without a usable amount for Booking ID: " + bookingId);
        }

        context.getLogger().log("Compensating Transaction: Refunding Payment for Booking ID: " + bookingId);
        if (bookingId == null) {
            return new PaymentResponse(null, "SUCCESS", "Nothing to refund", null, null);
        }

        try {
            updateStatusToRefundedAndOutbox(bookingId, transactionId, amount, userEmail, (String) input.get("destination"),
                    (String) input.get("executionId"));
        } catch (TransactionCanceledException e) {
            // the update is item 0, conditioned on a processed payment: a retry after this refund committed finds it refunded
            if (!e.hasCancellationReasons() || !"ConditionalCheckFailed".equals(e.cancellationReasons().get(0).code())) throw e;
            context.getLogger().log("No payment to refund for Booking ID: " + bookingId);
            return new PaymentResponse(bookingId, "SUCCESS", "Nothing to refund", null, null);
        }
        return new PaymentResponse(bookingId, "SUCCESS", "PAYMENT REFUNDED", transactionId, amount);
    }

    private void savePaymentAndOutbox(String bookingId, String userId, String userEmail, String txId, BigDecimal amt, String status,
                                      String executionId) {
        Map<String, AttributeValue> paymentItem = new HashMap<>();
        paymentItem.put("booking_id", AttributeValue.builder().s(bookingId).build());

        if (userId != null) paymentItem.put("user_id", AttributeValue.builder().s(userId).build());
        if (userEmail != null) paymentItem.put("user_email", AttributeValue.builder().s(userEmail).build());
        if (txId != null) paymentItem.put("transaction_id", AttributeValue.builder().s(txId).build());
        paymentItem.put("amount", AttributeValue.builder().n(String.valueOf(amt)).build());
        paymentItem.put("status", AttributeValue.builder().s(status).build());
        if (executionId != null) paymentItem.put("execution_id", AttributeValue.builder().s(executionId).build());

        Put paymentPut = Put.builder()
                .tableName(tableName)
                .item(paymentItem)
                .conditionExpression("attribute_not_exists(booking_id)")
                .returnValuesOnConditionCheckFailure(ReturnValuesOnConditionCheckFailure.ALL_OLD)
                .build();

        Map<String, Object> outboxPayload = new HashMap<>();
        outboxPayload.put("bookingId", bookingId);
        outboxPayload.put("userId", userId);
        if (userEmail != null) outboxPayload.put("userEmail", userEmail);
        outboxPayload.put("transactionId", txId);
        outboxPayload.put("amount", amt);
        outboxPayload.put("status", status);
        outboxPayload.put("eventType", "PAYMENT_COMPLETED");

        TransactWriteItem outboxItem = OutboxHelper.buildOutboxTransactItem(
                bookingId,
                "PAYMENT_COMPLETED",
                outboxPayload
        );

        TransactWriteItemsRequest request = TransactWriteItemsRequest.builder()
                .transactItems(
                        TransactWriteItem.builder().put(paymentPut).build(),
                        outboxItem
                )
                .build();

        dynamoDb.transactWriteItems(request);
    }

    private void updateStatusToRefundedAndOutbox(String bookingId, String transactionId, BigDecimal amount, String userEmail,
                                                 String destination, String executionId) {
        Map<String, AttributeValue> key = new HashMap<>();
        key.put("booking_id", AttributeValue.builder().s(bookingId).build());

        String condition = "#s = :processed";
        Map<String, String> names = new HashMap<>(Map.of("#s", "status"));
        Map<String, AttributeValue> values = new HashMap<>(Map.of(":newStatus", AttributeValue.builder().s("REFUNDED").build(),
                ":processed", AttributeValue.builder().s("PAYMENT PROCESSED").build()));
        if (executionId != null) {
            // only the execution that wrote the payment may refund it, never a run that reused its bookingId
            condition += " AND #e = :me";
            names.put("#e", "execution_id");
            values.put(":me", AttributeValue.builder().s(executionId).build());
        }

        Update paymentUpdate = Update.builder()
                .tableName(tableName)
                .key(key)
                .updateExpression("SET #s = :newStatus")
                .conditionExpression(condition)
                .expressionAttributeNames(names)
                .expressionAttributeValues(values)
                .build();

        Map<String, Object> outboxPayload = new HashMap<>();
        outboxPayload.put("bookingId", bookingId);
        if (transactionId != null) outboxPayload.put("transactionId", transactionId);
        if (amount != null) outboxPayload.put("amount", amount);
        if (userEmail != null) outboxPayload.put("userEmail", userEmail);
        if (destination != null) outboxPayload.put("destination", destination);
        outboxPayload.put("status", "REFUNDED");
        outboxPayload.put("eventType", "PAYMENT_REFUNDED");

        TransactWriteItem outboxItem = OutboxHelper.buildOutboxTransactItem(
                bookingId,
                "PAYMENT_REFUNDED",
                outboxPayload
        );

        TransactWriteItemsRequest request = TransactWriteItemsRequest.builder()
                .transactItems(
                        TransactWriteItem.builder().update(paymentUpdate).build(),
                        outboxItem
                )
                .build();

        dynamoDb.transactWriteItems(request);
    }
}