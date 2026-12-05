package dev.billing.catalog.api;

import dev.billing.catalog.application.CatalogService.PlanNotFoundException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice
public class CatalogErrors {
  private static final Logger log = LoggerFactory.getLogger(CatalogErrors.class);

  @ExceptionHandler(PlanNotFoundException.class)
  @ResponseStatus(HttpStatus.NOT_FOUND)
  public ErrorResponse notFound(PlanNotFoundException ex) {
    return new ErrorResponse(new ApiError("PLAN_NOT_FOUND", ex.getMessage()));
  }

  @ExceptionHandler(Exception.class)
  @ResponseStatus(HttpStatus.INTERNAL_SERVER_ERROR)
  public ErrorResponse unexpected(Exception ex) {
    log.error("Catalog request failed", ex);
    return new ErrorResponse(new ApiError("INTERNAL_ERROR", "Catalog request failed"));
  }

  public record ApiError(String code, String message) {}

  public record ErrorResponse(ApiError error) {}
}
