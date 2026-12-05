package dev.billing.api;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import dev.billing.application.CatalogQueryService;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class ApiErrorsTest {
  static Stream<Arguments> databaseAndSystemFailures() {
    return Stream.of(
        Arguments.of(new CannotAcquireLockException("internal detail"), 409, "CONCURRENT_REQUEST"),
        Arguments.of(new DuplicateKeyException("internal detail"), 409, "CONCURRENT_REQUEST"),
        Arguments.of(
            new DataIntegrityViolationException("internal detail"), 500, "DATA_INCONSISTENCY"),
        Arguments.of(new IllegalArgumentException("internal detail"), 500, "INTERNAL_ERROR"));
  }

  @ParameterizedTest
  @MethodSource("databaseAndSystemFailures")
  void mapsFailuresAtTheHttpBoundary(RuntimeException failure, int httpStatus, String code)
      throws Exception {
    var catalog = mock(CatalogQueryService.class);
    when(catalog.plan("p")).thenThrow(failure);
    var mvc =
        MockMvcBuilders.standaloneSetup(new PlanQueryController(catalog))
            .setControllerAdvice(new ApiErrors())
            .build();

    mvc.perform(get("/api/plans/p"))
        .andExpect(status().is(httpStatus))
        .andExpect(jsonPath("$.error.code").value(code))
        .andExpect(content().string(not(containsString("internal detail"))));
  }
}
