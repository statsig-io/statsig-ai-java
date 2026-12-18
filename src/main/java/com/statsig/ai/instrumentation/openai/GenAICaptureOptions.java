package com.statsig.ai.instrumentation.openai;

/**
 * Controls which message content model call spans capture. Messages usually hold user input and
 * model output, so by default none is captured.
 *
 * <ul>
 *   <li>{@code captureInputMessages}: {@code gen_ai.input.messages}
 *   <li>{@code captureOutputMessages}: {@code gen_ai.output.messages}
 *   <li>{@code captureSystemInstructions}: the system instructions
 *   <li>{@code captureToolDefinitions}: {@code gen_ai.tool.definitions}
 *   <li>{@code captureExceptionDetails}: the message and stack trace of an exception the call
 *       throws. Without it, a failed call's span records only the exception's type.
 *   <li>{@code captureAll}: all five
 * </ul>
 */
public final class GenAICaptureOptions {
  private final boolean captureAll;
  private final boolean captureInputMessages;
  private final boolean captureOutputMessages;
  private final boolean captureSystemInstructions;
  private final boolean captureToolDefinitions;
  private final boolean captureExceptionDetails;

  private GenAICaptureOptions(Builder builder) {
    this.captureAll = builder.captureAll;
    this.captureInputMessages = builder.captureInputMessages;
    this.captureOutputMessages = builder.captureOutputMessages;
    this.captureSystemInstructions = builder.captureSystemInstructions;
    this.captureToolDefinitions = builder.captureToolDefinitions;
    this.captureExceptionDetails = builder.captureExceptionDetails;
  }

  public boolean captureAll() {
    return captureAll;
  }

  public boolean captureInputMessages() {
    return captureAll || captureInputMessages;
  }

  public boolean captureOutputMessages() {
    return captureAll || captureOutputMessages;
  }

  public boolean captureSystemInstructions() {
    return captureAll || captureSystemInstructions;
  }

  public boolean captureToolDefinitions() {
    return captureAll || captureToolDefinitions;
  }

  /**
   * Whether a failed call's span records the exception's message and stack trace: as the status
   * description, in the span's {@code exception} event, and as {@code exception.message} and {@code
   * span.status_message} on its {@code statsig::gen_ai} event. Otherwise it records only {@code
   * exception.type}. A provider's error message can quote the request, so this is off unless you
   * set it or {@code captureAll}.
   */
  public boolean captureExceptionDetails() {
    return captureAll || captureExceptionDetails;
  }

  public static Builder builder() {
    return new Builder();
  }

  public static final class Builder {
    private boolean captureAll = false;
    private boolean captureInputMessages = false;
    private boolean captureOutputMessages = false;
    private boolean captureSystemInstructions = false;
    private boolean captureToolDefinitions = false;
    private boolean captureExceptionDetails = false;

    public Builder captureAll(boolean value) {
      this.captureAll = value;
      return this;
    }

    public Builder captureInputMessages(boolean value) {
      this.captureInputMessages = value;
      return this;
    }

    public Builder captureOutputMessages(boolean value) {
      this.captureOutputMessages = value;
      return this;
    }

    public Builder captureSystemInstructions(boolean value) {
      this.captureSystemInstructions = value;
      return this;
    }

    public Builder captureToolDefinitions(boolean value) {
      this.captureToolDefinitions = value;
      return this;
    }

    /** Sets whether a failed call's span records the exception's message and stack trace. */
    public Builder captureExceptionDetails(boolean value) {
      this.captureExceptionDetails = value;
      return this;
    }

    public GenAICaptureOptions build() {
      return new GenAICaptureOptions(this);
    }
  }
}
