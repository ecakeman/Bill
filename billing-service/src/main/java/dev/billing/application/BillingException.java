package dev.billing.application;

public class BillingException extends RuntimeException {
  private final int status;
  private final String code;

  public BillingException(int status, String code, String message) {
    super(message);
    this.status = status;
    this.code = code;
  }

  public int status() {
    return status;
  }

  public String code() {
    return code;
  }

  public static BillingException missing(String resource) {
    return new BillingException(404, "NOT_FOUND", resource + " not found");
  }

  public static BillingException conflict(String message) {
    return new BillingException(409, "STATE_CONFLICT", message);
  }

  public static BillingException invalid(String message) {
    return new BillingException(422, "BUSINESS_RULE", message);
  }

  public static BillingException inconsistent(String message) {
    return new BillingException(500, "DATA_INCONSISTENCY", message);
  }
}
