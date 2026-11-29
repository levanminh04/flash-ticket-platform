package com.flashticket.event_service.redis.service;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.time.Duration;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

@Service
public class RedisService {
  private final StringRedisTemplate stringRedisTemplate;

  @SuppressFBWarnings(
      value = "EI_EXPOSE_REP2",
      justification = "Shares the Spring-managed Redis template without exposing it.")
  public RedisService(StringRedisTemplate stringRedisTemplate) {
    this.stringRedisTemplate = stringRedisTemplate;
  }

  public String get(String key) {
    return stringRedisTemplate.opsForValue().get(key);
  }

  public void set(String key, String value, Duration ttl) {
    stringRedisTemplate.opsForValue().set(key, value, ttl);
  }

  public void set(String key, String value) {
    stringRedisTemplate.opsForValue().set(key, value);
  }

  public boolean setIfAbsent(String key, String value) {
    return Boolean.TRUE.equals(stringRedisTemplate.opsForValue().setIfAbsent(key, value));
  }

  public void clear(String key) {
    stringRedisTemplate.delete(key);
  }
}
