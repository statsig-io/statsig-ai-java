package com.statsig.ai.instrumentation;

import static com.statsig.ai.testutil.ExceptionAssertions.assertExceptionDetails;
import static com.statsig.ai.testutil.ExceptionAssertions.assertOnlyTheExceptionType;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.fail;

import com.statsig.StatsigUser;
import com.statsig.ai.instrumentation.openai.GenAICaptureOptions;
import com.statsig.ai.instrumentation.openai.OpenAIWrapperConfig;
import com.statsig.ai.trace.StatsigContextUtils;
import com.statsig.ai.trace.StatsigTraceConventions;
import com.statsig.ai.trace.singleton.OtelSingleton;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.EventData;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

public class GenAITelemetryTest {
  private InMemorySpanExporter spanExporter;
  private SdkTracerProvider tracerProvider;
  private GenAITelemetry telemetry;

  @Before
  public void setUp() throws Exception {
    spanExporter = InMemorySpanExporter.create();
    tracerProvider =
        SdkTracerProvider.builder()
            .addSpanProcessor(SimpleSpanProcessor.create(spanExporter))
            .build();
    resetOtelSingleton();
    OtelSingleton.instantiate(tracerProvider);

    telemetry = newTelemetry();
  }

  @After
  public void tearDown() throws Exception {
    tracerProvider.shutdown().join(5, TimeUnit.SECONDS);
    resetOtelSingleton();
  }

  @Test
  public void modelSpanCarriesStatsigContextAndEnvironment() throws Throwable {
    StatsigUser user =
        new StatsigUser.Builder()
            .setUserID("event-user")
            .setCustomIDs(Collections.singletonMap("org", "acme"))
            .build();
    Context ctx =
        StatsigContextUtils.withStatsigContext(
            StatsigContextUtils.withStatsigEnvironment(Context.current(), "eval"),
            user,
            "activity-1");

    try (Scope ignored = ctx.makeCurrent()) {
      assertEquals("ok", trace("chat gpt-4o"));
    }

    String customIDs = "{\"org\":\"acme\",\"statsig.activity_id\":\"activity-1\"}";
    SpanData span = spanExporter.getFinishedSpanItems().get(0);
    assertEquals("event-user", span.getAttributes().get(AttributeKey.stringKey("statsig.user_id")));
    assertEquals(customIDs, span.getAttributes().get(AttributeKey.stringKey("statsig.custom_ids")));
    assertEquals("eval", span.getAttributes().get(AttributeKey.stringKey("statsig.environment")));
  }

  @Test
  public void modelSpanHasNoStatsigContextOutsideOne() throws Throwable {
    trace("chat gpt-4o");

    Attributes attrs = onlySpan().getAttributes();
    assertNull(attrs.get(AttributeKey.stringKey("statsig.user_id")));
    assertNull(attrs.get(AttributeKey.stringKey("statsig.custom_ids")));
    assertNull(attrs.get(AttributeKey.stringKey("statsig.environment")));
    assertNull(attrs.get(AttributeKey.stringKey("statsig.llm.prompt_name")));
    assertNull(attrs.get(AttributeKey.stringKey("statsig.llm.prompt_version")));
    assertNull(attrs.get(AttributeKey.stringKey("statsig.llm.prompt_version_id")));
  }

  @Test
  public void modelSpanCarriesThePromptVersion() throws Throwable {
    Context ctx =
        StatsigContextUtils.withPromptVersion(
            Context.current(), "support_bot", "Candidate B", "candidate-b");

    try (Scope ignored = ctx.makeCurrent()) {
      trace("chat gpt-4o");
    }

    SpanData span = spanExporter.getFinishedSpanItems().get(0);
    assertEquals(
        "support_bot", span.getAttributes().get(AttributeKey.stringKey("statsig.llm.prompt_name")));
    assertEquals(
        "Candidate B",
        span.getAttributes().get(AttributeKey.stringKey("statsig.llm.prompt_version")));
    assertEquals(
        "candidate-b",
        span.getAttributes().get(AttributeKey.stringKey("statsig.llm.prompt_version_id")));
  }

  @Test
  public void modelSpanHasOnlyThePromptNameWithoutAVersion() throws Throwable {
    Context ctx =
        StatsigContextUtils.withPromptVersion(Context.current(), "support_bot", null, null);

    try (Scope ignored = ctx.makeCurrent()) {
      trace("chat gpt-4o");
    }

    Attributes attrs = onlySpan().getAttributes();
    assertEquals("support_bot", attrs.get(AttributeKey.stringKey("statsig.llm.prompt_name")));
    assertNull(attrs.get(AttributeKey.stringKey("statsig.llm.prompt_version")));
    assertNull(attrs.get(AttributeKey.stringKey("statsig.llm.prompt_version_id")));
  }

  @Test
  public void modelSpanJoinsAnIncomingTrace() throws Throwable {
    String traceID = "0af7651916cd43dd8448eb211c80319c";
    String spanID = "b7ad6b7169203331";
    Context ctx =
        StatsigContextUtils.withIncomingTraceContext(
            Context.current(),
            Collections.singletonMap("traceparent", "00-" + traceID + "-" + spanID + "-01"));

    try (Scope ignored = ctx.makeCurrent()) {
      trace("chat gpt-4o");
    }

    SpanData span = spanExporter.getFinishedSpanItems().get(0);
    assertEquals(traceID, span.getTraceId());
    assertEquals(spanID, span.getParentSpanId());
  }

  @Test
  public void modelSpanHasNoCustomIDsWithoutAnActivityIDOrUserCustomIDs() throws Throwable {
    // A Statsig context without an activity ID adds none.
    StatsigContextUtils.withStatsigContext(
        new StatsigUser.Builder().setUserID("someone").build(),
        null,
        () -> traceOrFail("chat gpt-4o"));

    Attributes attrs = onlySpan().getAttributes();
    assertEquals("someone", attrs.get(AttributeKey.stringKey("statsig.user_id")));
    assertNull(attrs.get(AttributeKey.stringKey("statsig.custom_ids")));
  }

  @Test
  public void modelSpanCarriesTheActivityIDOnlyInsideTheStatsigContext() throws Throwable {
    StatsigContextUtils.withStatsigContext(null, "activity-1", () -> traceOrFail("chat gpt-4o"));
    traceOrFail("chat gpt-4o");

    List<SpanData> spans = spanExporter.getFinishedSpanItems();
    assertEquals(2, spans.size());
    AttributeKey<String> customIDs = AttributeKey.stringKey("statsig.custom_ids");
    assertEquals(
        "{\"statsig.activity_id\":\"activity-1\"}", spans.get(0).getAttributes().get(customIDs));
    assertNull(spans.get(1).getAttributes().get(customIDs));
  }

  @Test
  public void modelCallOutsideAnotherRootIsTheLLMRoot() throws Throwable {
    trace("chat gpt-4o");
    // An empty root counts as none.
    try (Scope ignored =
        Context.current().with(StatsigTraceConventions.CTX_GEN_AI_ROOT, "").makeCurrent()) {
      trace("chat gpt-4o");
    }

    List<SpanData> spans = spanExporter.getFinishedSpanItems();
    assertEquals(2, spans.size());
    for (SpanData span : spans) {
      assertEquals("1", span.getAttributes().get(AttributeKey.stringKey("statsig.span.llm_root")));
    }
  }

  @Test
  public void modelCallInsideAnotherRootIsNotTheLLMRoot() throws Throwable {
    try (Scope ignored =
        Context.current()
            .with(StatsigTraceConventions.CTX_GEN_AI_ROOT, "invoke_workflow")
            .makeCurrent()) {
      trace("chat gpt-4o");
    }

    SpanData span = spanExporter.getFinishedSpanItems().get(0);
    assertNull(span.getAttributes().get(AttributeKey.stringKey("statsig.span.llm_root")));
  }

  @Test
  public void modelCallIsTheLLMRootForModelCallsInsideIt() throws Throwable {
    AtomicReference<String> rootInside = new AtomicReference<String>();

    telemetry.trace(
        "outer",
        Collections.<String, Object>emptyMap(),
        () -> {
          rootInside.set(Context.current().get(StatsigTraceConventions.CTX_GEN_AI_ROOT));
          return trace("inner");
        },
        result -> Collections.<String, Object>emptyMap());

    assertEquals("outer", rootInside.get());
    // The context outside the call is unchanged.
    assertNull(Context.current().get(StatsigTraceConventions.CTX_GEN_AI_ROOT));

    Map<String, SpanData> spans = new HashMap<String, SpanData>();
    for (SpanData span : spanExporter.getFinishedSpanItems()) {
      spans.put(span.getName(), span);
    }
    AttributeKey<String> llmRoot = AttributeKey.stringKey("statsig.span.llm_root");
    assertEquals("1", spans.get("outer").getAttributes().get(llmRoot));
    assertNull(spans.get("inner").getAttributes().get(llmRoot));
    assertEquals(spans.get("outer").getSpanId(), spans.get("inner").getParentSpanId());
  }

  @Test
  public void spanHasTheRequestAndResultAttributesAndTimeToFirstToken() throws Throwable {
    Map<String, Object> request = new LinkedHashMap<String, Object>();
    request.put("gen_ai.request.model", "gpt-4o");
    request.put("gen_ai.request.stop_sequences", Arrays.asList("END"));

    String result =
        telemetry.trace(
            "chat gpt-4o",
            request,
            () -> "ok",
            value -> Collections.singletonMap("gen_ai.response.id", "resp-" + value));

    assertEquals("ok", result);
    SpanData span = spanExporter.getFinishedSpanItems().get(0);
    assertEquals("chat gpt-4o", span.getName());
    assertEquals(SpanKind.CLIENT, span.getKind());
    assertEquals(StatusCode.OK, span.getStatus().getStatusCode());
    assertEquals("gen_ai", span.getAttributes().get(AttributeKey.stringKey("statsig.span.type")));
    assertEquals(
        "gpt-4o", span.getAttributes().get(AttributeKey.stringKey("gen_ai.request.model")));
    assertEquals("resp-ok", span.getAttributes().get(AttributeKey.stringKey("gen_ai.response.id")));
    // Lists are recorded as JSON, with their length, as in Node.
    assertEquals(
        "[\"END\"]",
        span.getAttributes().get(AttributeKey.stringKey("gen_ai.request.stop_sequences")));
    assertEquals(
        Long.valueOf(7),
        span.getAttributes().get(AttributeKey.longKey("gen_ai.request.stop_sequences_len")));
    assertNotNull(
        span.getAttributes()
            .get(AttributeKey.longKey("statsig.gen_ai.server.time_to_first_token_ms")));
    assertNull(
        span.getAttributes().get(AttributeKey.doubleKey("gen_ai.server.time_to_first_token")));
  }

  @Test
  public void customAttributesAreSetAndTheWrapperAttributesWin() throws Throwable {
    Map<String, Object> custom = new LinkedHashMap<String, Object>();
    custom.put("app.team", "support");
    custom.put("gen_ai.request.model", "custom-model");
    custom.put("statsig.span.type", "custom");
    telemetry = newTelemetry(OpenAIWrapperConfig.builder().setCustomAttributes(custom).build());

    telemetry.trace(
        "chat gpt-4o",
        Collections.singletonMap("gen_ai.request.model", "gpt-4o"),
        () -> "ok",
        value -> Collections.<String, Object>emptyMap());

    SpanData span = spanExporter.getFinishedSpanItems().get(0);
    assertEquals("support", span.getAttributes().get(AttributeKey.stringKey("app.team")));
    assertEquals(
        "gpt-4o", span.getAttributes().get(AttributeKey.stringKey("gen_ai.request.model")));
    assertEquals("gen_ai", span.getAttributes().get(AttributeKey.stringKey("statsig.span.type")));
  }

  @Test
  public void failedCallIsMarkedAsAnErrorAndRethrown() {
    IllegalStateException error = new IllegalStateException("rate limited");
    traceFailing(error);

    SpanData span = spanExporter.getFinishedSpanItems().get(0);
    assertEquals(StatusCode.ERROR, span.getStatus().getStatusCode());
    assertNull(
        span.getAttributes()
            .get(AttributeKey.longKey("statsig.gen_ai.server.time_to_first_token_ms")));
    EventData exception = span.getEvents().get(0);
    assertEquals("exception", exception.getName());
    assertEquals(
        IllegalStateException.class.getName(),
        exception.getAttributes().get(AttributeKey.stringKey("exception.type")));
  }

  @Test
  public void failedCallRecordsOnlyTheExceptionTypeByDefault() {
    // A provider error can quote the request, as this one quotes the user's input.
    IllegalStateException error =
        new IllegalStateException("400: invalid prompt 'my card is 4242 4242 4242 4242'");
    traceFailing(error);

    assertOnlyTheExceptionType(spanExporter.getFinishedSpanItems().get(0), error);
  }

  @Test
  public void failedCallRecordsExceptionDetailsWhenCaptured() {
    telemetry =
        newTelemetry(
            OpenAIWrapperConfig.builder()
                .setCaptureOptions(
                    GenAICaptureOptions.builder().captureExceptionDetails(true).build())
                .build());
    IllegalStateException error =
        new IllegalStateException("400: invalid prompt 'my card is 4242 4242 4242 4242'");
    traceFailing(error);

    assertExceptionDetails(spanExporter.getFinishedSpanItems().get(0), error);
  }

  @Test
  public void captureAllRecordsExceptionDetails() {
    telemetry =
        newTelemetry(
            OpenAIWrapperConfig.builder()
                .setCaptureOptions(GenAICaptureOptions.builder().captureAll(true).build())
                .build());
    IllegalStateException error = new IllegalStateException("rate limited for ana@example.com");
    traceFailing(error);

    assertExceptionDetails(spanExporter.getFinishedSpanItems().get(0), error);
  }

  @Test
  public void messageCaptureAloneDoesNotRecordExceptionDetails() {
    telemetry =
        newTelemetry(
            OpenAIWrapperConfig.builder()
                .setCaptureOptions(
                    GenAICaptureOptions.builder()
                        .captureInputMessages(true)
                        .captureOutputMessages(true)
                        .captureSystemInstructions(true)
                        .captureToolDefinitions(true)
                        .build())
                .build());
    IllegalStateException error = new IllegalStateException("rate limited for ana@example.com");
    traceFailing(error);

    assertOnlyTheExceptionType(spanExporter.getFinishedSpanItems().get(0), error);
  }

  @Test
  public void failedAsyncCallRecordsOnlyTheExceptionTypeByDefault() throws Throwable {
    CompletableFuture<String> pending = new CompletableFuture<String>();
    CompletableFuture<String> result =
        telemetry.traceAsync(
            "chat gpt-4o",
            Collections.<String, Object>emptyMap(),
            () -> pending,
            value -> Collections.<String, Object>emptyMap());
    IllegalStateException error = new IllegalStateException("rate limited for ana@example.com");
    pending.completeExceptionally(error);

    try {
      result.join();
      fail("expected the call's exception");
    } catch (CompletionException e) {
      assertSame(error, e.getCause());
    }
    assertOnlyTheExceptionType(spanExporter.getFinishedSpanItems().get(0), error);
  }

  @Test
  public void resultAttributesThatFailDoNotHideTheResult() throws Throwable {
    String result =
        telemetry.trace(
            "chat gpt-4o",
            Collections.<String, Object>emptyMap(),
            () -> "ok",
            value -> {
              throw new IllegalArgumentException("unexpected response");
            });

    assertEquals("ok", result);
    SpanData span = onlySpan();
    assertEquals(StatusCode.OK, span.getStatus().getStatusCode());
  }

  private GenAITelemetry newTelemetry() {
    return newTelemetry(null);
  }

  private GenAITelemetry newTelemetry(OpenAIWrapperConfig config) {
    return new GenAITelemetry("test", config);
  }

  private SpanData onlySpan() {
    List<SpanData> spans = spanExporter.getFinishedSpanItems();
    assertEquals(1, spans.size());
    return spans.get(0);
  }

  private void traceFailing(Throwable error) {
    try {
      telemetry.trace(
          "chat gpt-4o",
          Collections.<String, Object>emptyMap(),
          () -> {
            throw error;
          },
          value -> Collections.<String, Object>emptyMap());
      fail("expected the call's exception");
    } catch (Throwable t) {
      assertSame(error, t);
    }
  }

  private String trace(String name) throws Throwable {
    return telemetry.trace(
        name,
        Collections.<String, Object>emptyMap(),
        () -> "ok",
        result -> Collections.<String, Object>emptyMap());
  }

  private void traceOrFail(String name) {
    try {
      trace(name);
    } catch (Throwable t) {
      throw new AssertionError(t);
    }
  }

  private static void resetOtelSingleton() throws Exception {
    Field instanceField = OtelSingleton.class.getDeclaredField("instance");
    instanceField.setAccessible(true);
    instanceField.set(null, null);
  }
}
