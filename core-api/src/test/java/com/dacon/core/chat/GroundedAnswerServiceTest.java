package com.dacon.core.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.dacon.core.config.ChatRagConfig;
import com.dacon.core.goal.dto.GoalDtos.GoalResponse;
import com.dacon.core.plan.PlanningQueryService;
import com.dacon.core.plan.dto.PlanningDtos.DashboardResponse;
import com.dacon.core.plan.dto.PlanningDtos.PlanOptionResponse;
import com.dacon.core.policy.PolicyDtos.PolicyOfficialSource;
import com.dacon.core.policy.PolicyDtos.PolicyResult;
import com.dacon.core.policy.PolicySearchService;
import com.dacon.core.savings.SavingsRecommendationService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

class GroundedAnswerServiceTest {
  private static final int USER_ID = 4242;
  private final ObjectMapper mapper = new ObjectMapper();
  private final PolicySearchService policies = mock(PolicySearchService.class);
  private final SavingsRecommendationService savings = mock(SavingsRecommendationService.class);
  private final PlanningQueryService planning = mock(PlanningQueryService.class);
  private final StringRedisTemplate redis = mock(StringRedisTemplate.class);

  @SuppressWarnings("unchecked")
  private final ValueOperations<String, String> values = mock(ValueOperations.class);

  private final AtomicReference<String> requestBody = new AtomicReference<>();
  private final AtomicReference<String> reply = new AtomicReference<>();
  private final AtomicInteger calls = new AtomicInteger();
  private volatile long delayMs;
  private volatile int status = 200;
  private HttpServer server;

  @BeforeEach
  void setUp() throws Exception {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/v1/chat/completions",
        exchange -> {
          calls.incrementAndGet();
          requestBody.set(
              new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
          try {
            Thread.sleep(delayMs);
          } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
          }
          byte[] body = completion(reply.get()).getBytes(StandardCharsets.UTF_8);
          exchange.getResponseHeaders().add("Content-Type", "application/json");
          exchange.sendResponseHeaders(status, body.length);
          exchange.getResponseBody().write(body);
          exchange.close();
        });
    server.setExecutor(java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor());
    server.start();
    when(redis.opsForValue()).thenReturn(values);
    when(values.increment(anyString())).thenReturn(1L);
    when(policies.eligiblePolicies(USER_ID))
        .thenReturn(
            List.of(
                new PolicyResult(
                    7,
                    "청년 월세 지원",
                    "월 20만원, 최대 12개월",
                    "주거비 부담 완화",
                    "월 20만원 지원",
                    List.of("만 19~34세"),
                    List.of("소득 기준"),
                    "2026.12.31까지",
                    LocalDate.of(2026, 9, 1),
                    "NEEDS_CONFIRMATION",
                    "INFORMATIONAL",
                    new PolicyOfficialSource(
                        "서울시", "https://example.go.kr/p7", "v1", Instant.EPOCH, List.of("#a")))));
    when(savings.recommendations(USER_ID)).thenThrow(new IllegalStateException("no plan"));
    when(planning.dashboard(USER_ID))
        .thenReturn(
            new DashboardResponse(
                new GoalResponse(
                    1,
                    "내 집",
                    300_000_000L,
                    12_345_678L,
                    LocalDate.of(2030, 1, 31),
                    "ACTIVE",
                    40,
                    null,
                    Instant.EPOCH,
                    null),
                null,
                new PlanOptionResponse(
                    3,
                    "P80",
                    new BigDecimal("0.8"),
                    1_234_567L,
                    new BigDecimal("0.1834"),
                    new BigDecimal("0.8"),
                    new BigDecimal("0.7123"),
                    false,
                    true,
                    Instant.EPOCH,
                    List.of()),
                null,
                null));
  }

  @AfterEach
  void tearDown() {
    server.stop(0);
  }

  private GroundedAnswerService service(Duration timeout) {
    String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    return new GroundedAnswerService(
        ChatRagConfig.create(
            ChatRagConfig.Provider.OPENROUTER,
            baseUrl,
            "test-key",
            "anthropic/claude-sonnet-4.6",
            timeout),
        policies,
        savings,
        planning,
        redis,
        mapper,
        timeout);
  }

  private String completion(String content) {
    try {
      return mapper.writeValueAsString(
          java.util.Map.of(
              "id",
              "x",
              "object",
              "chat.completion",
              "created",
              1,
              "model",
              "m",
              "choices",
              List.of(
                  java.util.Map.of(
                      "index",
                      0,
                      "message",
                      java.util.Map.of("role", "assistant", "content", content),
                      "finish_reason",
                      "stop")),
              "usage",
              java.util.Map.of("prompt_tokens", 1, "completion_tokens", 1, "total_tokens", 2)));
    } catch (Exception exception) {
      throw new IllegalStateException(exception);
    }
  }

  @Test
  void groundedAnswerSubstitutesSlotsAndKeepsPersonalNumbersLocal() {
    reply.set(
        "```json\n{\"text\":\"월세 지원으로 월 20만원을 받을 수 있어요(P7). 목표 {{TARGET_AMOUNT}}까지 {{REDUCTION_RATE}}% 줄여야 해요.\",\"citations\":[\"P7\"]}\n```");

    var answer =
        service(Duration.ofSeconds(5)).answer(USER_ID, "월급 500만원인데 월세 지원 있어? 010-1234-5678");

    assertThat(answer.failure()).isNull();
    assertThat(answer.answer().text()).contains("300,000,000원").contains("18.3%");
    assertThat(answer.answer().citations())
        .singleElement()
        .satisfies(c -> assertThat(c.url()).isEqualTo("https://example.go.kr/p7"));
    String sent = requestBody.get();
    assertThat(sent)
        .contains("\"data_collection\":\"deny\"")
        .contains("anthropic/claude-sonnet-4.6");
    assertThat(sent)
        .doesNotContain("300000000")
        .doesNotContain("300,000,000")
        .doesNotContain("12345678")
        .doesNotContain("1234567")
        .doesNotContain("4242")
        .doesNotContain("내 집")
        .doesNotContain("500")
        .doesNotContain("5678")
        .contains("TARGET_AMOUNT")
        .contains("MEDIUM");
  }

  @Test
  void hallucinatedNumberFallsBack() {
    reply.set("{\"text\":\"목표는 삼억 원이에요.\",\"citations\":[\"P7\"]}");
    assertThat(service(Duration.ofSeconds(5)).answer(USER_ID, "내 목표 얼마야?").failure())
        .isEqualTo(GroundedAnswerService.Failure.UNGROUNDED_NUMBER);
  }

  @Test
  void slowProviderFallsBackWithinDeadline() {
    delayMs = 3_000;
    reply.set("{\"text\":\"늦은 답\",\"citations\":[]}");
    long started = System.nanoTime();
    assertThat(service(Duration.ofMillis(300)).answer(USER_ID, "지원 정책 알려줘").failure())
        .isEqualTo(GroundedAnswerService.Failure.TIMEOUT);
    assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofMillis(2_000));
  }

  @Test
  void dailyLimitSkipsProvider() {
    when(values.increment(anyString())).thenReturn((long) GroundedAnswerService.DAILY_LIMIT + 1);
    reply.set("{\"text\":\"답\",\"citations\":[]}");
    assertThat(service(Duration.ofSeconds(5)).answer(USER_ID, "지원 정책 알려줘").failure())
        .isEqualTo(GroundedAnswerService.Failure.RATE_LIMITED);
    assertThat(calls).hasValue(0);
  }

  @Test
  void disabledWithoutClient() {
    GroundedAnswerService disabled =
        new GroundedAnswerService(
            (org.springframework.ai.chat.client.ChatClient) null,
            policies,
            savings,
            planning,
            redis,
            mapper,
            Duration.ofSeconds(1));
    assertThat(disabled.enabled()).isFalse();
    assertThat(disabled.answer(USER_ID, "아무거나").failure())
        .isEqualTo(GroundedAnswerService.Failure.DISABLED);
  }

  @Test
  void providerErrorIsReturnedNotThrownAndOpensCircuit() {
    status = 500;
    reply.set("{\"error\":\"boom\"}");
    GroundedAnswerService service = service(Duration.ofSeconds(5));
    for (int attempt = 0; attempt < GroundedAnswerService.CIRCUIT_THRESHOLD; attempt++) {
      assertThat(service.answer(USER_ID, "지원 정책 알려줘").failure())
          .isEqualTo(GroundedAnswerService.Failure.PROVIDER_ERROR);
    }
    int before = calls.get();
    assertThat(service.answer(USER_ID, "지원 정책 알려줘").failure())
        .isEqualTo(GroundedAnswerService.Failure.CIRCUIT_OPEN);
    assertThat(calls).hasValue(before);
  }

  @Test
  void brokenEvidenceBecomesInternalErrorInsteadOfException() {
    when(policies.eligiblePolicies(USER_ID))
        .thenReturn(
            List.of(
                new PolicyResult(
                    8,
                    "깨진 정책",
                    "요약",
                    "연결",
                    "지원",
                    List.of(),
                    List.of(),
                    "상시",
                    LocalDate.of(2026, 9, 1),
                    "NEEDS_CONFIRMATION",
                    "INFORMATIONAL",
                    null)));
    assertThat(service(Duration.ofSeconds(5)).answer(USER_ID, "지원 정책 알려줘").failure())
        .isEqualTo(GroundedAnswerService.Failure.INTERNAL_ERROR);
    assertThat(calls).hasValue(0);
  }

  @Test
  void concurrentCallsBeyondBulkheadFailFastAsBusy() throws Exception {
    delayMs = 1_500;
    reply.set("{\"text\":\"답\",\"citations\":[]}");
    GroundedAnswerService service = service(Duration.ofSeconds(3));
    java.util.List<Thread> inFlight = new java.util.ArrayList<>();
    for (int index = 0; index < GroundedAnswerService.MAX_CONCURRENT_CALLS; index++) {
      inFlight.add(Thread.ofVirtual().start(() -> service.answer(USER_ID, "지원 정책 알려줘")));
    }
    long deadline = System.nanoTime() + Duration.ofSeconds(3).toNanos();
    while (calls.get() < GroundedAnswerService.MAX_CONCURRENT_CALLS
        && System.nanoTime() < deadline) {
      Thread.sleep(10);
    }
    long started = System.nanoTime();
    assertThat(service.answer(USER_ID, "지원 정책 알려줘").failure())
        .isEqualTo(GroundedAnswerService.Failure.BUSY);
    assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofMillis(200));
    for (Thread thread : inFlight) {
      thread.join();
    }
  }

  @Test
  void citationUnrelatedToAnswerIsDroppedWithItsNumbers() {
    reply.set("{\"text\":\"한 달 한도는 {{RECOMMENDED_MONTHLY}}예요.\",\"citations\":[\"P7\"]}");
    var ok = service(Duration.ofSeconds(5)).answer(USER_ID, "한 달에 얼마 써도 돼?");
    assertThat(ok.failure()).isNull();
    assertThat(ok.answer().citations()).isEmpty();

    reply.set("{\"text\":\"한 달 20만원까지 괜찮아요.\",\"citations\":[\"P7\"]}");
    assertThat(service(Duration.ofSeconds(5)).answer(USER_ID, "한 달에 얼마 써도 돼?").failure())
        .isEqualTo(GroundedAnswerService.Failure.UNGROUNDED_NUMBER);
  }

  @Test
  void slotUnitsAreNotDuplicated() {
    var slots = java.util.Map.of("REMAINING_MONTHS", "40개월", "TARGET_AMOUNT", "300,000,000원");
    assertThat(
            GroundedAnswerService.substitute("{{REMAINING_MONTHS}}개월, {{TARGET_AMOUNT}} 원", slots))
        .isEqualTo("40개월, 300,000,000원");
  }
}
