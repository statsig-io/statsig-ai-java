package com.statsig.ai.trace;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.trace.*;
import java.lang.reflect.Array;
import java.util.*;

/**
 * Wraps an OTEL Span with attribute helpers, JSON truncation and exception handling. Model call
 * spans and {@link GenAISpans} spans record their attributes, status and errors through it, on the
 * span only, so they reach Statsig only through the OpenTelemetry exporter. A collector you run can
 * then remove or mask them first.
 *
 * <p>Like the Node SDK, strings, booleans and numbers are recorded as they are, and anything else,
 * including lists and arrays, as JSON.
 *
 * <p>Exception messages and stack traces can hold user input, so by default a failed span records
 * only the exception's type. See {@link #SpanTelemetry(Span, int, boolean)}.
 */
public final class SpanTelemetry {

  public static final int DEFAULT_MAX_JSON_CHARS = 40_000;

  /** Milliseconds from the span's start to the first token or response. */
  public static final String ATTR_TIME_TO_FIRST_TOKEN_MS =
      "statsig.gen_ai.server.time_to_first_token_ms";

  private static final String EXCEPTION_EVENT_NAME = "exception";
  private static final AttributeKey<String> EXCEPTION_TYPE =
      AttributeKey.stringKey("exception.type");

  private final Span span;
  private final int maxJsonChars;
  private final boolean captureExceptionDetails;
  private final long startNano = System.nanoTime();

  private boolean ended = false;

  /** Like {@link #SpanTelemetry(Span, int, boolean)}, recording only the type of an exception. */
  public SpanTelemetry(Span span, int maxJsonChars) {
    this(span, maxJsonChars, false);
  }

  /**
   * Wraps {@code span}.
   *
   * @param maxJsonChars the length after which JSON attributes are truncated
   * @param captureExceptionDetails whether {@link #recordException} and {@link #fail} record an
   *     exception's message and stack trace, as well as its type. Exception text can hold user
   *     input, such as a provider error that quotes the request, so leave it false unless you've
   *     opted in.
   */
  public SpanTelemetry(Span span, int maxJsonChars, boolean captureExceptionDetails) {
    this.span = Objects.requireNonNull(span);
    this.maxJsonChars = Math.max(0, maxJsonChars);
    this.captureExceptionDetails = captureExceptionDetails;
  }

  public Span getSpan() {
    return span;
  }

  // ----------------------------------------------------------------------
  // Attribute setters
  // ----------------------------------------------------------------------

  public void setAttribute(String key, Object value) {
    if (key == null || value == null) return;

    if (value instanceof String) {
      String s = (String) value;
      span.setAttribute(key, s);
      return;
    }

    if (value instanceof Boolean) {
      Boolean b = (Boolean) value;
      span.setAttribute(key, b);
      return;
    }

    if (value instanceof Number) {
      Number n = (Number) value;
      if (n instanceof Double || n instanceof Float) {
        span.setAttribute(key, n.doubleValue());
      } else {
        span.setAttribute(key, n.longValue());
      }
      return;
    }

    setJsonAttribute(key, value);
  }

  /** Sets each entry with {@link #setAttribute}. Null values are skipped. */
  public void setAttributes(Map<String, ?> attributes) {
    if (attributes == null) return;
    for (Map.Entry<String, ?> entry : attributes.entrySet()) {
      setAttribute(entry.getKey(), entry.getValue());
    }
  }

  /**
   * Records {@code value} as JSON, truncated after the max JSON length, and its full length as
   * {@code <key>_len}.
   */
  public void setJsonAttribute(String key, Object value) {
    if (key == null) return;

    String json = safeStringify(value);
    boolean truncated = json.length() > maxJsonChars;

    String rendered = truncated ? json.substring(0, maxJsonChars) + "…(truncated)" : json;

    span.setAttribute(key, rendered);
    span.setAttribute(key + "_len", (long) json.length());
  }

  // ----------------------------------------------------------------------
  // Status & errors
  // ----------------------------------------------------------------------

  public void setStatus(StatusCode code) {
    setStatus(code, null);
  }

  public void setStatus(StatusCode code, String message) {
    if (code == null) return;

    if (message == null) {
      span.setStatus(code);
    } else {
      span.setStatus(code, message);
    }
  }

  /**
   * Adds an {@code exception} event to the span. By default it holds only {@code exception.type}.
   * With exception details captured, it's {@link Span#recordException}'s event, which also holds
   * the message and stack trace.
   */
  public void recordException(Throwable error) {
    if (error == null) return;

    if (captureExceptionDetails) {
      span.recordException(error);
    } else {
      // The type only, named the way Span.recordException names it.
      String canonicalName = error.getClass().getCanonicalName();
      String type = canonicalName != null ? canonicalName : error.getClass().getName();
      span.addEvent(EXCEPTION_EVENT_NAME, Attributes.of(EXCEPTION_TYPE, type));
    }
  }

  /**
   * Records {@code error} with {@link #recordException} and marks the span ERROR. By default the
   * status has no description. With exception details captured, its description is the exception's
   * message.
   */
  public void fail(Throwable error) {
    recordException(error);
    String msg = null;
    if (captureExceptionDetails && error != null) {
      msg = error.getMessage() != null ? error.getMessage() : error.toString();
    }
    setStatus(StatusCode.ERROR, msg);
  }

  // ----------------------------------------------------------------------
  // Timing
  // ----------------------------------------------------------------------

  /** Records the milliseconds since the span started as {@link #ATTR_TIME_TO_FIRST_TOKEN_MS}. */
  public void recordTimeToFirstToken() {
    setAttribute(ATTR_TIME_TO_FIRST_TOKEN_MS, elapsedMillis());
  }

  private long elapsedMillis() {
    return Math.round((System.nanoTime() - startNano) / 1_000_000.0);
  }

  // ----------------------------------------------------------------------
  // End
  // ----------------------------------------------------------------------

  /** Ends the span. Does nothing when the span has already ended. */
  public void end() {
    if (ended) return;
    ended = true;

    span.end();
  }

  // ----------------------------------------------------------------------
  // Helpers
  // ----------------------------------------------------------------------

  private static String safeStringify(Object v) {
    try {
      return JsonStringifier.stringify(v);
    } catch (Throwable t) {
      return String.valueOf(v);
    }
  }

  // ----------------------------------------------------------------------
  // JSON Stringifier (Java 8 safe)
  // ----------------------------------------------------------------------

  private static final class JsonStringifier {
    private static final int MAX_DEPTH = 8;

    static String stringify(Object v) {
      StringBuilder sb = new StringBuilder();
      IdentityHashMap<Object, Boolean> seen = new IdentityHashMap<Object, Boolean>();
      write(v, sb, 0, seen);
      return sb.toString();
    }

    private static void write(
        Object v, StringBuilder sb, int depth, IdentityHashMap<Object, Boolean> seen) {

      if (v == null) {
        sb.append("null");
        return;
      }

      if (depth > MAX_DEPTH) {
        sb.append("\"[[max_depth_exceeded]]\"");
        return;
      }

      if (v instanceof String) {
        escape(sb, (String) v);
        return;
      }

      if (v instanceof Number || v instanceof Boolean) {
        sb.append(String.valueOf(v));
        return;
      }

      if (v instanceof Map) {
        if (seen.put(v, Boolean.TRUE) != null) {
          sb.append("\"[[circular]]\"");
          return;
        }

        sb.append('{');
        boolean first = true;
        Map<?, ?> map = (Map<?, ?>) v;

        for (Map.Entry<?, ?> e : map.entrySet()) {
          if (!first) sb.append(',');
          first = false;

          escape(sb, String.valueOf(e.getKey()));
          sb.append(':');
          write(e.getValue(), sb, depth + 1, seen);
        }

        sb.append('}');
        seen.remove(v);
        return;
      }

      if (v instanceof Iterable) {
        if (seen.put(v, Boolean.TRUE) != null) {
          sb.append("\"[[circular]]\"");
          return;
        }

        sb.append('[');
        boolean first = true;
        for (Object e : (Iterable<?>) v) {
          if (!first) sb.append(',');
          first = false;
          write(e, sb, depth + 1, seen);
        }
        sb.append(']');
        seen.remove(v);
        return;
      }

      if (v.getClass().isArray()) {
        int len = Array.getLength(v);
        sb.append('[');
        for (int i = 0; i < len; i++) {
          if (i > 0) sb.append(',');
          write(Array.get(v, i), sb, depth + 1, seen);
        }
        sb.append(']');
        return;
      }

      escape(sb, String.valueOf(v));
    }

    private static void escape(StringBuilder sb, String s) {
      sb.append('"');
      for (int i = 0; i < s.length(); i++) {
        char c = s.charAt(i);
        switch (c) {
          case '"':
            sb.append("\\\"");
            break;
          case '\\':
            sb.append("\\\\");
            break;
          case '\b':
            sb.append("\\b");
            break;
          case '\f':
            sb.append("\\f");
            break;
          case '\n':
            sb.append("\\n");
            break;
          case '\r':
            sb.append("\\r");
            break;
          case '\t':
            sb.append("\\t");
            break;
          default:
            if (c < 0x20) {
              sb.append(String.format("\\u%04x", (int) c));
            } else {
              sb.append(c);
            }
            break;
        }
      }
      sb.append('"');
    }
  }
}
