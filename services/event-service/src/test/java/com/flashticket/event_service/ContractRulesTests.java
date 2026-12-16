package com.flashticket.event_service;

import static org.assertj.core.api.Assertions.*;

import com.flashticket.event_service.domain.ContractRules;
import com.flashticket.event_service.observability.EventContext;
import com.flashticket.event_service.web.EventProblem;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ContractRulesTests {
  @ParameterizedTest
  @ValueSource(strings = {"1.0", "1e3", "+1", "01", "-1", "NaN", "10000000000000000000", "0"})
  void priceMustBeAPositiveCanonicalVndString(String input) {
    assertThatThrownBy(() -> ContractRules.money(input, "price")).isInstanceOf(EventProblem.class);
  }

  @ParameterizedTest
  @ValueSource(strings = {"-1", "01", "1.0", "9223372036854775808"})
  void countersMustFitPostgresBigintWithoutCoercion(String input) {
    assertThatThrownBy(() -> ContractRules.unsigned(input, "quantity", true))
        .isInstanceOf(EventProblem.class);
  }

  @ParameterizedTest
  @ValueSource(strings = {"2027-01-01T07:00:00+07:00", "not-a-date"})
  void inputInstantsMustUseUtcZ(String input) {
    assertThatThrownBy(() -> ContractRules.instant(input, "startsAt"))
        .isInstanceOf(EventProblem.class);
  }

  @ParameterizedTest
  @ValueSource(strings = {"1.01", "-0.1", "0.123456789", "NaN", "1e-2"})
  void feeRateIsAnExactFractionWithAtMostEightDecimals(String input) {
    assertThatThrownBy(() -> ContractRules.fee(input)).isInstanceOf(EventProblem.class);
  }

  @Test
  void validBoundariesAndPromotionNormalization() {
    assertThat(EventContext.uuid(null)).isNull();
    assertThat(EventContext.uuid("01234567-89AB-CDEF-0123-456789ABCDEF"))
        .isEqualTo(UUID.fromString("01234567-89ab-cdef-0123-456789abcdef"));
    for (String invalid :
        List.of(
            "1-1-1-1-1",
            "01234567-89ab-cdef-0123-456789abcdef ",
            "g1234567-89ab-cdef-0123-456789abcdef",
            "0123456789abcdef0123456789abcdef")) {
      assertThat(EventContext.uuid(invalid)).isNull();
    }
    assertThat(
            EventContext.validTraceparent(
                "00-1234567890abcdef1234567890abcdef-1234567890abcdef-01"))
        .isTrue();
    assertThat(
            EventContext.validTraceparent(
                "00-00000000000000000000000000000000-1234567890abcdef-01"))
        .isFalse();
    assertThat(
            EventContext.validTraceparent(
                "00-1234567890abcdef1234567890abcdef-0000000000000000-01"))
        .isFalse();

    assertThat(ContractRules.money("9999999999999999999", "price").toPlainString())
        .isEqualTo("9999999999999999999");
    assertThat(ContractRules.unsigned("0", "quantity", true)).isZero();
    assertThat(ContractRules.unsigned("9223372036854775807", "quantity", false))
        .isEqualTo(Long.MAX_VALUE);
    assertThat(ContractRules.code("  summer10  ")).isEqualTo("SUMMER10");
    assertThat(ContractRules.fee("0.125")).isEqualByComparingTo("0.125");
  }
}
