package com.flashticket.event_service.config;

import com.flashticket.event_service.redis.service.RedisService;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.util.Map;
import javax.sql.DataSource;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.health.autoconfigure.contributor.ConditionalOnEnabledHealthIndicator;
import org.springframework.boot.jdbc.health.DataSourceHealthIndicator;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.LazyConnectionDataSourceProxy;
import org.springframework.jdbc.datasource.lookup.AbstractRoutingDataSource;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Configuration(proxyBeanMethods = false)
public class EventDataSourceConfig {
  @Bean(defaultCandidate = false, destroyMethod = "close")
  @ConfigurationProperties("app.db.write")
  HikariDataSource writeDs() {
    return new HikariDataSource();
  }

  @Bean(defaultCandidate = false, destroyMethod = "close")
  @ConfigurationProperties("app.db.read")
  HikariDataSource readDs() {
    return new HikariDataSource();
  }

  @Bean
  @Primary
  DataSource dataSource(
      @Qualifier("writeDs") HikariDataSource writeDs,
      @Qualifier("readDs") HikariDataSource readDs) {
    var routing =
        new AbstractRoutingDataSource() {
          @Override
          protected Object determineCurrentLookupKey() {
            return TransactionSynchronizationManager.isCurrentTransactionReadOnly()
                ? "read"
                : "write";
          }
        };
    routing.setDefaultTargetDataSource(writeDs);
    routing.setTargetDataSources(Map.of("write", writeDs, "read", readDs));
    routing.setLenientFallback(false);
    routing.afterPropertiesSet();
    // Chờ transaction đặt readOnly trước khi lấy connection cho SQL của request.
    var lazy = new LazyConnectionDataSourceProxy(routing);
    lazy.setDefaultAutoCommit(true);
    lazy.setDefaultTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
    return lazy;
  }

  @Bean
  @ConditionalOnEnabledHealthIndicator("db")
  DataSourceHealthIndicator dbHealthContributor(
      @Value("#{environment.matchesProfiles('postgres-read-only') ? @readDs : @writeDs}")
          HikariDataSource writeDs) {
    return new DataSourceHealthIndicator(writeDs);
  }

  @Bean
  @ConditionalOnProperty(name = "event.dependency-warmup.enabled", havingValue = "true")
  ApplicationRunner eventDependencyWarmup(
      @Qualifier("readDs") DataSource readDs, RedisService redisService) {
    return args -> {
      // Đọc thử qua cùng Redis client và pool PostgreSQL reader mà các API công khai dùng.
      redisService.get("flash-ticket:event:startup-probe");
      new JdbcTemplate(readDs).queryForObject("SELECT 1", Integer.class);
    };
  }
}
