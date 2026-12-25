package com.travel.workers;

import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.LambdaLogger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.ProvisionedThroughputExceededException;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RiskHandlerTest {

    static final String T0 = "2026-12-01T10:00:00.000Z";

    private RiskTableMock table;
    private RiskHandler handler;
    private Context context;

    @BeforeEach
    void setUp() {
        fresh();
        context = mock(Context.class);
        when(context.getLogger()).thenReturn(mock(LambdaLogger.class));
    }

    private void fresh() {
        DynamoDbClient ddb = mock(DynamoDbClient.class);
        table = RiskTableMock.install(ddb);
        handler = new RiskHandler(ddb);
    }

    static String at(Duration offset) {
        return Instant.parse(T0).plus(offset).toString();
    }

    private RiskResponse call(Object userId, Object amount, String executionId, String startTime) {
        Map<String, Object> in = new HashMap<>();
        in.put("userId", userId);
        in.put("amount", amount);
        in.put("executionId", executionId);
        in.put("startTime", startTime);
        return handler.handleRequest(in, context);
    }

    private String rejection(Object userId, Object amount, String executionId, String startTime) {
        return assertThrows(RiskRejectedException.class, () -> call(userId, amount, executionId, startTime)).getMessage();
    }

    @Test
    void firstThreeAttemptsAllowedFourthRejected() {
        for (int i = 1; i <= 3; i++) {
            RiskResponse r = call("u1", 200, "e" + i, at(Duration.ofMinutes(i - 1)));
            assertEquals("ALLOW", r.decision);
            assertEquals(i, r.attemptsInWindow);
        }
        assertEquals("more than 3 attempts in 10 minutes", rejection("u1", 200, "e4", at(Duration.ofMinutes(3))));
        assertEquals(4, table.rows.size());
    }

    @Test
    void retryOfSameExecutionCountsOnce() {
        assertEquals(1, call("u1", 200, "e1", T0).attemptsInWindow);
        assertEquals(1, call("u1", 200, "e1", T0).attemptsInWindow);
        assertEquals(1, table.rows.size());
    }

    @Test
    void retryAfterQueryFailureCountsOnce() {
        table.failQueries = 1;
        assertThrows(ProvisionedThroughputExceededException.class, () -> call("u1", 200, "e1", T0));
        assertEquals(1, call("u1", 200, "e1", T0).attemptsInWindow);
        assertEquals(1, table.rows.size());
    }

    @Test
    void attemptOlderThanWindowNotCounted() {
        call("u1", 200, "e1", T0);
        assertEquals(1, call("u1", 200, "e2", at(Duration.ofMinutes(11))).attemptsInWindow);
    }

    @Test
    void attemptExactlyTenMinutesOldCounts() {
        call("u1", 200, "e1", T0);
        assertEquals(2, call("u1", 200, "e2", at(Duration.ofMinutes(10))).attemptsInWindow);
        fresh();
        call("u1", 200, "e1", T0);
        assertEquals(1, call("u1", 200, "e2", at(Duration.ofMinutes(10).plusMillis(1))).attemptsInWindow);
    }

    @Test
    void startTimeWithAndWithoutMillisAtBoundary() {
        call("u1", 200, "e1", "2026-12-01T10:00:00Z");
        assertEquals(2, call("u1", 200, "e2", "2026-12-01T10:10:00.000Z").attemptsInWindow);
        fresh();
        call("u1", 200, "e1", "2026-12-01T10:00:00Z");
        assertEquals(1, call("u1", 200, "e2", "2026-12-01T10:10:00.001Z").attemptsInWindow);
        fresh();
        call("u1", 200, "e1", "2026-12-01T10:00:00.001Z");
        assertEquals(2, call("u1", 200, "e2", "2026-12-01T10:10:00Z").attemptsInWindow);
    }

    @Test
    void otherUsersAttemptsDoNotCount() {
        for (int i = 1; i <= 3; i++) call("u1", 200, "e" + i, T0);
        assertEquals(1, call("u2", 200, "e4", T0).attemptsInWindow);
    }

    @Test
    void amountOver1000Rejected() {
        assertEquals("amount over 1000", rejection("u1", 1000.5, "e1", T0));
        assertEquals("ALLOW", call("u1", 1000, "e2", T0).decision);
    }

    @Test
    void amountFormsAreParsedLikePayment() {
        assertEquals("amount over 1000", rejection("u1", "1500", "e1", T0));
        assertEquals("amount over 1000", rejection("u2", 1000.0001, "e2", T0));
        assertEquals("ALLOW", call("u3", 1000.0, "e3", T0).decision);
    }

    @Test
    void missingOrNonNumericAmountIsLeftToPayment() {
        assertEquals("ALLOW", call("u1", null, "e1", T0).decision);
        assertEquals("ALLOW", call("u1", "abc", "e2", T0).decision);
    }

    @Test
    void bothRulesListBothReasons() {
        for (int i = 1; i <= 3; i++) call("u1", 200, "e" + i, T0);
        assertEquals("amount over 1000; more than 3 attempts in 10 minutes", rejection("u1", 1500, "e4", T0));
    }

    @Test
    void missingUserIdRejectedAndWritesNothing() {
        for (String blank : new String[] {null, "", "  "}) {
            assertEquals("missing userId", rejection(blank, 200, "e1", T0));
        }
        assertTrue(table.rows.isEmpty());
    }

    @Test
    void nonStringUserIdRejectedAndWritesNothing() {
        for (Object bad : new Object[] {101, true}) {
            assertEquals("invalid userId", rejection(bad, 200, "e1", T0));
        }
        assertTrue(table.rows.isEmpty());
    }

    @Test
    void rowShape() {
        call("u1", 200, "e1", T0);
        Map<String, AttributeValue> row = table.rows.get("u1|" + String.format("%013d", Instant.parse(T0).toEpochMilli()) + "#e1");
        assertNotNull(row, "rows: " + table.rows.keySet());
        assertEquals("200", row.get("amount").s());
        assertEquals(String.valueOf(Instant.parse(T0).plus(Duration.ofDays(1)).getEpochSecond()), row.get("expires_at").n());
    }
}
