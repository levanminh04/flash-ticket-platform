package com.flashticket.ticket_service;

import static org.assertj.core.api.Assertions.assertThat;

import com.flashticket.ticket_service.config.TicketDataSourceConfig;
import com.zaxxer.hikari.HikariDataSource;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.boot.amqp.autoconfigure.RabbitAutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.convert.ApplicationConversionService;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.boot.jdbc.health.DataSourceHealthIndicator;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.datasource.LazyConnectionDataSourceProxy;
import org.springframework.jdbc.datasource.lookup.AbstractRoutingDataSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.util.ClassUtils;

class TicketLocalConfigurationTests {
  private final ApplicationContextRunner runner =
      new ApplicationContextRunner()
          .withInitializer(new ConfigDataApplicationContextInitializer())
          .withInitializer(
              context ->
                  context
                      .getBeanFactory()
                      .setConversionService(ApplicationConversionService.getSharedInstance()))
          .withUserConfiguration(TicketDataSourceConfig.class)
          .withConfiguration(
              AutoConfigurations.of(
                  DataSourceAutoConfiguration.class,
                  RabbitAutoConfiguration.class,
                  org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration
                      .class,
                  org.springframework.boot.data.redis.autoconfigure.health
                      .DataRedisHealthContributorAutoConfiguration.class))
          .withPropertyValues(
              "spring.config.location=classpath:service-config/application.yaml",
              "CONFIG_SERVER_URL=http://127.0.0.1:1/unavailable",
              "PG_RW_HOST=writer.fixture",
              "PG_RO_HOST=reader.fixture",
              "PG_DB=ticket_test_c1",
              "PG_USER=fixture",
              "PG_PASSWORD=fixture-only",
              "REDIS_HOST=127.0.0.1",
              "REDIS_PORT=1",
              "REDIS_PASSWORD=fixture-only",
              "TICKET_RABBITMQ_HOST=127.0.0.1",
              "TICKET_RABBITMQ_PORT=1",
              "TICKET_RABBITMQ_PASSWORD=fixture-only",
              "TICKET_KEYCLOAK_ISSUER_URI=https://issuer.invalid/realm",
              "TICKET_KEYCLOAK_JWK_SET_URI=https://issuer.invalid/certs",
              "TICKET_KEYCLOAK_AUDIENCE=ticket-fixture-api",
              "MAIL_HOST=smtp.invalid",
              "MAIL_PORT=587",
              "MAIL_USERNAME=fixture@example.test",
              "MAIL_PASSWORD=fixture-only",
              "EUREKA_CLIENT_ENABLED=false");

  @Test
  void redisAutoConfigurationUsesShortTimeoutsAndOptionalHealth() {
    runner.run(
        context -> {
          assertThat(context)
              .hasNotFailed()
              .hasSingleBean(org.springframework.data.redis.core.StringRedisTemplate.class);
          var properties =
              context.getBean(
                  org.springframework.boot.data.redis.autoconfigure.DataRedisProperties.class);
          assertThat(properties.getConnectTimeout()).isEqualTo(java.time.Duration.ofMillis(200));
          assertThat(properties.getTimeout()).isEqualTo(java.time.Duration.ofMillis(200));
          assertThat(context).doesNotHaveBean("redisHealthContributor");
          assertThat(context.getEnvironment().getProperty("management.health.redis.enabled"))
              .isEqualTo("false");
          assertThat(context.getBean("dbHealthContributor", DataSourceHealthIndicator.class))
              .isNotNull();
          assertThat(context.getBean("writeDs", HikariDataSource.class).isRunning()).isFalse();
        });
  }

  @Test
  void businessDisabledDoesNotCreateTicketListCache() {
    var cacheRunner =
        runner
            .withUserConfiguration(
                com.flashticket.ticket_service.redis.service.RedisService.class,
                com.flashticket.ticket_service.application.TicketListCacheService.class,
                com.flashticket.ticket_service.cache.CacheInvalidationOutbox.class)
            .withBean(
                com.flashticket.ticket_service.cache.CacheInvalidationJobRepository.class,
                () ->
                    org.mockito.Mockito.mock(
                        com.flashticket.ticket_service.cache.CacheInvalidationJobRepository.class))
            .withBean(
                com.flashticket.ticket_service.web.TicketOperations.class,
                () ->
                    org.mockito.Mockito.mock(
                        com.flashticket.ticket_service.web.TicketOperations.class))
            .withBean(
                tools.jackson.databind.json.JsonMapper.class,
                () -> new tools.jackson.databind.json.JsonMapper());
    cacheRunner.run(
        context ->
            assertThat(context)
                .hasNotFailed()
                .doesNotHaveBean(
                    com.flashticket.ticket_service.application.TicketListCacheService.class));
    cacheRunner
        .withPropertyValues("TICKET_BUSINESS_ENABLED=true")
        .run(
            context ->
                assertThat(context)
                    .hasNotFailed()
                    .hasSingleBean(
                        com.flashticket.ticket_service.application.TicketListCacheService.class));
  }

  @Test
  void productionYamlBootstrapsWithoutConfigServerAndRetainsInfrastructurePolicies() {
    runner.run(
        context -> {
          assertThat(context).hasNotFailed();
          var env = context.getEnvironment();
          assertThat(env.getProperty("spring.application.name")).isEqualTo("ticket-service");
          assertThat(env.getProperty("spring.config.import")).isNull();
          assertThat(
                  ClassUtils.isPresent(
                      "org.springframework.cloud.config.client.ConfigClientProperties",
                      getClass().getClassLoader()))
              .isFalse();
          assertThat(env.getProperty("spring.sql.init.mode")).isEqualTo("never");
          assertThat(env.getProperty("spring.jpa.hibernate.ddl-auto")).isEqualTo("none");
          assertThat(env.getProperty("spring.jpa.properties.hibernate.default_schema"))
              .isEqualTo("ticket_schema");
          var pool = context.getBean("writeDs", HikariDataSource.class);
          assertThat(pool.getConnectionInitSql()).isEqualTo("SET ROLE ticket_owner");
          assertThat(pool.isRunning()).isFalse();
          var rabbit = context.getBean(CachingConnectionFactory.class);
          assertThat(rabbit.isPublisherConfirms()).isTrue();
          assertThat(rabbit.isPublisherReturns()).isTrue();
          assertThat(env.getProperty("spring.rabbitmq.dynamic")).isEqualTo("false");
          assertThat(env.getProperty("spring.rabbitmq.template.exchange")).isEqualTo("business.ex");
          assertThat(env.getProperty("spring.rabbitmq.template.mandatory")).isEqualTo("true");
          assertThat(env.getProperty("spring.rabbitmq.listener.simple.acknowledge-mode"))
              .isEqualTo("manual");
          assertThat(env.getProperty("spring.security.oauth2.resourceserver.jwt.audiences[0]"))
              .isEqualTo("ticket-fixture-api");
          assertThat(env.getProperty("spring.security.oauth2.resourceserver.jwt.issuer-uri"))
              .isEqualTo("https://issuer.invalid/realm");
          assertThat(env.getProperty("spring.security.oauth2.resourceserver.jwt.jwk-set-uri"))
              .isEqualTo("https://issuer.invalid/certs");
          assertThat(env.getProperty("logging.structured.json.add.serviceName"))
              .isEqualTo("ticket-service");
          assertThat(env.getProperty("spring.mail.properties[mail.smtp.starttls.required]"))
              .isEqualTo("true");
          assertThat(env.getProperty("management.endpoints.web.exposure.include"))
              .isEqualTo("health,info");
          assertThat(env.getProperty("eureka.client.service-url.defaultZone"))
              .isEqualTo("http://localhost:8761/eureka/");
          assertThat(env.getProperty("ticket.features.business-enabled")).isEqualTo("false");
          assertThat(env.getProperty("ticket.features.listeners-enabled")).isEqualTo("false");
          assertThat(env.getProperty("ticket.features.workers-enabled")).isEqualTo("false");
        });
  }

  @Test
  void bothPoolsUseNewPrefixesWithoutReplicaGate() {
    runner.run(
        context -> {
          assertThat(context).hasNotFailed().hasBean("writeDs").hasBean("readDs");
          assertThat(context.getEnvironment().getProperty("ticket.list-replica.enabled")).isNull();
          assertThat(context).doesNotHaveBean("ticketListReadTransactionTemplate");
          assertThat(context).doesNotHaveBean("ticketListReplicaHealth");
          assertThat(context).doesNotHaveBean("ticketListReplicaScheduler");
          var writer = context.getBean("writeDs", HikariDataSource.class);
          var reader = context.getBean("readDs", HikariDataSource.class);
          var lazy = (LazyConnectionDataSourceProxy) context.getBean(DataSource.class);
          var routing = (AbstractRoutingDataSource) lazy.getTargetDataSource();
          assertThat(routing.getResolvedDataSources())
              .containsEntry("write", writer)
              .containsEntry("read", reader);
          var health = context.getBean("dbHealthContributor", DataSourceHealthIndicator.class);
          assertThat(ReflectionTestUtils.getField(health, "dataSource")).isSameAs(writer);
          assertThat(writer.isRunning()).isFalse();
          assertThat(reader.isRunning()).isFalse();
        });
  }

  @Test
  void poolOverridesRetainConnectionPolicies() {
    runner
        .withPropertyValues("PG_WRITE_POOL_SIZE=3", "PG_READ_POOL_SIZE=1")
        .run(
            context -> {
              assertThat(context).hasNotFailed();
              var writer = context.getBean("writeDs", HikariDataSource.class);
              var reader = context.getBean("readDs", HikariDataSource.class);
              assertThat(writer.getMaximumPoolSize()).isEqualTo(3);
              assertThat(reader.getMaximumPoolSize()).isEqualTo(1);
              assertThat(writer.getMinimumIdle()).isEqualTo(1);
              assertThat(reader.getMinimumIdle()).isZero();
              assertThat(reader.getConnectionTimeout()).isEqualTo(5000);
              assertThat(reader.isReadOnly()).isTrue();
              assertThat(reader.getConnectionInitSql()).isEqualTo("SET ROLE ticket_owner");
              assertThat(reader.getUsername()).isEqualTo("fixture");
              assertThat(reader.getDataSourceProperties())
                  .containsEntry("connectTimeout", "5")
                  .containsEntry("socketTimeout", "5");
              assertThat(reader.isRunning()).isFalse();
            });
    for (String invalid : new String[] {"PG_WRITE_POOL_SIZE=0", "PG_READ_POOL_SIZE=-1"}) {
      runner.withPropertyValues(invalid).run(context -> assertThat(context).hasFailed());
    }
  }

  @Test
  void serviceEnvironmentSelectsTheSameSagaQrAndMailContractWithoutRemoteConfiguration() {
    runner
        .withPropertyValues(
            "TICKET_BUSINESS_ENABLED=true",
            "TICKET_LISTENERS_ENABLED=true",
            "TICKET_WORKERS_ENABLED=true",
            "TICKET_QR_ACTIVE_KEY_VERSION=fixture-v1",
            "TICKET_QR_KEY_RING_LOCATION=file:/run/ticket-qr/keys.json",
            "TICKET_MAIL_FROM=tickets@example.test")
        .run(
            context -> {
              assertThat(context).hasNotFailed();
              var env = context.getEnvironment();
              assertThat(env.getProperty("ticket.messaging.completed-result-message-type"))
                  .isEqualTo("ticket.issuance-result.v1");
              assertThat(env.getProperty("ticket.messaging.completed-result-routing-key"))
                  .isEqualTo("ticket.issuance-result.v1");
              assertThat(env.getProperty("ticket.messaging.failed-result-routing-key"))
                  .isEqualTo("ticket.issuance-result.v1");
              assertThat(env.getProperty("ticket.qr.active-key-version")).isEqualTo("fixture-v1");
              assertThat(env.getProperty("ticket.qr.key-ring-location"))
                  .isEqualTo("file:/run/ticket-qr/keys.json");
              assertThat(env.getProperty("ticket.delivery.from")).isEqualTo("tickets@example.test");
              assertThat(env.getProperty("ticket.delivery.buyer-base-url")).isEmpty();
              assertThat(env.getProperty("ticket.features.workers-enabled")).isEqualTo("true");
            });
  }
}
