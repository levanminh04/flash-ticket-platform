package com.flashticket.user_service.redis.service;

import java.time.Duration;
import java.util.Collection;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class RedisService {
  private final StringRedisTemplate stringRedisTemplate;

  public String get(String key) {
    return stringRedisTemplate.opsForValue().get(key);
  }

  public List<String> multiGet(Collection<String> keys) {
    return stringRedisTemplate.opsForValue().multiGet(keys);
  }

  public void set(String key, String value, Duration ttl) {
    stringRedisTemplate.opsForValue().set(key, value, ttl);
  }

  public void clear(Collection<String> keys) {
    stringRedisTemplate.delete(keys);
  }
}
