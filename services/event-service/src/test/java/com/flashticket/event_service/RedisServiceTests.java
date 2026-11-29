package com.flashticket.event_service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

import com.flashticket.event_service.redis.service.RedisService;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

class RedisServiceTests {
  @Test
  void delegatesStringOperationsWithAtomicExpiry() {
    var template = mock(StringRedisTemplate.class);
    @SuppressWarnings("unchecked")
    ValueOperations<String, String> values = mock(ValueOperations.class);
    when(template.opsForValue()).thenReturn(values);
    when(values.get("payload")).thenReturn("json");
    var service = new RedisService(template);
    assertThat(service.get("payload")).isEqualTo("json");
    service.set("payload", "json", Duration.ofSeconds(30));
    verify(values).set("payload", "json", Duration.ofSeconds(30));
    service.set("generation", "token");
    verify(values).set("generation", "token");
    when(values.setIfAbsent("generation", "token")).thenReturn(true, false, null);
    assertThat(service.setIfAbsent("generation", "token")).isTrue();
    assertThat(service.setIfAbsent("generation", "token")).isFalse();
    assertThat(service.setIfAbsent("generation", "token")).isFalse();
    service.clear("payload");
    verify(template).delete("payload");
  }
}
