# Statsig AI Java SDK

This module builds on top of the Statsig Java Core SDK to make working with prompt experiments and AI telemetry easier on the JVM. It exposes helpers to fetch prompt definitions, run user-targeted prompt logic, record evaluation grades, and (soon) instrument OpenAI client calls for tracing.

## Installation

The SDK is on Maven Central as [`com.statsig:ai-java`](https://central.sonatype.com/artifact/com.statsig/ai-java). Replace `VERSION` with the latest version.

Gradle:

```kotlin
implementation("com.statsig:ai-java:VERSION")
```

Maven:

```xml
<dependency>
  <groupId>com.statsig</groupId>
  <artifactId>ai-java</artifactId>
  <version>VERSION</version>
</dependency>
```

It brings in the Statsig Java Core SDK (`com.statsig:javacore`), OpenTelemetry and the OpenAI Java SDK. The Anthropic and Google Gen AI SDKs are optional: add them to your app only if you use `AnthropicWrapper` or `GeminiWrapper`.

The SDK requires Java 8+.

## Quick start

```java
import com.statsig.StatsigOptions;
import com.statsig.StatsigUser;
import com.statsig.ai.StatsigAI;
import com.statsig.ai.StatsigInitConfig;
import com.statsig.ai.Prompt;

StatsigOptions options =
    new StatsigOptions.Builder()
        .build();

StatsigAI ai =
    StatsigAI.newShared(
            StatsigInitConfig.coreIndependent("your-server-sdk-key", options))
        .join();

StatsigUser user = new StatsigUser.Builder().setUserID("whd").build();
Prompt prompt = ai.getPrompt(user, "support_prompt");
String systemMessage = prompt.getLive().getWorkflowBody().get("value").toString();
```

`newShared` keeps an existing shared instance: a second call logs a warning and returns an invalid instance that makes no network calls. To create another shared instance, call `StatsigAI.removeSharedInstance()` first. It doesn't shut the old instance down.

### Logging grades from your code

`logEvalGrade(user, promptVersion, score, graderName, data)` logs a grade as a `statsig::eval_result` event through the Statsig SDK, not as a span, so an OpenTelemetry collector doesn't see it. It sends the `AIEvalGradeData`'s reasoning and every metadata entry exactly as you set them. Leave out text you don't want stored in Statsig, such as a judge's reasoning that quotes the user's message.

```java
AIEvalGradeData data = new AIEvalGradeData("session-123");
data.setMetadata(Collections.singletonMap("judge_model", "gpt-5-mini"));

ai.logEvalGrade(
    user,
    prompt.getLive(),
    /* score */ 0.9,
    /* grader */ "auto_rater",
    data);
```

### Agent configs

`getAgentConfig` returns an agent's live version and its candidates for a user, from the agent's `agent:<name>` parameter store. Each version is a DAG of prompts, and `getRoot()` returns its root prompt as a `PromptVersion`. The live version's root prompt is live for the user, and the candidates' aren't, so `logEvalGrade` records the right `is_live`.

```java
import com.statsig.ai.agents.AgentConfig;
import com.statsig.ai.agents.AgentVersion;

AgentConfig agent = ai.getAgentConfig(user, "support_agent");
PromptVersion root = agent.getLive().getRoot();
String model = root.getModel("gpt-4o-mini");

for (AgentVersion candidate : agent.getCandidates()) {
  System.out.println(candidate.getRoot().getName());
}
```

For an agent that doesn't exist, the live version's root prompt is empty and there are no candidates.

## Instrumentation (early preview)

The package `com.statsig.ai.instrumentation` will eventually host ready-to-use wrappers for popular AI SDKs. The first entry point, `OpenAIWrapper.wrap`, records these OpenAI calls as OpenTelemetry spans, on both the blocking and the async client:

| Call | Operation |
| --- | --- |
| `chat().completions().create(...)` and `createStreaming(...)` | `chat` |
| `completions().create(...)` and `createStreaming(...)` | `text_completion` |
| `embeddings().create(...)` | `embeddings` |
| `images().generate(...)` | `generate_content` |
| `responses().create(...)` and `createStreaming(...)`, including structured outputs | `generate_content` |

A streaming call's span records the time to the first chunk, rebuilds the response from the chunks, and ends when you've read the stream to the end or closed it. An async call's span ends when its future completes. Other calls are passed through untraced.

Spans have the same names and attributes as the Node SDK's: the span is named `<operation> <model>`, such as `chat gpt-4o`, with `gen_ai.operation.name`, `gen_ai.provider.name`, the request settings, token usage, and `statsig.gen_ai.server.time_to_first_token_ms`. Messages use the [OpenTelemetry GenAI format](https://opentelemetry.io/docs/specs/semconv/gen-ai/gen-ai-spans/), `{role, parts}`.

```java
import com.openai.client.OpenAIClient;
import com.openai.client.OpenAIClientAsync;
import com.openai.client.okhttp.OpenAIOkHttpClient;
import com.openai.client.okhttp.OpenAIOkHttpClientAsync;
import com.statsig.ai.instrumentation.openai.OpenAIWrapper;

OpenAIClient rawClient = OpenAIOkHttpClient.fromEnv();
OpenAIClient wrapped = OpenAIWrapper.wrap(rawClient);

// Async: wrap an OpenAIClientAsync, or call wrapped.async().
OpenAIClientAsync wrappedAsync = OpenAIWrapper.wrap(OpenAIOkHttpClientAsync.fromEnv());
```

### Gemini

`GeminiWrapper.wrap` traces `models.generateContent(...)` and `generateContentStream(...)` calls from the [Google Gen AI Java SDK](https://github.com/googleapis/java-genai), with `gen_ai.provider.name` `gcp.gen_ai`. It takes the same `OpenAIWrapperConfig` as `OpenAIWrapper` (see "Capturing message content" below), so message content is captured only when you opt in. Thinking tokens count toward output tokens, and cached input tokens come from `cachedContentTokenCount`. A streaming call's span joins the chunks into one response.

The Java `Client` and its `models` are final classes, so they can't be wrapped in place. `wrap` returns a `GeminiModels` with the same `generateContent` and `generateContentStream` methods: call those instead of `client.models`. `generateContentStream` returns a `GeminiResponseStream`, which you iterate and close like a `ResponseStream`. `async()` traces `client.async.models` the same way, and `getModels()` returns `client.models` for other calls.

The Gen AI SDK isn't a dependency of this SDK, so add `com.google.genai:google-genai` to your app to use it.

```java
import com.google.genai.Client;
import com.google.genai.types.GenerateContentResponse;
import com.statsig.ai.instrumentation.gemini.GeminiModels;
import com.statsig.ai.instrumentation.gemini.GeminiWrapper;

GeminiModels gemini = GeminiWrapper.wrap(new Client());
GenerateContentResponse response = gemini.generateContent("gemini-2.5-flash", input, null);
```

### Capturing message content

Messages usually hold user input and model output, so by default spans don't record them. To record them, pass an `OpenAIWrapperConfig` with `GenAICaptureOptions`:

| Option | Records |
| --- | --- |
| `captureInputMessages` | `gen_ai.input.messages` |
| `captureOutputMessages` | `gen_ai.output.messages` |
| `captureSystemInstructions` | `gen_ai.system_instructions` |
| `captureToolDefinitions` | `gen_ai.tool.definitions` |
| `captureExceptionDetails` | the message and stack trace of an exception the call throws |
| `captureAll` | all five |

```java
import com.statsig.ai.instrumentation.openai.GenAICaptureOptions;
import com.statsig.ai.instrumentation.openai.OpenAIWrapperConfig;
import java.util.Collections;

OpenAIClient wrapped =
    OpenAIWrapper.wrap(
        rawClient,
        OpenAIWrapperConfig.builder()
            .setCaptureOptions(
                GenAICaptureOptions.builder()
                    .captureInputMessages(true)
                    .captureOutputMessages(true)
                    .build())
            .setCustomAttributes(Collections.singletonMap("app.team", "support"))
            .build());
```

When a call throws, its span is marked ERROR and gets an `exception` event that records `exception.type` (the exception's class). Exception messages can hold user input too: a provider's error can quote the request. So by default that's all: the status has no description, and the span records no message or stack trace. With `captureExceptionDetails` (or `captureAll`) on, the status description is the exception's message, and the `exception` event also holds `exception.message` and `exception.stacktrace`. Workflow and tool spans have their own option, `setCaptureExceptionDetails` (see [Workflow and tool spans](#workflow-and-tool-spans)).

`setCustomAttributes` adds your own attributes to every model call span; the wrapper's attributes win when a key is the same. JSON attributes, such as the messages, are truncated after `setMaxJsonChars` characters (40,000 by default), and `<key>_len` records each one's full length.

Model call spans and `GenAISpans` spans reach Statsig only as OpenTelemetry spans, through the exporter that `Otel.initialize` sets up. If you send them through your own OpenTelemetry collector (see [Tracing](#tracing)), the collector can remove or mask message content before Statsig receives it. Earlier versions also logged a `statsig::gen_ai` event through the Statsig SDK for every span, with the span's attributes. That event is no longer logged.

### Anthropic

`AnthropicWrapper.wrap` records `messages().create(...)` and `createStreaming(...)` calls from the [Anthropic Java SDK](https://github.com/anthropics/anthropic-sdk-java) the same way, with `gen_ai.provider.name` `anthropic`, on the blocking and the async client. It takes the same `OpenAIWrapperConfig`, so message content is captured only when you opt in. Cache reads and writes count toward input tokens, and cache reads are also recorded as `statsig.gen_ai.usage.input_cached_tokens`. A streaming call's span rebuilds the final message from the stream's events.

The Anthropic SDK isn't a dependency of this SDK, so add `com.anthropic:anthropic-java` to your app to use it.

```java
import com.anthropic.client.AnthropicClient;
import com.anthropic.client.okhttp.AnthropicOkHttpClient;
import com.statsig.ai.instrumentation.anthropic.AnthropicWrapper;

AnthropicClient anthropic = AnthropicWrapper.wrap(AnthropicOkHttpClient.fromEnv());
```

### Tagging calls with a prompt version

Run the code that sends a prompt inside `prompt.withLive(...)`, or `prompt.withVersion(version, ...)` for a Candidate. Model call spans from `OpenAIWrapper` inside it get `statsig.llm.prompt_name`, `statsig.llm.prompt_version` and `statsig.llm.prompt_version_id`, which Statsig uses to attribute online eval grades to a version. Both also put the prompt's user in context, like `withStatsigUserContext`.

```java
import com.openai.models.chat.completions.ChatCompletion;
import com.openai.models.chat.completions.ChatCompletionCreateParams;
import com.statsig.ai.PromptVersion;

Prompt prompt = ai.getPrompt(user, "support_bot");
PromptVersion live = prompt.getLive();

// openai is a client from OpenAIWrapper.wrap.
ChatCompletion completion =
    prompt.withLive(
        () ->
            openai
                .chat()
                .completions()
                .create(
                    ChatCompletionCreateParams.builder()
                        .model(live.getModel())
                        .addUserMessage(input)
                        .build()));

// Try a Candidate on the same input.
PromptVersion candidate = prompt.getCandidates()[0];
ChatCompletion candidateCompletion =
    prompt.withVersion(
        candidate,
        () ->
            openai
                .chat()
                .completions()
                .create(
                    ChatCompletionCreateParams.builder()
                        .model(candidate.getModel())
                        .addUserMessage(input)
                        .build()));
```

An inner `withVersion` replaces the outer version. `prompt.withContext(...)` sets only the prompt name and the user, for code that runs before a version is chosen, and keeps any version already in context.

### Rendering prompts

`getPromptMessages` renders a version's messages with your template variables, using [Mustache](https://mustache.github.io/mustache.5.html) like the Node SDK. Values aren't HTML-escaped, sections and loops work, and a missing variable renders as an empty string. `getValue(key, fallback)` reads any other value from the version, and returns the fallback when the value is missing or a different type.

Template variables should be strings, numbers, booleans, maps and lists. Templates read map keys and list or array indexes, but not the fields or methods of other objects: `{{user.name}}` renders the `name` key when `user` is a `Map`, and renders empty when `user` is any other object. Convert such objects to maps before rendering.

```java
import com.statsig.ai.PromptMessage;
import java.util.Collections;
import java.util.List;

List<PromptMessage> messages =
    prompt.withLive(
        () -> {
          List<PromptMessage> rendered =
              live.getPromptMessages(Collections.singletonMap("input", input));
          // Pass rendered.get(i).getRole() and getContent() to your model client.
          return rendered;
        });
```

Inside `withLive` or `withVersion` for the same version, rendering can record the variables as `statsig.llm.prompt_template_variables`, so the request can be re-run on another version. Template variables usually hold user input, so they follow input capture. Model call spans get them only when `captureInputMessages` (or `captureAll`) is set. A workflow span from `wrap` or `startWorkflow` gets them when a wrapped model call inside it has input capture on. Tool spans never get them. `Eval` record and scorer spans always get them, since they hold dataset inputs. Rendering a different version inside the scope records nothing.

To record them on a workflow span or leave them off whatever the capture options, set `setCaptureTemplateVariables(true)` or `(false)` on its options. The `startWorkflow` and `startWorkflowCallable` overloads that take a name use the default options, so use the ones that take `WrapOptions`.

```java
import static com.statsig.ai.trace.GenAISpans.startWorkflow;

import com.statsig.ai.trace.options.WrapOptions;

String answer =
    prompt.withLive(
        () ->
            startWorkflow(
                WrapOptions.workflow("support_turn").setCaptureTemplateVariables(true).build(),
                () -> runAgent(live.getPromptMessages(Collections.singletonMap("input", input)))));
```

## Tracing

`Otel.initialize` sets up a tracer provider that exports spans to Statsig.

```java
import com.statsig.ai.trace.Otel;
import com.statsig.ai.trace.options.InitializeTracingOptions;
import com.statsig.ai.trace.options.StatsigOTLPTraceExporterOptions;

Otel.initialize(
    InitializeTracingOptions.builder()
        .setExporterOptions(new StatsigOTLPTraceExporterOptions("your-server-sdk-key"))
        .setServiceName("support-bot")
        .setVersion("1.4.0")
        .setEnvironment("production")
        .build());
```

- `setServiceName` and `setVersion` are recorded on the tracer provider's resource as `service.name` and `service.version`. Without a service name, the `OTEL_SERVICE_NAME` environment variable is used, then `SERVICE_NAME`.
- The tracer provider isn't registered as the global OpenTelemetry, so it doesn't replace your app's own. To export spans from other instrumentation that uses `GlobalOpenTelemetry` too, call `setEnableGlobalTraceProviderRegistration(true)`.
- To export to your own OpenTelemetry collector instead of straight to Statsig, pass its address as the second argument: `new StatsigOTLPTraceExporterOptions("your-server-sdk-key", "https://otel-collector.internal:4318")`. `/v1/traces` is appended to it. The collector can then remove or mask span attributes, such as message content, before it forwards the spans to Statsig.

The context helpers below are static methods on `com.statsig.ai.trace.StatsigContextUtils`. Each one runs a `Supplier` and returns its result, or runs a `Runnable`. The overloads that take a `Context` return the new context instead, for code that manages its own scopes.

### Statsig context

Run code inside `withStatsigContext(user, activityID, ...)` to attribute the model calls it makes. Model call spans from `OpenAIWrapper` get `statsig.user_id` and `statsig.custom_ids` (the user's custom IDs as JSON). The activity ID is added to the custom IDs as `statsig.activity_id`. Pass a null user when there's only an activity ID.

```java
import static com.statsig.ai.trace.StatsigContextUtils.withStatsigContext;

ChatCompletion completion =
    withStatsigContext(user, "conversation-123", () -> openai.chat().completions().create(params));
```

To tag every span with the user, not only model calls, run the code inside `withStatsigUserContext(user, ...)`. The span processor that `Otel.initialize` installs adds `statsig.user_id` and `statsig.custom_ids` to each span started inside it. `Prompt.withLive(...)`, `Prompt.withVersion(...)` and `Prompt.withContext(...)` do the same for the prompt's user.

### Marking the environment

The `environment` option of `InitializeTracingOptions` is recorded on the resource as `deployment.environment.name` and `env`. To tag only some spans, for example evals running in the same process as production code, run that code inside `withStatsigEnvironment`. Spans started inside it get a `statsig.environment` attribute, which overrides the resource value for those spans.

Use `production` for live traffic. `eval` and `online_eval_judge` are reserved for spans Statsig generates.

```java
import static com.statsig.ai.trace.StatsigContextUtils.withStatsigEnvironment;

withStatsigEnvironment("staging_canary", () -> handleRequest(request));
```

### Workflow and tool spans

`GenAISpans.wrap` records a span each time the wrapped code runs, so the model calls it makes appear as its children in the trace. Use an `invoke_workflow` span for an agent turn and an `execute_tool` span for each tool call. Build the options with `WrapOptions.workflow(name)` or `WrapOptions.tool(name)`. `setUser` and `setActivityID` run the span in a Statsig context, like `withStatsigContext`, and `setAttribute` adds your own attributes. On a workflow, `setCaptureTemplateVariables` decides whether it records the variables of a prompt rendered inside it (see [Rendering prompts](#rendering-prompts)). `setCaptureExceptionDetails` decides whether the span records the message and stack trace of an exception its code throws.

```java
import static com.statsig.ai.trace.GenAISpans.wrap;

import com.statsig.ai.trace.options.WrapOptions;
import java.util.List;
import java.util.function.Function;
import java.util.function.Supplier;

Function<String, List<Doc>> searchDocs =
    wrap(
        WrapOptions.tool("search_docs").setToolType("retrieval").build(),
        (String query) -> docIndex.search(query));

Supplier<ChatCompletion> supportTurn =
    wrap(
        WrapOptions.workflow("support_turn").setUser(user).setActivityID(conversationID).build(),
        () -> {
          List<Doc> docs = searchDocs.apply(input);
          return openai.chat().completions().create(buildParams(docs, input));
        });

ChatCompletion completion = prompt.withLive(supportTurn);
```

`wrap` takes a `Supplier`, `Function` or `Runnable` and returns the same type. `wrapCallable` takes a `Callable` and re-throws its checked exceptions unchanged. Each call records one span with `statsig.span.type=gen_ai`, `statsig.span.gen_ai.type` (`workflow` or `tool`), the name as `statsig.gen_ai.workflow.name` or `statsig.gen_ai.tool.name`, and the tool type as `gen_ai.tool.type`. Like model call spans, it gets the user, environment and prompt version from the context. A span whose code throws is marked ERROR, and the exception is re-thrown. Like a model call span, it records only `exception.type` unless you set `setCaptureExceptionDetails(true)`: your exceptions' messages can hold end-user input or identifiers (see [Capturing message content](#capturing-message-content) for what each records). When the code returns a `CompletableFuture`, the span ends when the future completes, and `wrap` returns a future that completes with the same result after the span has ended, so you can `join()` it and then flush. Other `CompletionStage` types are returned as they are.

`startWorkflow` runs its body right away in a workflow span, and returns the result. `startWorkflowCallable` does the same for a `Callable`.

```java
import static com.statsig.ai.trace.GenAISpans.startWorkflow;

String answer = startWorkflow("support_turn", () -> runAgent(input));

startWorkflow(
    WrapOptions.workflow("nightly_digest").setUser(user).setAttribute("digest.size", 20).build(),
    () -> sendDigest(user));
```

`statsig.span.llm_root=1` marks the span that stands for a whole LLM interaction:

- A model call from `OpenAIWrapper` is the root when there's no workflow around it, including inside a tool span on its own.
- A model call inside a workflow span from `wrap` isn't, since the workflow stands for the whole turn. The `wrap` workflow span isn't marked either.
- `startWorkflow` marks its own span as the root, and the model calls inside it aren't.

### Joining a Statsig eval trace

A workflow eval sends each dataset row to your endpoint as a POST request. To show your agent's tool and model calls under the eval row in the trace drawer, run the handler inside `withIncomingTraceContext`. It reads the W3C `traceparent` and `tracestate` request headers, so spans started inside it become children of the eval row's span. Pass the headers as a `Map<String, String>` (names are matched case-insensitively) or as a header getter such as a servlet request's `getHeader`. If there's no valid `traceparent`, the handler runs as usual.

```java
import static com.statsig.ai.trace.StatsigContextUtils.withIncomingTraceContext;

// Servlet
@Override
protected void doPost(HttpServletRequest request, HttpServletResponse response)
    throws IOException {
  String input = request.getReader().lines().collect(Collectors.joining("\n"));
  String output = withIncomingTraceContext(request::getHeader, () -> runAgent(input));
  response.getWriter().write(output);
}

// Spring
@PostMapping("/agent")
public AgentResponse agent(@RequestHeader HttpHeaders headers, @RequestBody AgentRequest body) {
  return withIncomingTraceContext(headers::getFirst, () -> runAgent(body));
}
```

If your server already uses OpenTelemetry HTTP instrumentation, such as the OpenTelemetry Java agent, its spans join the trace on their own. The helper keeps the current span when it's already in the incoming trace, so using both is safe.

What Statsig sends: workflow eval requests carry `Content-Type: application/json`, the headers you configured for the workflow, and two headers of their own. `traceparent` names the eval row's root span, and `x-statsig-eval-run` holds the eval run ID. A header you configure with the same name wins, matched case-insensitively. Test Connection doesn't send either header.

Spans from your endpoint get your app's environment, so eval requests land with your production traces, where online evals can grade them. To keep them out, check for `x-statsig-eval-run` and run the handler inside `withStatsigEnvironment("eval", ...)`. You can use the same check to skip side effects.

```java
import static com.statsig.ai.trace.StatsigContextUtils.withIncomingTraceContext;
import static com.statsig.ai.trace.StatsigContextUtils.withStatsigEnvironment;

@PostMapping("/agent")
public AgentResponse agent(@RequestHeader HttpHeaders headers, @RequestBody AgentRequest body) {
  return withIncomingTraceContext(
      headers::getFirst,
      () ->
          headers.getFirst("x-statsig-eval-run") != null
              ? withStatsigEnvironment("eval", () -> runAgent(body))
              : runAgent(body));
}
```

## Offline evals

`Eval` runs a task on each record of a dataset, scores each output, and sends the results to Statsig as a new run of an eval. Create the eval in the Statsig console first. Sending needs a Statsig Console API key, from the `STATSIG_API_KEY` environment variable or `apiKey(...)`.

```java
import com.openai.client.OpenAIClient;
import com.openai.client.okhttp.OpenAIOkHttpClient;
import com.openai.models.chat.completions.ChatCompletion;
import com.openai.models.chat.completions.ChatCompletionCreateParams;
import com.statsig.ai.evals.Eval;
import com.statsig.ai.evals.EvalDataRecord;
import com.statsig.ai.evals.EvalResult;
import com.statsig.ai.evals.EvalResultRecord;
import com.statsig.ai.instrumentation.openai.OpenAIWrapper;
import java.util.Arrays;
import java.util.List;

OpenAIClient openai = OpenAIWrapper.wrap(OpenAIOkHttpClient.fromEnv());

// Input, expected output, and an optional category.
List<EvalDataRecord<String, String>> data =
    Arrays.asList(
        EvalDataRecord.of("What is 2 + 2?", "4", "math"),
        EvalDataRecord.of("What is the capital of France?", "Paris", "geography"));

EvalResult<String, String, String> result =
    Eval.builder("trivia_bot", data)
        .task(
            (input, hooks) -> {
              String model = hooks.getParameter("model");
              ChatCompletion completion =
                  openai
                      .chat()
                      .completions()
                      .create(
                          ChatCompletionCreateParams.builder()
                              .model(model)
                              .addSystemMessage("Reply with only the answer.")
                              .addUserMessage(input)
                              .build());
              completion
                  .usage()
                  .ifPresent(
                      usage -> hooks.reportTokens(usage.promptTokens(), usage.completionTokens()));
              return completion.choices().get(0).message().content().orElse("");
            })
        .scorer(args -> args.getOutput().trim().equalsIgnoreCase(args.getExpected()))
        .parameter("model", "gpt-4o-mini")
        .evalRunName("gpt-4o-mini baseline")
        .build()
        .run();

for (EvalResultRecord<String, String, String> record : result.getResults()) {
  System.out.println(record.getInput() + " -> " + record.getOutput() + " " + record.getScores());
}
```

- A scorer returns a `Number`, a `Boolean` (true is 1, false is 0), or a `ScoreWithMetadata` to attach notes such as a judge's reasoning. Anything else, or a throw, scores 0 and logs a warning.
- `scorer(args -> ...)` names the scorer `Grader`. Add more with `scorer(name, ...)` or `scorers(map)`.
- If the task throws, the record is an error: every score is 0, `getOutput()` is null, Statsig gets `[Error]` as the output, and `result.isError()` is true.
- Use `asyncTask(...)` for a task that returns a `CompletableFuture`, and `runAsync()` to get the results as a `CompletableFuture`.
- Records run concurrently, and so do a record's scorers. Each run uses a pool of min(32, processors + 4) threads unless you pass `executor(...)`.
- `summaryScores(results -> ...)` adds run-level scores, such as a pass rate.
- Inputs, outputs, expected values, parameters and metadata values that aren't strings are sent as JSON. If the results can't be sent, `run()` logs a warning and still returns them.
- `sendContent(false)` sends only scores and IDs, without the inputs, outputs, expected values and scorer metadata. See [Sending only scores](#sending-only-scores).

### Eval traces

Tasks and scorers run with the Statsig environment `eval`, so spans started inside them, such as model calls through `OpenAIWrapper`, get `statsig.environment=eval` and stay out of your production traces. This holds whether or not tracing is on.

When tracing is initialized with `Otel.initialize`, each record also gets its own trace:

- The root is a workflow span named after the eval, marked `statsig.span.llm_root=1`, with `statsig.eval.name`, `statsig.eval.record_index` and, when set, `statsig.eval.run_name`. It starts a new trace even when the eval runs inside another span, and ends when the record's task and scorers are done. A task that throws marks it ERROR, with the exception's message and stack trace: record and scorer spans set `setCaptureExceptionDetails(true)`, since they run on your dataset and the results sent to Statsig don't say why a task failed.
- Model calls the task makes through `OpenAIWrapper` are its children.
- Each scorer runs in a child workflow span named after the scorer, with `statsig.eval.scorer_name`.

`getTraceID()` and `getSpanID()` on each `EvalResultRecord` return the record's trace and root span, and are sent to Statsig with the scores. Without tracing they're null. The eval flushes the spans before it sends the results, waiting up to 30 seconds. If the flush fails or times out, it logs a warning and sends the results anyway.

If an async task hands work to threads of its own, pass the context along so that work joins the record's trace, for example with `Context.current().wrap(executor)`:

```java
import io.opentelemetry.context.Context;

Eval.builder("trivia_bot", data)
    .asyncTask(
        (input, hooks) ->
            CompletableFuture.supplyAsync(
                () -> askModel(input), Context.current().wrap(modelExecutor)))
```

### Latency and tokens

`Eval` times each record's task, from the call until its output is ready (for `asyncTask(...)`, until its `CompletableFuture` completes), and sends that with the result as `latencyMs`. Scorers aren't part of it.

The runner can't see your model calls, so the task reports its tokens with `hooks.reportTokens(inputTokens, outputTokens)`, as in the example above. Each call adds to the record's totals, so a task that makes several model calls can report each one, or its total once. It's safe to call from any thread. The totals are sent as `inputTokens` and `outputTokens`.

The run page shows a Latency column, and a Tokens column when the task reported tokens. Neither is graded. Each `EvalResultRecord` also has them, from `getLatencyMs()`, `getInputTokens()` and `getOutputTokens()`. A record whose task fails sends neither, and a record whose task never calls `reportTokens` sends no tokens. `reportTokens` ignores a call with a negative count, and logs a warning.

## Running evals on a Statsig dataset

Pass `StatsigDataset.of(name, toRecord)` to `Eval.builder(...)` to run on an eval dataset from the console. `toRecord` says which columns hold the input and the expected value. The run names the dataset and each result keeps its dataset row ID, so the Eval page compares runs on the dataset row by row.

```java
import com.statsig.ai.evals.Eval;
import com.statsig.ai.evals.EvalDataRecord;
import com.statsig.ai.evals.StatsigDataset;

Eval.builder(
        "support_bot_quality",
        StatsigDataset.of(
            "support_cases",
            row ->
                EvalDataRecord.of(
                    row.getColumns().get("question"),
                    row.getColumns().get("answer"),
                    row.getGroups())))
    .task((input, hooks) -> answer(input))
    .scorer(args -> args.getOutput().equals(args.getExpected()))
    .build()
    .run();
```

- The rows load when the eval runs, with the eval's API key. If they can't be loaded, `run()` throws and `runAsync()` completes exceptionally.
- To send your own records for a dataset instead, call `dataset(name)` and give each record the ID of its dataset row with `withRowID(...)`. When the eval names a dataset, every record needs a different row ID, or the run fails before any task runs.

## Sending only scores

`Eval` sends each record's input, output and expected value with its scores, plus the metadata your scorers return, so the run page can show them. Call `sendContent(false)` to send only scores and IDs. Input and output are then sent as empty strings, and expected values and scorer metadata are left out. `run()` still returns the full results.

```java
Eval.builder(
        "support_bot_quality",
        StatsigDataset.of(
            "support_cases",
            row ->
                EvalDataRecord.of(
                    row.getColumns().get("question"), row.getColumns().get("answer"))))
    .task((input, hooks) -> answer(input))
    .scorer(args -> args.getOutput().equals(args.getExpected()))
    .sendContent(false)
    .build()
    .run();
```

Scores, categories, row IDs, trace and span IDs, latency, token counts, the error flag, the run name, the dataset, parameters and summary scores are still sent. The run page still shows scores, category groups and latency, and two runs sent this way on the same dataset still compare row by row. A run sent without content doesn't line up row by row with one sent with content, because rows are matched on their input and expected value. With tracing initialized, record and scorer spans still go through your OpenTelemetry pipeline, where your collector can scrub them.

## Development

- Format & lint: `./gradlew spotlessApply`
- Tests: `./gradlew test`
- Local publish: `./gradlew publishToMavenLocal -PsignAllPublications=false` installs the jar, sources and javadoc jars in `~/.m2`. Releases are signed and published to Maven Central by the Publish workflow.

The test suite boots a lightweight mock server, so expect a few Statsig shutdown warnings in the console. They are harmless.

Contributions and feedback are welcome—please file issues or PRs with reproducible steps.
