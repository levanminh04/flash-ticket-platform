package com.flashticket.payment_service.dto.common;

import jakarta.validation.*;
import java.util.regex.Pattern;

public final class WireMoneyValidator implements ConstraintValidator<WireMoney, String> {
  private static final Pattern MONEY_PATTERN = Pattern.compile("0|[1-9][0-9]{0,18}");
  private boolean positive;

  public void initialize(WireMoney a) {
    positive = a.positive();
  }

  public boolean isValid(String value, ConstraintValidatorContext context) {
    return value == null
        || MONEY_PATTERN.matcher(value).matches() && (!positive || !value.equals("0"));
  }
}
