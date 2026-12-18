package com.statsig.ai;

import com.statsig.DynamicConfig;
import com.statsig.ParameterStore;
import com.statsig.Statsig;
import com.statsig.StatsigOptions;
import com.statsig.StatsigUser;
import com.statsig.ai.agents.AgentConfig;
import com.statsig.ai.agents.AgentVersion;
import com.statsig.ai.internal.Utils;
import com.statsig.ai.trace.StatsigTraceConventions;
import com.statsig.ai.trace.singleton.OtelSingleton;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.sdk.common.CompletableResultCode;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

public final class StatsigAI {
  private static final Object LOCK = new Object();
  private static final String INVALID_SDK_KEY = "INVALID-KEY";
  private static volatile StatsigAI sharedInstance;

  private final Statsig statsigServer;
  // True when this AI instance created the Statsig core itself and must manage its lifecycle
  private final boolean managesCoreLifecycle;
  // for inline targeting depth limit
  private static final int MAX_DEPTH = 300;

  /**
   * Creates an instance that is not managed by the static shared singleton.
   *
   * <p>Use this constructor when you need to maintain multiple independent AI instances at the same
   * time. The caller is responsible for holding on to the returned object and invoking {@link
   * #initialize()}, {@link #shutdown()}, and {@link #flushEvents()} when appropriate.
   */
  public StatsigAI(StatsigInitConfig config) {
    Statsig statsig = null;
    boolean managesLifecycle = false;

    if (config instanceof StatsigInitConfig.CoreIndependent) {
      StatsigInitConfig.CoreIndependent standalone = (StatsigInitConfig.CoreIndependent) config;
      if (standalone.getStatsigOptions() == null) {
        statsig = new Statsig(standalone.getSdkKey());
      } else {
        statsig = new Statsig(standalone.getSdkKey(), standalone.getStatsigOptions());
      }
      managesLifecycle = true;
    } else if (config instanceof StatsigInitConfig.CoreAttached) {
      StatsigInitConfig.CoreAttached integrated = (StatsigInitConfig.CoreAttached) config;
      statsig = integrated.getStatsigCoreInstance();
      managesLifecycle = false;
    } else {
      System.err.println("[StatsigAI] Invalid config provided; Statsig core not created.");
    }

    this.statsigServer = statsig;
    this.managesCoreLifecycle = managesLifecycle;
  }

  /**
   * Creates the shared singleton instance and initializes it if necessary.
   *
   * <p>This mirrors the Java core SDK pattern: call once during application startup, then fetch it
   * later with {@link #shared()} for convenience. Projects that prefer explicit multi-instance
   * management can skip this and directly use the public constructor above.
   *
   * <p>Like the Node SDK, when a shared instance already exists it's kept: this logs a warning and
   * returns an invalid instance, which has a Statsig core that's never initialized and makes no
   * network calls. Call {@link #removeSharedInstance()} first to create another one.
   */
  public static CompletableFuture<StatsigAI> newShared(StatsigInitConfig config) {
    synchronized (LOCK) {
      if (sharedInstance != null) {
        System.err.println(
            "[StatsigAI] Shared instance has been created, call removeSharedInstance() if you want"
                + " to create another one. Returning an invalid instance.");
        return CompletableFuture.completedFuture(createInvalidInstance());
      }
      StatsigAI instance = new StatsigAI(config);
      sharedInstance = instance;
      return instance.initialize().thenApply(ignored -> instance);
    }
  }

  /**
   * Clears the shared instance, so {@link #newShared} can create another one. The removed instance
   * isn't shut down; call {@link #shutdown()} on it first if it's no longer needed.
   */
  public static void removeSharedInstance() {
    synchronized (LOCK) {
      sharedInstance = null;
    }
  }

  private static StatsigAI createInvalidInstance() {
    StatsigOptions options = new StatsigOptions.Builder().setDisableNetwork(true).build();
    return new StatsigAI(StatsigInitConfig.coreIndependent(INVALID_SDK_KEY, options));
  }

  /** Returns {@code true} when {@link #shared()} will return a non-null value. */
  public static boolean hasShared() {
    return sharedInstance != null;
  }

  /**
   * Returns the shared singleton instance, if one has been created.
   *
   * <p>Callers that want to support both singleton and multi-instance flows should use this method
   * for the singleton path, and fall back to composing their own instance otherwise.
   */
  public static StatsigAI shared() {
    StatsigAI instance = sharedInstance;
    if (instance == null) {
      System.err.println(
          "[StatsigAI] No shared instance has been created yet. "
              + "Call newShared() before using it.");
      return null;
    }
    return instance;
  }

  public CompletableFuture<Void> initialize() {
    if (managesCoreLifecycle && statsigServer != null) {
      return statsigServer.initialize();
    }
    return CompletableFuture.completedFuture(null);
  }

  /**
   * Shuts down the Statsig core (when this instance created it) and flushes pending trace spans.
   * The tracer provider itself is left running.
   */
  public CompletableFuture<Void> shutdown() {
    CompletableFuture<Void> core =
        managesCoreLifecycle && statsigServer != null
            ? statsigServer.shutdown()
            : CompletableFuture.completedFuture(null);
    return CompletableFuture.allOf(core, flushTraces());
  }

  /**
   * Flushes the Statsig core's events (when this instance created the core) and pending trace
   * spans, so eval grades and the traces they reference are sent together.
   */
  public CompletableFuture<Void> flushEvents() {
    CompletableFuture<Void> core =
        managesCoreLifecycle && statsigServer != null
            ? statsigServer.flushEvents()
            : CompletableFuture.completedFuture(null);
    return CompletableFuture.allOf(core, flushTraces());
  }

  private static CompletableFuture<Void> flushTraces() {
    CompletableFuture<Void> future = new CompletableFuture<>();
    CompletableResultCode result = OtelSingleton.flushInstance();
    result.whenComplete(
        () -> {
          if (!result.isSuccess()) {
            System.err.println("[StatsigAI] Failed to flush trace spans.");
          }
          future.complete(null);
        });
    return future;
  }

  public Prompt getPrompt(StatsigUser user, String promptName) {
    String targetingParamStoreName = resolvePromptTargetingRules(user, promptName);
    String targetPromptName = targetingParamStoreName.split(":")[1];
    return Prompt.makePrompt(statsigServer, user, targetPromptName);
  }

  // ------------------------------------------------------------
  // Agents
  // ------------------------------------------------------------

  /**
   * Returns the agent's live and candidate versions for {@code user}, from the {@code
   * agent:<agentName>} parameter store.
   *
   * <p>The store's {@code live} value and {@code candidates} list name each version's DAG dynamic
   * config, whose {@code root} value names its root prompt's dynamic config. A missing value is
   * read as an empty string or an empty list, as in the Node SDK, so an unknown agent has a live
   * version with an empty root prompt and no candidates.
   */
  public AgentConfig getAgentConfig(StatsigUser user, String agentName) {
    ParameterStore store = statsigServer.getParameterStore(user, "agent:" + agentName);

    String liveDAGConfigID = store.getString("live", "");
    AgentVersion live = new AgentVersion(getRootConfig(user, liveDAGConfigID), true);

    Object[] candidateDAGConfigIDs = store.getArray("candidates", new String[0]);
    AgentVersion[] candidates = new AgentVersion[candidateDAGConfigIDs.length];
    for (int i = 0; i < candidateDAGConfigIDs.length; i++) {
      String candidateID = String.valueOf(candidateDAGConfigIDs[i]);
      candidates[i] = new AgentVersion(getRootConfig(user, candidateID), false);
    }

    return new AgentConfig(agentName, live, candidates);
  }

  private DynamicConfig getRootConfig(StatsigUser user, String dagConfigID) {
    DynamicConfig dagConfig = statsigServer.getDynamicConfig(user, dagConfigID);
    return statsigServer.getDynamicConfig(user, dagConfig.getString("root", ""));
  }

  // ------------------------------------------------------------
  // Eval Grade Logging
  // ------------------------------------------------------------

  /**
   * Logs a {@code statsig::eval_result} event for a prompt version.
   *
   * <p>The grade is joined to a trace through {@code trace_id} / {@code span_id}: those set on
   * {@code evalGradeData} win, otherwise the active span's IDs are used.
   *
   * <p>The event is logged through the Statsig SDK. It isn't a span, so an OpenTelemetry collector
   * doesn't see it. The reasoning and every metadata entry on {@code evalGradeData} are sent
   * exactly as given: leave out text you don't want stored in Statsig.
   */
  public void logEvalGrade(
      StatsigUser user,
      PromptVersion promptVersion,
      double score,
      String graderName,
      AIEvalGradeData evalGradeData) {
    if (!Utils.isValidScore(score)) {
      System.err.println("[StatsigAI] Invalid score provided; skipping eval grade logging.");
      return;
    }
    AIEvalGradeData evalData = evalGradeData != null ? evalGradeData : new AIEvalGradeData();

    String activityID = evalData.getActivityID();
    StatsigUser eventUser =
        isSet(activityID)
            ? withCustomID(user, StatsigTraceConventions.ATTR_ACTIVITY_ID, activityID)
            : user;

    String traceID = evalData.getTraceID();
    String spanID = evalData.getSpanID();
    if (!isSet(traceID) && !isSet(spanID)) {
      SpanContext spanContext = Span.current().getSpanContext();
      if (spanContext.isValid()) {
        traceID = spanContext.getTraceId();
        spanID = spanContext.getSpanId();
      }
    }

    String promptName = promptVersion.getPromptName();
    String sessionID = evalData.getSessionID();
    Map<String, String> metadata = new HashMap<>();
    metadata.put("score", String.valueOf(score));
    metadata.put("session_id", sessionID != null ? sessionID : "");
    metadata.put("version_name", promptVersion.getName());
    metadata.put("version_id", promptVersion.getId());
    metadata.put("grader_name", graderName);
    metadata.put("ai_config_name", promptName);
    metadata.put("is_live", String.valueOf(promptVersion.isLiveForUser()));
    metadata.put("source", "sdk");
    if (isSet(traceID)) {
      metadata.put("trace_id", traceID);
    }
    if (isSet(spanID)) {
      metadata.put("span_id", spanID);
    }
    if (isSet(evalData.getReasoning())) {
      metadata.put("reasoning", evalData.getReasoning());
    }
    if (evalData.getMetadata() != null) {
      for (Map.Entry<String, String> entry : evalData.getMetadata().entrySet()) {
        if (entry.getKey() != null && entry.getValue() != null) {
          metadata.put(entry.getKey(), entry.getValue());
        }
      }
    }
    this.statsigServer.logEvent(eventUser, "statsig::eval_result", promptName, metadata);
  }

  // ------------------------------------------------------------
  // Helper methods
  // ------------------------------------------------------------

  private static boolean isSet(String value) {
    return value != null && !value.isEmpty();
  }

  // StatsigUser is immutable, so the caller's user is copied rather than modified.
  private static StatsigUser withCustomID(StatsigUser user, String idType, String id) {
    Map<String, String> customIDs = new HashMap<>();
    if (user.getCustomIDs() != null) {
      customIDs.putAll(user.getCustomIDs());
    }
    customIDs.put(idType, id);
    return new StatsigUser.Builder()
        .setUserID(user.getUserID())
        .setCustomIDs(customIDs)
        .setEmail(user.getEmail())
        .setIp(user.getIp())
        .setLocale(user.getLocale())
        .setAppVersion(user.getAppVersion())
        .setUserAgent(user.getUserAgent())
        .setCountry(user.getCountry())
        .setPrivateAttributes(user.getPrivateAttributes())
        .setCustom(user.getCustom())
        .build();
  }

  private String resolvePromptTargetingRules(StatsigUser user, String promptName) {
    String baseParamStoreName = "prompt:" + promptName;
    String currentParamStoreName = baseParamStoreName;

    ParameterStore currentParamStore = statsigServer.getParameterStore(user, currentParamStoreName);
    String nextParamStoreName = currentParamStore.getString("prompt_targeting_rules", "");

    int depth = 0;

    while (nextParamStoreName != null
        && !nextParamStoreName.isEmpty()
        && !nextParamStoreName.equals(currentParamStoreName)
        && depth < MAX_DEPTH) {
      ParameterStore nextParamStore = statsigServer.getParameterStore(user, nextParamStoreName);
      String possibleNextParamStoreName = nextParamStore.getString("prompt_targeting_rules", "");

      if (possibleNextParamStoreName == null
          || possibleNextParamStoreName.isEmpty()
          || possibleNextParamStoreName.equals(nextParamStoreName)) {
        currentParamStoreName = nextParamStoreName;
        break;
      }

      currentParamStoreName = nextParamStoreName;
      nextParamStoreName = possibleNextParamStoreName;

      depth++;
    }

    if (depth >= MAX_DEPTH) {
      System.err.printf(
          "[StatsigAI] Max targeting depth (%d) reached while resolving prompt: %s. "
              + "Possible circular reference starting from \"%s\".%n",
          MAX_DEPTH, promptName, baseParamStoreName);
      currentParamStoreName = baseParamStoreName;
    }

    return currentParamStoreName;
  }

  /**
   * Returns the underlying Statsig core instance for advanced integrations (e.g. telemetry).
   *
   * <p>May be {@code null} if initialization failed or an invalid config was provided.
   */
  public Statsig getStatsig() {
    return this.statsigServer;
  }
}
