package dev.billing.api;

import dev.billing.application.BillingException;
import jakarta.validation.ConstraintViolationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingRequestValueException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

@RestControllerAdvice
public class ApiErrors {
  private static final Logger log = LoggerFactory.getLogger(ApiErrors.class);

  public record Error(String code, String message) {}

  public record Failure(Error error) {}

  @ExceptionHandler(BillingException.class)
  ResponseEntity<Failure> business(BillingException ex) {
    if (ex.status() >= 500 && "DATA_INCONSISTENCY".equals(ex.code())) {
      log.error("Inconsistent billing data", ex);
    }
    return response(ex.status(), ex.code(), ex.getMessage());
  }

  @ExceptionHandler({
    MethodArgumentNotValidException.class,
    MissingRequestValueException.class,
    HttpMessageNotReadableException.class,
    ConstraintViolationException.class,
    MethodArgumentTypeMismatchException.class
  })
  ResponseEntity<Failure> invalid(Exception ex) {
    return response(400, "INVALID_REQUEST", "Check request fields, dates and required headers");
  }

  @ExceptionHandler({ConcurrencyFailureException.class, DuplicateKeyException.class})
  ResponseEntity<Failure> conflict(Exception ex) {
    return response(
        409, "CONCURRENT_REQUEST", "Concurrent request; retry with the same Idempotency-Key");
  }

  @ExceptionHandler(DataIntegrityViolationException.class)
  ResponseEntity<Failure> inconsistent(DataIntegrityViolationException ex) {
    log.error("Billing database integrity check failed", ex);
    return response(500, "DATA_INCONSISTENCY", "Billing data failed an integrity check");
  }

  @ExceptionHandler(NoResourceFoundException.class)
  ResponseEntity<Failure> notFound(Exception ex) {
    return response(404, "NOT_FOUND", "API resource not found");
  }

  @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
  ResponseEntity<Failure> methodNotAllowed(Exception ex) {
    return response(405, "METHOD_NOT_ALLOWED", "HTTP method is not supported for this resource");
  }

  @ExceptionHandler(Exception.class)
  ResponseEntity<Failure> unexpected(Exception ex) {
    log.error("Unhandled billing request failure", ex);
    return response(
        500, "INTERNAL_ERROR", "Request failed; no partial business transaction was committed");
  }

  private ResponseEntity<Failure> response(int status, String code, String message) {
    return ResponseEntity.status(status).body(new Failure(new Error(code, message)));
  }
}
