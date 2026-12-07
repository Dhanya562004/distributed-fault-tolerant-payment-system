package com.paymentsystem.postgres;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.paymentsystem.PaymentSystemApplication;
import com.paymentsystem.dto.request.InitiatePaymentRequest;
import com.paymentsystem.dto.response.ErrorResponse;
import com.paymentsystem.dto.response.PaymentResponse;
import com.paymentsystem.dto.response.ReconciliationResult;
import com.paymentsystem.entity.User;
import com.paymentsystem.ledger.EntrySide;
import com.paymentsystem.ledger.LedgerEntry;
import com.paymentsystem.ledger.LedgerEntryRepository;
import com.paymentsystem.ledger.LedgerReconciliationService;
import com.paymentsystem.payment.PaymentStatus;
import com.paymentsystem.payment.PaymentTransaction;
import com.paymentsystem.payment.PaymentTransactionRepository;
import com.paymentsystem.repository.UserRepository;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Multi-instance PostgreSQL concurrency test verifying idempotency and ledger invariants
 * when two independent Spring Boot application contexts on different random ports share
 * a single PostgreSQL 16 Testcontainers database.
 */
public class MultiInstanceIdempotencyPostgresTest {

    private static final int TOTAL_REQUESTS = 1000;
    private static final int CONCURRENT_THREADS = 50;
    private static final String API_KEY = "apexpay_admin_secret_key_2026";

    private static PostgreSQLContainer<?> postgres;
    private static ConfigurableApplicationContext instance1;
    private static ConfigurableApplicationContext instance2;
    private static int port1;
    private static int port2;

    @BeforeAll
    static void startCluster() {
        postgres = new PostgreSQLContainer<>("postgres:16-alpine")
                .withDatabaseName("apexpay_multi_instance_db")
                .withUsername("test_user")
                .withPassword("test_password");
        postgres.start();

        instance1 = startInstance("instance-1", postgres);
        instance2 = startInstance("instance-2", postgres);

        port1 = ((ServletWebServerApplicationContext) instance1).getWebServer().getPort();
        port2 = ((ServletWebServerApplicationContext) instance2).getWebServer().getPort();
        assertNotEquals(port1, port2, "Two Spring Boot instances must listen on different random ports");
    }

    @AfterAll
    static void stopCluster() {
        if (instance2 != null) {
            instance2.close();
        }
        if (instance1 != null) {
            instance1.close();
        }
        if (postgres != null) {
            postgres.stop();
        }
    }

    private static ConfigurableApplicationContext startInstance(String instanceName, PostgreSQLContainer<?> db) {
        return new SpringApplicationBuilder(PaymentSystemApplication.class)
                .web(WebApplicationType.SERVLET)
                .run(
                        "--spring.profiles.active=postgres-test",
                        "--server.port=0",
                        "--spring.jmx.enabled=false",
                        "--spring.application.admin.enabled=false",
                        "--spring.datasource.url=" + db.getJdbcUrl(),
                        "--spring.datasource.username=" + db.getUsername(),
                        "--spring.datasource.password=" + db.getPassword(),
                        "--spring.datasource.driver-class-name=org.postgresql.Driver",
                        "--spring.datasource.hikari.maximum-pool-size=30",
                        "--spring.datasource.hikari.minimum-idle=5",
                        "--spring.datasource.hikari.pool-name=" + instanceName + "-hikari",
                        "--app.webhook.enabled=false",
                        "--app.ledger.enabled=true"
                );
    }

    private record RecordedHttpResult(
            int targetPort,
            int statusCode,
            String idempotentReplayedHeader,
            String responseBody
    ) {}

    @Test
    @DisplayName("Two instances sharing one PostgreSQL DB: 1,000 concurrent requests with same idempotency key")
    void test1000ConcurrentRequestsAcrossTwoInstances_SameIdempotencyKey() throws Exception {
        UserRepository userRepository = instance1.getBean(UserRepository.class);
        PaymentTransactionRepository paymentRepository = instance1.getBean(PaymentTransactionRepository.class);
        LedgerEntryRepository ledgerEntryRepository = instance1.getBean(LedgerEntryRepository.class);
        LedgerReconciliationService reconciliationService = instance1.getBean(LedgerReconciliationService.class);
        JdbcTemplate jdbcTemplate = instance1.getBean(JdbcTemplate.class);
        ObjectMapper objectMapper = instance1.getBean(ObjectMapper.class);

        String userCode = "USR_MULTI_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        String idempotencyKey = "IDEM_MULTI_" + UUID.randomUUID();
        long initialBalance = 1_000_000L;
        long paymentAmount = 10_000L;

        userRepository.saveAndFlush(new User(userCode, "Multi Instance User", userCode + "@test.local", initialBalance));

        InitiatePaymentRequest payload = new InitiatePaymentRequest(
                idempotencyKey,
                userCode,
                paymentAmount,
                "USD",
                "CREDIT_CARD",
                "Multi-instance 1000-request idempotency test"
        );
        String requestJson = objectMapper.writeValueAsString(payload);

        HttpClient httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .build();

        ExecutorService executor = Executors.newFixedThreadPool(CONCURRENT_THREADS);
        CountDownLatch readyLatch = new CountDownLatch(CONCURRENT_THREADS);
        CountDownLatch startLatch = new CountDownLatch(1);
        CountDownLatch doneLatch = new CountDownLatch(CONCURRENT_THREADS);

        List<RecordedHttpResult> results = Collections.synchronizedList(new ArrayList<>(TOTAL_REQUESTS));
        List<Throwable> transportErrors = Collections.synchronizedList(new ArrayList<>());
        AtomicInteger instance1Count = new AtomicInteger(0);
        AtomicInteger instance2Count = new AtomicInteger(0);

        int requestsPerThread = TOTAL_REQUESTS / CONCURRENT_THREADS;
        assertEquals(TOTAL_REQUESTS, requestsPerThread * CONCURRENT_THREADS);

        for (int workerIdx = 0; workerIdx < CONCURRENT_THREADS; workerIdx++) {
            final int workerId = workerIdx;
            executor.submit(() -> {
                try {
                    readyLatch.countDown();
                    startLatch.await();

                    for (int iter = 0; iter < requestsPerThread; iter++) {
                        int targetPort = ((workerId + iter) % 2 == 0) ? port1 : port2;
                        if (targetPort == port1) {
                            instance1Count.incrementAndGet();
                        } else {
                            instance2Count.incrementAndGet();
                        }

                        HttpResponse<String> response = sendPaymentRequest(httpClient, targetPort, idempotencyKey, requestJson);
                        String replayedHeader = response.headers().firstValue("Idempotent-Replayed").orElse(null);
                        results.add(new RecordedHttpResult(targetPort, response.statusCode(), replayedHeader, response.body()));
                    }
                } catch (Throwable t) {
                    transportErrors.add(t);
                } finally {
                    doneLatch.countDown();
                }
            });
        }

        assertTrue(readyLatch.await(30, TimeUnit.SECONDS), "All 50 worker threads must be ready before release");
        startLatch.countDown();
        assertTrue(doneLatch.await(120, TimeUnit.SECONDS), "All 1,000 HTTP requests must complete within 120 seconds");

        executor.shutdown();
        assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS), "Executor must terminate cleanly");

        assertTrue(transportErrors.isEmpty(), () -> "Unexpected HTTP/thread exceptions: " + transportErrors);
        assertEquals(500, instance1Count.get(), "Exactly 500 requests must hit instance 1");
        assertEquals(500, instance2Count.get(), "Exactly 500 requests must hit instance 2");
        assertEquals(TOTAL_REQUESTS, results.size(), "Must collect exactly 1,000 HTTP responses");

        // Summarize HTTP responses for diagnostics
        Map<Integer, Integer> statusCounts = new TreeMap<>();
        int count201 = 0;
        int count409 = 0;
        int originalSuccessCount = 0;
        int replayedSuccessCount = 0;
        int unexpectedResponseCount = 0;
        List<String> unexpectedSamples = new ArrayList<>();

        List<PaymentTransaction> chargeRows = paymentRepository.findAll().stream()
                .filter(tx -> idempotencyKey.equals(tx.getIdempotencyKey()))
                .toList();

        String expectedPaymentId = chargeRows.size() == 1 ? chargeRows.get(0).getPaymentId() : null;

        for (RecordedHttpResult r : results) {
            statusCounts.merge(r.statusCode(), 1, Integer::sum);
            if (r.statusCode() == 201) {
                count201++;
                PaymentResponse pr = objectMapper.readValue(r.responseBody(), PaymentResponse.class);
                if (expectedPaymentId != null && expectedPaymentId.equals(pr.getPaymentId())
                        && pr.getStatus() == PaymentStatus.SUCCESS) {
                    if (Boolean.TRUE.equals(pr.getIsCachedIdempotentResponse())) {
                        replayedSuccessCount++;
                    } else {
                        originalSuccessCount++;
                    }
                } else {
                    unexpectedResponseCount++;
                    if (unexpectedSamples.size() < 5) {
                        unexpectedSamples.add("port=" + r.targetPort() + " status=" + r.statusCode() + " body=" + r.responseBody());
                    }
                }
            } else if (r.statusCode() == 409) {
                count409++;
                ErrorResponse err = objectMapper.readValue(r.responseBody(), ErrorResponse.class);
                if (!"IDEMPOTENCY_CONFLICT".equals(err.getCode())) {
                    unexpectedResponseCount++;
                    if (unexpectedSamples.size() < 5) {
                        unexpectedSamples.add("port=" + r.targetPort() + " status=" + r.statusCode() + " body=" + r.responseBody());
                    }
                }
            } else {
                unexpectedResponseCount++;
                if (unexpectedSamples.size() < 5) {
                    unexpectedSamples.add("port=" + r.targetPort() + " status=" + r.statusCode() + " body=" + r.responseBody());
                }
            }
        }

        // Sequential post-burst replay check against EACH instance
        HttpResponse<String> seqResp1 = sendPaymentRequest(httpClient, port1, idempotencyKey, requestJson);
        HttpResponse<String> seqResp2 = sendPaymentRequest(httpClient, port2, idempotencyKey, requestJson);
        PaymentResponse seqPr1 = seqResp1.statusCode() == 201
                ? objectMapper.readValue(seqResp1.body(), PaymentResponse.class)
                : null;
        PaymentResponse seqPr2 = seqResp2.statusCode() == 201
                ? objectMapper.readValue(seqResp2.body(), PaymentResponse.class)
                : null;

        System.out.println("=== Multi-Instance Test Summary ===");
        System.out.println("Instance 1 port=" + port1 + " (" + instance1Count.get() + " reqs), Instance 2 port=" + port2 + " (" + instance2Count.get() + " reqs)");
        System.out.println("201 count: " + count201 + " (Original SUCCESS: " + originalSuccessCount + ", Replayed SUCCESS: " + replayedSuccessCount + ")");
        System.out.println("409 count: " + count409 + " (IDEMPOTENCY_CONFLICT)");
        System.out.println("HTTP status counts: " + statusCounts + ", Unexpected responses: " + unexpectedResponseCount);
        System.out.println("Sequential post-burst check -> instance1 status=" + seqResp1.statusCode()
                + " paymentId=" + (seqPr1 != null ? seqPr1.getPaymentId() : "null")
                + ", instance2 status=" + seqResp2.statusCode()
                + " paymentId=" + (seqPr2 != null ? seqPr2.getPaymentId() : "null"));
        System.out.println("Persisted charge rows: " + chargeRows.size() + ", expectedPaymentId=" + expectedPaymentId);

        // Query ledger state
        List<LedgerEntry> txLedgerEntries = expectedPaymentId != null
                ? ledgerEntryRepository.findByTransactionId(expectedPaymentId)
                : List.of();
        Long totalPaymentLedgerEntries = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM ledger_entries WHERE entry_type = 'PAYMENT'", Long.class);
        Long totalDebitSum = jdbcTemplate.queryForObject(
                "SELECT COALESCE(SUM(amount), 0) FROM ledger_entries WHERE entry_side = 'DEBIT'", Long.class);
        Long totalCreditSum = jdbcTemplate.queryForObject(
                "SELECT COALESCE(SUM(amount), 0) FROM ledger_entries WHERE entry_side = 'CREDIT'", Long.class);
        User persistedUser = userRepository.findByUserCode(userCode).orElseThrow();
        ReconciliationResult reconciliation = reconciliationService.runReconciliation(Duration.ZERO);

        final int finalUnexpectedCount = unexpectedResponseCount;
        final int finalOriginalCount = originalSuccessCount;
        final int finalReplayedCount = replayedSuccessCount;

        assertAll(
                () -> assertEquals(1, chargeRows.size(), "Exactly 1 charge row must exist for the idempotency key"),
                () -> assertEquals(PaymentStatus.SUCCESS, chargeRows.get(0).getStatus(), "The single charge row must be SUCCESS"),
                () -> assertEquals(initialBalance - paymentAmount, persistedUser.getBalance(), "User balance must be deducted exactly once"),
                () -> assertEquals(2, txLedgerEntries.size(), "Exactly 1 set of ledger entries (1 DEBIT + 1 CREDIT) must exist for the payment"),
                () -> assertEquals(1, txLedgerEntries.stream().filter(e -> e.getEntrySide() == EntrySide.DEBIT && e.getAmount() == paymentAmount).count(),
                        "Payment must have 1 DEBIT ledger entry of " + paymentAmount),
                () -> assertEquals(1, txLedgerEntries.stream().filter(e -> e.getEntrySide() == EntrySide.CREDIT && e.getAmount() == paymentAmount).count(),
                        "Payment must have 1 CREDIT ledger entry of " + paymentAmount),
                () -> assertEquals(2L, totalPaymentLedgerEntries, "Database must contain exactly 1 set of PAYMENT ledger entries total"),
                () -> assertEquals(totalDebitSum, totalCreditSum, "Total ledger DEBITs must equal total ledger CREDITs"),
                () -> assertTrue(reconciliation.isBalanced(), "Reconciliation must report balanced ledger with 0 mismatches, mismatches=" + reconciliation.getTotalMismatches()),
                () -> assertEquals(0, reconciliation.getTotalMismatches(), "Reconciliation mismatch count must be 0"),
                () -> assertEquals(0, finalUnexpectedCount,
                        "Every response must be either 201 with expected paymentId or 409 with code IDEMPOTENCY_CONFLICT. Status breakdown="
                                + statusCounts + ", samples=" + unexpectedSamples),
                () -> assertEquals(1, finalOriginalCount, "Exactly 1 response must be the original non-cached result"),
                () -> assertTrue(finalReplayedCount >= 1, "At least 1 response must be a 201 cached replay, actual=" + finalReplayedCount),
                () -> assertEquals(201, seqResp1.statusCode(), "Sequential replay to instance 1 must return 201"),
                () -> assertNotNull(seqPr1, "Sequential replay to instance 1 must parse as PaymentResponse"),
                () -> assertEquals(expectedPaymentId, seqPr1.getPaymentId(), "Sequential replay to instance 1 must return the same paymentId"),
                () -> assertTrue(Boolean.TRUE.equals(seqPr1.getIsCachedIdempotentResponse()), "Sequential replay to instance 1 must be marked cached"),
                () -> assertEquals(201, seqResp2.statusCode(), "Sequential replay to instance 2 must return 201"),
                () -> assertNotNull(seqPr2, "Sequential replay to instance 2 must parse as PaymentResponse"),
                () -> assertEquals(expectedPaymentId, seqPr2.getPaymentId(), "Sequential replay to instance 2 must return the same paymentId"),
                () -> assertTrue(Boolean.TRUE.equals(seqPr2.getIsCachedIdempotentResponse()), "Sequential replay to instance 2 must be marked cached")
        );
    }

    private static HttpResponse<String> sendPaymentRequest(
            HttpClient httpClient,
            int targetPort,
            String idempotencyKey,
            String requestJson) throws Exception {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + targetPort + "/api/v1/payments"))
                .timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/json")
                .header("X-Api-Key", API_KEY)
                .header("X-Idempotency-Key", idempotencyKey)
                .POST(HttpRequest.BodyPublishers.ofString(requestJson))
                .build();
        return httpClient.send(request, HttpResponse.BodyHandlers.ofString());
    }
}
