package com.flashticket.payment_service.dto.common;

import jakarta.validation.*;
import java.util.regex.Pattern;

public final class WireVersionValidator implements ConstraintValidator<WireVersion, String> {
  private static final Pattern NON_NEGATIVE_PATTERN = Pattern.compile("0|[1-9][0-9]{0,18}");
  private static final Pattern POSITIVE_PATTERN = Pattern.compile("[1-9][0-9]{0,18}");
  private boolean allowZero;

  public void initialize(WireVersion annotation) {
    allowZero = annotation.allowZero();
  }

  public boolean isValid(String value, ConstraintValidatorContext context) {
    return value == null
        || (allowZero ? NON_NEGATIVE_PATTERN : POSITIVE_PATTERN).matcher(value).matches()
            && new java.math.BigInteger(value)
                    .compareTo(java.math.BigInteger.valueOf(Long.MAX_VALUE))
                <= 0;
  }
}
