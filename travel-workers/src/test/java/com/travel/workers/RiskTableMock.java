package com.travel.workers;

import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.ProvisionedThroughputExceededException;
import software.amazon.awssdk.services.dynamodb.model.PutItemRequest;
import software.amazon.awssdk.services.dynamodb.model.PutItemResponse;
import software.amazon.awssdk.services.dynamodb.model.QueryRequest;
import software.amazon.awssdk.services.dynamodb.model.QueryResponse;
import software.amazon.awssdk.services.dynamodb.model.Select;

import java.util.HashMap;
import java.util.Map;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/** In-memory Travel_RiskEvents on a mocked client. query answers only the one request shape RiskHandler is meant to send. */
class RiskTableMock {
    /** Keyed by user_id + "|" + attempt_key. */
    public final Map<String, Map<String, AttributeValue>> rows = new HashMap<>();
    /** How many of the next putItem calls throw a throttle, as DynamoDB does under load. */
    public int failPuts;
    /** How many of the next query calls throw a throttle. */
    public int failQueries;
    /** Total putItem calls received, including retries of the same key. */
    public int putCalls;

    static RiskTableMock install(DynamoDbClient client) {
        RiskTableMock t = new RiskTableMock();
        when(client.putItem(any(PutItemRequest.class))).thenAnswer(inv -> {
            t.putCalls++;
            if (t.failPuts-- > 0) throw throttle();
            Map<String, AttributeValue> item = inv.<PutItemRequest>getArgument(0).item();
            t.rows.put(item.get("user_id").s() + "|" + item.get("attempt_key").s(), new HashMap<>(item));
            return PutItemResponse.builder().build();
        });
        when(client.query(any(QueryRequest.class))).thenAnswer(inv -> {
            if (t.failQueries-- > 0) throw throttle();
            QueryRequest q = inv.getArgument(0);
            if (!"user_id = :u AND attempt_key >= :from".equals(q.keyConditionExpression())
                    || q.select() != Select.COUNT || !Boolean.TRUE.equals(q.consistentRead()))
                throw new IllegalArgumentException("unexpected risk query " + q);
            String user = q.expressionAttributeValues().get(":u").s();
            String from = q.expressionAttributeValues().get(":from").s();
            int n = (int) t.rows.values().stream()
                    .filter(r -> r.get("user_id").s().equals(user) && r.get("attempt_key").s().compareTo(from) >= 0).count();
            return QueryResponse.builder().count(n).build();
        });
        return t;
    }

    static ProvisionedThroughputExceededException throttle() {
        return ProvisionedThroughputExceededException.builder().message("injected throttle").build();
    }
}
