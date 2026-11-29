package com.flashticket.payment_service.controller;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.flashticket.payment_service.dto.response.PaymentView;
import com.flashticket.payment_service.service.PaymentReadCacheService;
import com.flashticket.payment_service.service.PaymentService;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jwt.Jwt;

class PaymentControllerTest {
  @Test
  void delegatesAuthenticatedSubjectAndOptionalRequestWithoutChangingDto() {
    var service = mock(PaymentService.class);
    var cache = mock(PaymentReadCacheService.class);
    var controller = new PaymentController(service, cache);
    var order = UUID.randomUUID();
    var request = UUID.randomUUID();
    var jwt = Jwt.withTokenValue("test").header("alg", "RS256").subject("buyer").build();
    var expected = new PaymentView(order, null, null, null, List.of());
    when(cache.getPayment(order, request, "buyer")).thenReturn(expected);
    assertThat(controller.getPayment(order, request, jwt).data()).isSameAs(expected);
    verify(cache).getPayment(order, request, "buyer");
    verifyNoInteractions(service);
    when(cache.getPayment(order, null, "buyer")).thenReturn(expected);
    assertThat(controller.getPayment(order, null, jwt).data()).isSameAs(expected);
  }
}
