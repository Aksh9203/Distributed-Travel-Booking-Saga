package com.travel.workers;

import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.RequestHandler;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.PutItemRequest;
import software.amazon.awssdk.services.dynamodb.model.QueryRequest;
import software.amazon.awssdk.services.dynamodb.model.Select;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

class RiskResponse {
    public String decision;
    public int attemptsInWindow;

    public RiskResponse(String decision, int attemptsInWindow) {
        this.decision = decision;
        this.attemptsInWindow = attemptsInWindow;
    }
}

/**
 * Assess Risk: rejects a booking over the amount limit, or a user's attempt beyond the limit in the window, before payment.
 * Each attempt is one row keyed by the run's start time and execution ID, so a retried call rewrites its own row.
 */
public class RiskHandler implements RequestHandler<Map<String, Object>, RiskResponse> {

    static final int MAX_ATTEMPTS = 3;
    static final Duration WINDOW = Duration.ofMinutes(10);
    static final BigDecimal AMOUNT_LIMIT = new BigDecimal(1000);
    static final Duration ROW_TTL = Duration.ofDays(1);

    private final DynamoDbClient dynamoDb;
    private final String tableName = System.getenv().getOrDefault("RISK_TABLE_NAME", "Travel_RiskEvents");

    public RiskHandler() {
        String regionStr = System.getenv().getOrDefault("AWS_REGION", "us-east-1");
        this.dynamoDb = DynamoDbClient.builder()
                .region(Region.of(regionStr))
                .httpClient(UrlConnectionHttpClient.create())
                .build();
    }

    public RiskHandler(DynamoDbClient dynamoDb) {
        this.dynamoDb = dynamoDb;
    }

    @Override
    public RiskResponse handleRequest(Map<String, Object> input, Context context) {
        Object rawUserId = input.get("userId");
        if (rawUserId == null) throw new RiskRejectedException("missing userId");
        if (!(rawUserId instanceof String userId)) throw new RiskRejectedException("invalid userId");
        if (userId.isBlank()) throw new RiskRejectedException("missing userId");

        // the run's own start time, not the Lambda clock, so a retry decides on the same window
        Instant start = Instant.parse((String) input.get("startTime"));
        long startMillis = start.toEpochMilli();
        String executionId = (String) input.get("executionId");
        Object amount = input.get("amount");

        dynamoDb.putItem(PutItemRequest.builder()
                .tableName(tableName)
                .item(Map.of(
                        "user_id", AttributeValue.builder().s(userId).build(),
                        // zero-padded so the text sorts in time order
                        "attempt_key", AttributeValue.builder().s(String.format("%013d#%s", startMillis, executionId)).build(),
                        "amount", AttributeValue.builder().s(String.valueOf(amount)).build(),
                        "expires_at", AttributeValue.builder().n(String.valueOf(start.plus(ROW_TTL).getEpochSecond())).build()))
                .build());

        int attempts = dynamoDb.query(QueryRequest.builder()
                .tableName(tableName)
                .keyConditionExpression("user_id = :u AND attempt_key >= :from")
                .expressionAttributeValues(Map.of(
                        ":u", AttributeValue.builder().s(userId).build(),
                        ":from", AttributeValue.builder().s(String.format("%013d", startMillis - WINDOW.toMillis())).build()))
                .select(Select.COUNT)
                .consistentRead(true)
                .build()).count();

        List<String> reasons = new ArrayList<>();
        try {
            if (new BigDecimal(String.valueOf(amount)).compareTo(AMOUNT_LIMIT) > 0) reasons.add("amount over 1000");
        } catch (NumberFormatException e) {
            // a missing or non-numeric amount is declined by Process Payment, so it keeps its PaymentError path
        }
        if (attempts > MAX_ATTEMPTS) reasons.add("more than 3 attempts in 10 minutes");

        context.getLogger().log("Risk check for " + userId + ": " + attempts + " attempts in window, reasons " + reasons);
        if (!reasons.isEmpty()) throw new RiskRejectedException(String.join("; ", reasons));
        return new RiskResponse("ALLOW", attempts);
    }
}
