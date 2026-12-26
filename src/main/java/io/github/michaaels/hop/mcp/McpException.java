package io.github.michaaels.hop.mcp;

import java.io.IOException;

/** A safe, typed error contract for expected MCP operation failures. */
final class McpException extends IOException {
  private final String code;
  private final String category;
  private final boolean retryable;

  private McpException(String code, String category, String message, boolean retryable) {
    super(message);
    this.code = code;
    this.category = category;
    this.retryable = retryable;
  }

  static McpException precondition(String code, String message, boolean retryable) {
    return new McpException(code, "PRECONDITION_FAILED", message, retryable);
  }

  static McpException conflict(String code, String message) {
    return new McpException(code, "CONFLICT", message, false);
  }

  static McpException validation(String code, String message) {
    return new McpException(code, "VALIDATION", message, false);
  }

  static McpException timeout(String code, String message) {
    return new McpException(code, "TIMEOUT", message, true);
  }

  static McpException authorization(String code, String message) {
    return new McpException(code, "AUTHORIZATION", message, false);
  }

  static McpException execution(String code, String message) {
    return new McpException(code, "EXECUTION", message, false);
  }

  static McpException security(String code, String message) {
    return new McpException(code, "SECURITY", message, false);
  }

  /** The same failure with more to tell. */
  McpException with(String more) {
    McpException result = new McpException(code, category, getMessage() + " " + more, retryable);
    result.initCause(this);
    return result;
  }

  String code() {
    return code;
  }

  String category() {
    return category;
  }

  boolean retryable() {
    return retryable;
  }
}
