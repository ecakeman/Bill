package dev.billing.customer.api;

import dev.billing.customer.application.CustomerService.CustomerNotFoundException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice
public class CustomerErrors {
  private static final Logger log = LoggerFactory.getLogger(CustomerErrors.class);

  @ExceptionHandler(CustomerNotFoundException.class)
  @ResponseStatus(HttpStatus.NOT_FOUND)
  public ErrorResponse notFound(CustomerNotFoundException ex) {
    return new ErrorResponse(new ApiError("CUSTOMER_NOT_FOUND", ex.getMessage()));
  }

  @ExceptionHandler(Exception.class)
  @ResponseStatus(HttpStatus.INTERNAL_SERVER_ERROR)
  public ErrorResponse unexpected(Exception ex) {
    log.error("Customer request failed", ex);
    return new ErrorResponse(new ApiError("INTERNAL_ERROR", "Customer request failed"));
  }

  public record ApiError(String code, String message) {}

  public record ErrorResponse(ApiError error) {}
}
