package com.statsig.ai.trace;

import com.statsig.Statsig;
import com.statsig.StatsigUser;
import com.statsig.ai.StatsigAI;
import com.statsig.ai.trace.singleton.OtelSingleton;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.trace.*;
import io.opentelemetry.context.Context;
import java.lang.reflect.Array;
import java.util.*;

/**
 * Wraps an OTEL Span with attribute helpers, JSON truncation, exception handling, metadata
 * aggregation, and Statsig event logging. Model call spans and {@link GenAISpans} spans each log
 * one {@code statsig::gen_ai} event through it when they end.
 *
 * <p>Like the Node SDK, strings, booleans and numbers are recorded as they are, and anything else,
 * including lists and arrays, as JSON.
 *
 * <p>Exception messages and stack traces can hold user input, so by default a failed span records
 * only the exception's type. See {@link #SpanTelemetry(Span, String, int, SpanEventLogger,
 * boolean)}.
 */
public final class SpanTelemetry {

  public static final int DEFAULT_MAX_JSON_CHARS = 40_000;

  /** The user ID {@code statsig::gen_ai} events are logged with. */
  public static final String GEN_AI_EVENT_USER_ID = "statsig-ai-openai-wrapper";

  private static final String EVENT_USER_CUSTOM_ID_SERVICE = "service";
  private static final String EVENT_USER_CUSTOM_ID_VERSION = "version";
  private static final String EVENT_USER_CUSTOM_ID_ENVIRONMENT = "environment";

  /** Milliseconds from the span's start to the first token or response. */
  public static final String ATTR_TIME_TO_FIRST_TOKEN_MS =
      "statsig.gen_ai.server.time_to_first_token_ms";

  private static final String EXCEPTION_EVENT_NAME = "exception";
  private static final AttributeKey<String> EXCEPTION_TYPE =
      AttributeKey.stringKey("exception.type");

  private final Span span;
  private final String spanName;
  private final int maxJsonChars;
  private final boolean captureExceptionDetails;
  private final long startNano = System.nanoTime();
  private final SpanEventLogger eventLogger;
  // The tracer's service name, version and environment, from Otel.initialize, when the span starts.
  private final StatsigResourceAttributes resources = OtelSingleton.getResourceAttributesStatic();

  private final Map<String, String> metadata = new HashMap<String, String>();
  private boolean ended = false;

  /**
   * Like {@link #SpanTelemetry(Span, String, int, SpanEventLogger, boolean)}, recording only the
   * type of an exception.
   */
  public SpanTelemetry(Span span, String spanName, int maxJsonChars, SpanEventLogger logger) {
    this(span, spanName, maxJsonChars, logger, false);
  }

  /**
   * Wraps {@code span}, which logs its {@code statsig::gen_ai} event with {@code logger} when it
   * ends.
   *
   * @param captureExceptionDetails whether {@link #recordException} and {@link #fail} record an
   *     exception's message and stack trace, as well as its type. Exception text can hold user
   *     input, such as a provider error that quotes the request, so leave it false unless you've
   *     opted in.
   */
  public SpanTelemetry(
      Span span,
      String spanName,
      int maxJsonChars,
      SpanEventLogger logger,
      boolean captureExceptionDetails) {
    this.span = Objects.requireNonNull(span);
    this.spanName = Objects.requireNonNull(spanName);
    this.maxJsonChars = Math.max(0, maxJsonChars);
    this.captureExceptionDetails = captureExceptionDetails;
    this.eventLogger = logger == null ? SpanEventLogger.noop() : logger;

    metadata.put("span.name", spanName);

    SpanContext ctx = span.getSpanContext();
    metadata.put("span.trace_id", ctx.getTraceId());
    metadata.put("span.span_id", ctx.getSpanId());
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
      metadata.put(key, s);
      return;
    }

    if (value instanceof Boolean) {
      Boolean b = (Boolean) value;
      span.setAttribute(key, b);
      metadata.put(key, b.toString());
      return;
    }

    if (value instanceof Number) {
      Number n = (Number) value;
      if (n instanceof Double || n instanceof Float) {
        span.setAttribute(key, n.doubleValue());
      } else {
        span.setAttribute(key, n.longValue());
      }
      metadata.put(key, n.toString());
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
    metadata.put(key, rendered);

    span.setAttribute(key + "_len", (long) json.length());
    metadata.put(key + "_len", String.valueOf(json.length()));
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

    metadata.put("span.status_code", code.name());
    metadata.put("span.status_code_value", String.valueOf(code.ordinal()));
    if (message != null) metadata.put("span.status_message", message);
  }

  /**
   * Adds an {@code exception} event to the span, and {@code exception.type} to the {@code
   * statsig::gen_ai} event. By default the span event holds only {@code exception.type}. With
   * exception details captured, it's {@link Span#recordException}'s event, which also holds the
   * message and stack trace, and the {@code statsig::gen_ai} event gets {@code exception.message}.
   */
  public void recordException(Throwable error) {
    if (error == null) return;

    if (captureExceptionDetails) {
      span.recordException(error);
      if (error.getMessage() != null) metadata.put("exception.message", error.getMessage());
    } else {
      // The type only, named the way Span.recordException names it.
      String canonicalName = error.getClass().getCanonicalName();
      String type = canonicalName != null ? canonicalName : error.getClass().getName();
      span.addEvent(EXCEPTION_EVENT_NAME, Attributes.of(EXCEPTION_TYPE, type));
    }
    metadata.put("exception.type", error.getClass().getName());
  }

  /**
   * Records {@code error} with {@link #recordException} and marks the span ERROR. By default the
   * status has no description. With exception details captured, its description is the exception's
   * message, also recorded as {@code span.status_message} on the {@code statsig::gen_ai} event.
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

  /**
   * Ends the span and logs its {@code statsig::gen_ai} event, with the activity ID from the current
   * context. The event metadata has the span's attributes and status, and its {@code duration} in
   * milliseconds. Does nothing when the span has already ended.
   */
  public void end() {
    end(Context.current());
  }

  /**
   * Ends the span and logs its {@code statsig::gen_ai} event, with the activity ID from the Statsig
   * context in {@code ctx}, for spans that end on another thread. Does nothing when the span has
   * already ended.
   */
  public void end(Context ctx) {
    if (ended) return;
    ended = true;

    span.end();

    Map<String, String> eventMetadata = new HashMap<String, String>(metadata);
    eventMetadata.put("duration", String.valueOf(elapsedMillis()));
    eventLogger.log(
        eventUser(resources, ctx), spanName, Collections.unmodifiableMap(eventMetadata));
  }

  /**
   * The user a {@code statsig::gen_ai} event is logged with: {@link #GEN_AI_EVENT_USER_ID}, with
   * custom IDs {@code service}, {@code version} and {@code environment} (from the tracer's resource
   * attributes) and {@code statsig.activity_id} (from the Statsig context in {@code ctx}), each
   * only when it's set.
   */
  static StatsigUser eventUser(StatsigResourceAttributes resources, Context ctx) {
    Map<String, String> customIDs = new LinkedHashMap<String, String>();
    putIfSet(customIDs, EVENT_USER_CUSTOM_ID_SERVICE, resources.getService());
    putIfSet(customIDs, EVENT_USER_CUSTOM_ID_VERSION, resources.getVersion());
    putIfSet(customIDs, EVENT_USER_CUSTOM_ID_ENVIRONMENT, resources.getEnvironment());
    StatsigContextItem statsigContext = StatsigContextUtils.getActiveStatsigContext(ctx);
    if (statsigContext != null && statsigContext.getActivityID() != null) {
      customIDs.put(StatsigTraceConventions.ATTR_ACTIVITY_ID, statsigContext.getActivityID());
    }
    StatsigUser.Builder user = new StatsigUser.Builder().setUserID(GEN_AI_EVENT_USER_ID);
    if (!customIDs.isEmpty()) {
      user.setCustomIDs(customIDs);
    }
    return user.build();
  }

  // ----------------------------------------------------------------------
  // Helpers
  // ----------------------------------------------------------------------

  private static void putIfSet(Map<String, String> map, String key, String value) {
    if (value != null && !value.isEmpty()) {
      map.put(key, value);
    }
  }

  private static String safeStringify(Object v) {
    try {
      return JsonStringifier.stringify(v);
    } catch (Throwable t) {
      return String.valueOf(v);
    }
  }

  // ----------------------------------------------------------------------
  // Statsig event logger
  // ----------------------------------------------------------------------

  public interface SpanEventLogger {
    /**
     * Logs a span's {@code statsig::gen_ai} event.
     *
     * @param user the event user: {@code statsig-ai-openai-wrapper}, with the tracer's service
     *     name, version and environment and the activity ID as custom IDs when they're set
     * @param name the span name
     * @param metadata the span's attributes and status, and its {@code duration} in milliseconds
     */
    void log(StatsigUser user, String name, Map<String, String> metadata);

    static SpanEventLogger noop() {
      return new SpanEventLogger() {
        public void log(StatsigUser u, String n, Map<String, String> m) {}
      };
    }
  }

  public static SpanEventLogger statsigEventLogger() {
    return StatsigEventLogger.INSTANCE;
  }

  private static final class StatsigEventLogger implements SpanEventLogger {
    static final StatsigEventLogger INSTANCE = new StatsigEventLogger();

    private static final String EVENT_NAME = "statsig::gen_ai";

    private volatile boolean warned = false;

    public void log(StatsigUser user, String spanName, Map<String, String> metadata) {
      Statsig statsig = getStatsig();
      if (statsig == null) {
        warnOnce();
        return;
      }
      statsig.logEvent(user, EVENT_NAME, spanName, metadata);
    }

    private Statsig getStatsig() {
      if (!StatsigAI.hasShared()) return null;
      StatsigAI ai = StatsigAI.shared();
      return ai == null ? null : ai.getStatsig();
    }

    private void warnOnce() {
      if (warned) return;
      synchronized (this) {
        if (warned) return;
        warned = true;
        System.err.println("[StatsigAI] No shared StatsigAI instance. Call StatsigAI.newShared().");
      }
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
