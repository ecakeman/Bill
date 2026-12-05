package dev.billing.catalog.domain;

import java.math.BigDecimal;

public record Plan(
    String id,
    String name,
    String version,
    String currency,
    BigDecimal price,
    BigDecimal setupFee,
    String billingPeriod,
    boolean active) {}
