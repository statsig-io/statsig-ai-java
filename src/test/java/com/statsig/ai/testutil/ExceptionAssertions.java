package com.statsig.ai.testutil;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.sdk.trace.data.EventData;
import io.opentelemetry.sdk.trace.data.SpanData;

/** Checks what a failed span records about the exception. */
public final class ExceptionAssertions {
  public static final AttributeKey<String> EXCEPTION_TYPE =
      AttributeKey.stringKey("exception.type");
  public static final AttributeKey<String> EXCEPTION_MESSAGE =
      AttributeKey.stringKey("exception.message");
  public static final AttributeKey<String> EXCEPTION_STACKTRACE =
      AttributeKey.stringKey("exception.stacktrace");

  private ExceptionAssertions() {}

  /** The span's {@code exception} event, or null when it has none. */
  public static EventData exceptionEvent(SpanData span) {
    for (EventData event : span.getEvents()) {
      if (event.getName().equals("exception")) {
        return event;
      }
    }
    return null;
  }

  /**
   * Asserts the span is ERROR with no description, its {@code exception} event holds only {@code
   * exception.type}, and {@code message} appears nowhere in the span.
   */
  public static void assertOnlyTheExceptionType(SpanData span, Throwable error) {
    assertEquals(StatusCode.ERROR, span.getStatus().getStatusCode());
    assertEquals("", span.getStatus().getDescription());
    EventData event = exceptionEvent(span);
    assertNotNull("exception event", event);
    assertEquals(
        Attributes.of(EXCEPTION_TYPE, error.getClass().getCanonicalName()), event.getAttributes());
    assertNowhere(span, error.getMessage());
  }

  /**
   * Asserts the span's status description and its {@code exception} event hold the exception's
   * message, and the {@code exception} event its stack trace.
   */
  public static void assertExceptionDetails(SpanData span, Throwable error) {
    assertEquals(StatusCode.ERROR, span.getStatus().getStatusCode());
    assertEquals(error.getMessage(), span.getStatus().getDescription());
    EventData event = exceptionEvent(span);
    assertNotNull("exception event", event);
    assertEquals(error.getClass().getCanonicalName(), event.getAttributes().get(EXCEPTION_TYPE));
    assertEquals(error.getMessage(), event.getAttributes().get(EXCEPTION_MESSAGE));
    String stackTrace = event.getAttributes().get(EXCEPTION_STACKTRACE);
    assertNotNull("exception.stacktrace", stackTrace);
    assertTrue(stackTrace, stackTrace.contains(error.getMessage()));
  }

  /** Asserts {@code text} is in no attribute, event attribute or status of the span. */
  public static void assertNowhere(SpanData span, String text) {
    assertFalse(
        span.getStatus().getDescription(), span.getStatus().getDescription().contains(text));
    span.getAttributes().forEach((key, value) -> assertNotIn(text, key, value));
    for (EventData event : span.getEvents()) {
      event.getAttributes().forEach((key, value) -> assertNotIn(text, key, value));
    }
  }

  private static void assertNotIn(String text, Object key, Object value) {
    assertFalse(key + " holds " + value, String.valueOf(value).contains(text));
  }
}
