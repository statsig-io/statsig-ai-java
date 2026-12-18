package com.statsig.ai.trace;

import static com.statsig.ai.testutil.ExceptionAssertions.EXCEPTION_MESSAGE;
import static com.statsig.ai.testutil.ExceptionAssertions.EXCEPTION_TYPE;
import static com.statsig.ai.testutil.ExceptionAssertions.assertExceptionDetails;
import static com.statsig.ai.testutil.ExceptionAssertions.assertNowhere;
import static com.statsig.ai.testutil.ExceptionAssertions.assertOnlyTheExceptionType;
import static com.statsig.ai.testutil.ExceptionAssertions.exceptionEvent;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;

import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

public class SpanTelemetryExceptionTest {
  private InMemorySpanExporter exporter;
  private SdkTracerProvider tracerProvider;
  private List<Map<String, String>> events;

  @Before
  public void setUp() {
    exporter = InMemorySpanExporter.create();
    tracerProvider =
        SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(exporter)).build();
    events = new ArrayList<Map<String, String>>();
  }

  @After
  public void tearDown() {
    tracerProvider.shutdown().join(5, TimeUnit.SECONDS);
  }

  @Test
  public void failRecordsOnlyTheExceptionTypeByDefault() {
    IllegalArgumentException error = new IllegalArgumentException("no account for ana@example.com");

    SpanTelemetry telemetry = newTelemetry();
    telemetry.fail(error);
    telemetry.end();

    assertOnlyTheExceptionType(onlySpan(), onlyEvent(), error);
  }

  @Test
  public void fourArgumentConstructorRecordsOnlyTheExceptionType() {
    IllegalArgumentException error = new IllegalArgumentException("no account for ana@example.com");

    SpanTelemetry telemetry =
        new SpanTelemetry(
            tracerProvider.get("test").spanBuilder("call").startSpan(),
            "call",
            SpanTelemetry.DEFAULT_MAX_JSON_CHARS,
            (user, name, metadata) -> events.add(metadata));
    telemetry.fail(error);
    telemetry.end();

    assertOnlyTheExceptionType(onlySpan(), onlyEvent(), error);
  }

  @Test
  public void failRecordsTheMessageAndStackTraceWhenCaptured() {
    IllegalArgumentException error = new IllegalArgumentException("no account for ana@example.com");

    SpanTelemetry telemetry = newTelemetry(true);
    telemetry.fail(error);
    telemetry.end();

    assertExceptionDetails(onlySpan(), onlyEvent(), error);
  }

  @Test
  public void recordExceptionAloneDoesNotSetTheStatus() {
    IllegalStateException error = new IllegalStateException("retrying for ana@example.com");

    SpanTelemetry telemetry = newTelemetry();
    telemetry.recordException(error);
    telemetry.end();

    SpanData span = onlySpan();
    assertEquals(StatusCode.UNSET, span.getStatus().getStatusCode());
    assertEquals(
        Attributes.of(EXCEPTION_TYPE, IllegalStateException.class.getName()),
        exceptionEvent(span).getAttributes());
    assertEquals(IllegalStateException.class.getName(), onlyEvent().get("exception.type"));
    assertNowhere(span, onlyEvent(), "ana@example.com");
  }

  @Test
  public void defaultTypeIsNamedLikeRecordException() {
    // Span.recordException uses the canonical name, which differs from getName() for a nested
    // class. The default event names it the same way, and the metadata keeps getName().
    NestedException error = new NestedException("nested for ana@example.com");

    SpanTelemetry captured = newTelemetry(true);
    captured.fail(error);
    captured.end();
    SpanTelemetry typeOnly = newTelemetry();
    typeOnly.fail(error);
    typeOnly.end();

    List<SpanData> spans = exporter.getFinishedSpanItems();
    assertEquals(
        exceptionEvent(spans.get(0)).getAttributes().get(EXCEPTION_TYPE),
        exceptionEvent(spans.get(1)).getAttributes().get(EXCEPTION_TYPE));
    assertEquals(NestedException.class.getName(), events.get(1).get("exception.type"));
  }

  @Test
  public void anonymousExceptionTypeFallsBackToTheClassName() {
    RuntimeException error = new RuntimeException("anonymous for ana@example.com") {};

    SpanTelemetry telemetry = newTelemetry();
    telemetry.fail(error);
    telemetry.end();

    assertEquals(
        error.getClass().getName(), exceptionEvent(onlySpan()).getAttributes().get(EXCEPTION_TYPE));
    assertNowhere(onlySpan(), onlyEvent(), "ana@example.com");
  }

  @Test
  public void exceptionWithoutAMessageIsDescribedByItsTypeWhenCaptured() {
    IllegalStateException error = new IllegalStateException();

    SpanTelemetry captured = newTelemetry(true);
    captured.fail(error);
    captured.end();

    SpanData span = onlySpan();
    assertEquals(StatusCode.ERROR, span.getStatus().getStatusCode());
    assertEquals(error.toString(), span.getStatus().getDescription());
    assertNull(exceptionEvent(span).getAttributes().get(EXCEPTION_MESSAGE));
    assertEquals(error.toString(), onlyEvent().get("span.status_message"));
    assertFalse(onlyEvent().containsKey("exception.message"));
  }

  @Test
  public void failWithoutAnExceptionMarksTheSpanAsAnError() {
    SpanTelemetry telemetry = newTelemetry();
    telemetry.fail(null);
    telemetry.end();

    SpanData span = onlySpan();
    assertEquals(StatusCode.ERROR, span.getStatus().getStatusCode());
    assertNull(exceptionEvent(span));
    assertFalse(onlyEvent().containsKey("exception.type"));
  }

  private SpanTelemetry newTelemetry() {
    return newTelemetry(false);
  }

  private SpanTelemetry newTelemetry(boolean captureExceptionDetails) {
    return new SpanTelemetry(
        tracerProvider.get("test").spanBuilder("call").startSpan(),
        "call",
        SpanTelemetry.DEFAULT_MAX_JSON_CHARS,
        (user, name, metadata) -> events.add(metadata),
        captureExceptionDetails);
  }

  private SpanData onlySpan() {
    List<SpanData> spans = exporter.getFinishedSpanItems();
    assertEquals(1, spans.size());
    return spans.get(0);
  }

  private Map<String, String> onlyEvent() {
    assertEquals(1, events.size());
    return events.get(0);
  }

  private static final class NestedException extends RuntimeException {
    NestedException(String message) {
      super(message);
    }
  }
}
