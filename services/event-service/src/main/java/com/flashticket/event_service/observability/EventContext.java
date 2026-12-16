package com.flashticket.event_service.observability;

import java.util.UUID;
import java.util.regex.Pattern;
import org.slf4j.MDC;

public final class EventContext {
  // Cache JSON đi qua uuid() cho từng ID; không compile lại regex trên mỗi giá trị.
  private static final Pattern UUID_PATTERN =
      Pattern.compile(
          "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");
  private static final Pattern TRACEPARENT_PATTERN =
      Pattern.compile("00-[0-9a-f]{32}-[0-9a-f]{16}-[0-9a-f]{2}");

  private EventContext() {}

  public static UUID uuid(String value) {
    if (value == null || !UUID_PATTERN.matcher(value).matches()) return null;
    return UUID.fromString(value);
  }

  public static UUID correlation(UUID fallback) {
    UUID id = uuid(MDC.get("correlationId"));
    return id == null ? fallback : id;
  }

  public static String traceparent() {
    String value = MDC.get("traceparent");
    return validTraceparent(value) ? value : null;
  }

  public static boolean validTraceparent(String value) {
    return value != null
        && TRACEPARENT_PATTERN.matcher(value).matches()
        && !value.substring(3, 35).equals("0".repeat(32))
        && !value.substring(36, 52).equals("0".repeat(16));
  }
}
