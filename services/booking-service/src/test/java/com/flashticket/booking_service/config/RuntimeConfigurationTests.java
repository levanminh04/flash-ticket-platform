package com.flashticket.booking_service.config;

import static com.flashticket.booking_service.support.BookingFixtures.*;
import static org.assertj.core.api.Assertions.*;

import com.flashticket.booking_service.BookingServiceApplication;
import com.flashticket.booking_service.dto.snapshot.PurchaseSnapshot;
import com.flashticket.booking_service.messaging.BookingRabbitErrorHandler;
import com.zaxxer.hikari.HikariDataSource;
import java.nio.file.Path;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.*;
import org.springframework.amqp.rabbit.config.SimpleRabbitListenerContainerFactory;
import org.springframework.amqp.rabbit.config.SimpleRabbitListenerEndpoint;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.support.converter.MessageConverter;
import org.springframework.boot.amqp.autoconfigure.RabbitAutoConfiguration;
import org.springframework.boot.amqp.autoconfigure.RabbitProperties;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.cloud.openfeign.EnableFeignClients;
import org.springframework.core.io.FileSystemResource;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import tools.jackson.databind.json.JsonMapper;

class RuntimeConfigurationTests {
  @Test
  void enablesOrderExpiryWorkerOnlyWhenConfigured() {
    var runner =
        new ApplicationContextRunner()
            .withBean(
                com.flashticket.booking_service.order.repository.OrderRepository.class,
                () ->
                    org.mockito.Mockito.mock(
                        com.flashticket.booking_service.order.repository.OrderRepository.class))
            .withBean(
                com.flashticket.booking_service.order.service.OrderService.class,
                () ->
                    org.mockito.Mockito.mock(
                        com.flashticket.booking_service.order.service.OrderService.class))
            .withUserConfiguration(com.flashticket.booking_service.order.OrderExpiryWorker.class);
    runner.run(
        context ->
            assertThat(context)
                .doesNotHaveBean(com.flashticket.booking_service.order.OrderExpiryWorker.class));
    runner
        .withPropertyValues("booking.expiry.enabled=false")
        .run(
            context ->
                assertThat(context)
                    .doesNotHaveBean(
                        com.flashticket.booking_service.order.OrderExpiryWorker.class));
    runner
        .withPropertyValues("booking.expiry.enabled=true")
        .run(
            context ->
                assertThat(context)
                    .hasSingleBean(com.flashticket.booking_service.order.OrderExpiryWorker.class));
    configuredRunner()
        .withBean(
            com.flashticket.booking_service.order.repository.OrderRepository.class,
            () ->
                org.mockito.Mockito.mock(
                    com.flashticket.booking_service.order.repository.OrderRepository.class))
        .withBean(
            com.flashticket.booking_service.order.service.OrderService.class,
            () ->
                org.mockito.Mockito.mock(
                    com.flashticket.booking_service.order.service.OrderService.class))
        .withUserConfiguration(com.flashticket.booking_service.order.OrderExpiryWorker.class)
        .run(
            context -> {
              assertThat(context)
                  .hasSingleBean(com.flashticket.booking_service.order.OrderExpiryWorker.class);
              assertThat(context.getEnvironment().getProperty("booking.expiry.poll-interval"))
                  .isEqualTo("PT5S");
              assertThat(
                      context
                          .getEnvironment()
                          .getProperty("booking.expiry.batch-size", Integer.class))
                  .isEqualTo(20);
            });
  }

  @Test
  void configuresTwoSchedulerThreadsForBookingWorkers() throws Exception {
    var entered = new java.util.concurrent.CountDownLatch(1);
    var release = new java.util.concurrent.CountDownLatch(1);
    var second = new java.util.concurrent.CountDownLatch(1);
    try {
      configuredRunner()
          .withBean(
              "org.springframework.scheduling.config.internalScheduledAnnotationProcessor",
              org.springframework.scheduling.annotation.ScheduledAnnotationBeanPostProcessor.class,
              org.springframework.scheduling.annotation.ScheduledAnnotationBeanPostProcessor::new)
          .withConfiguration(
              AutoConfigurations.of(
                  org.springframework.boot.autoconfigure.task.TaskSchedulingAutoConfiguration
                      .class))
          .run(
              context -> {
                assertThat(context).hasNotFailed();
                var scheduler =
                    context.getBean(
                        org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler.class);
                assertThat(scheduler.getScheduledThreadPoolExecutor().getCorePoolSize())
                    .isEqualTo(2);
                scheduler.schedule(
                    () -> {
                      entered.countDown();
                      try {
                        release.await(10, java.util.concurrent.TimeUnit.SECONDS);
                      } catch (InterruptedException exception) {
                        Thread.currentThread().interrupt();
                      }
                    },
                    java.time.Instant.now());
                try {
                  assertThat(entered.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
                  scheduler.schedule(second::countDown, java.time.Instant.now());
                  assertThat(second.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
                } finally {
                  release.countDown();
                }
              });
    } finally {
      release.countDown();
    }
  }

  @Test
  void feignScanIsLimitedToInternalClients() {
    var scan = BookingServiceApplication.class.getAnnotation(EnableFeignClients.class);
    assertThat(scan).isNotNull();
    assertThat(scan.basePackages())
        .containsExactly("com.flashticket.booking_service.client.internal");
    assertThat(scan.defaultConfiguration()).isEmpty();
  }

  @Test
  void internalOAuth2PropertiesMatchTheCentralYaml() {
    configuredRunner()
        .withPropertyValues(
            "INTERNAL_SERVICE_CLIENT_SECRET=test-only",
            "KEYCLOAK_TOKEN_URI=http://127.0.0.1:1/token")
        .run(
            context -> {
              var environment = context.getEnvironment();
              String registration = "spring.security.oauth2.client.registration.internal.";
              assertThat(environment.getProperty(registration + "client-id"))
                  .isEqualTo("internal-service");
              assertThat(environment.getProperty(registration + "client-secret"))
                  .isEqualTo("test-only");
              assertThat(environment.getProperty(registration + "authorization-grant-type"))
                  .isEqualTo("client_credentials");
              assertThat(environment.getProperty(registration + "client-authentication-method"))
                  .isEqualTo("client_secret_basic");
              assertThat(
                      environment.getProperty(
                          "spring.security.oauth2.client.provider.keycloak.token-uri"))
                  .isEqualTo("http://127.0.0.1:1/token");
              assertThat(
                      environment.getProperty(
                          "spring.cloud.openfeign.oauth2.enabled", Boolean.class))
                  .isFalse();
              String config = "spring.cloud.openfeign.client.config.default.";
              assertThat(environment.getProperty(config + "connectTimeout", Integer.class))
                  .isEqualTo(2000);
              assertThat(environment.getProperty(config + "readTimeout", Integer.class))
                  .isEqualTo(5000);
              assertThat(environment.getProperty(config + "loggerLevel")).isEqualTo("none");
            });
  }

  @Test
  void bindsBookingDatabasePoolsFromTheCentralYaml() {
    configuredRunner()
        .withConfiguration(
            AutoConfigurations.of(
                org.springframework.boot.autoconfigure.context
                    .ConfigurationPropertiesAutoConfiguration.class))
        .withUserConfiguration(BookingDataSourceConfig.class)
        .withInitializer(
            context ->
                context.addBeanFactoryPostProcessor(
                    factory -> factory.getBeanDefinition("dataSource").setLazyInit(true)))
        .withPropertyValues(
            "PG_RW_HOST=writer.example.test",
            "PG_RO_HOST=reader.example.test",
            "PG_DB=booking_test",
            "PG_USER=test-login",
            "PG_PASSWORD=test-only")
        .run(
            context -> {
              assertThat(context).hasNotFailed().hasBean("writeDs").hasBean("readDs");
              var writer = context.getBean("writeDs", HikariDataSource.class);
              var reader = context.getBean("readDs", HikariDataSource.class);
              assertThat(writer.getJdbcUrl())
                  .isEqualTo(
                      "jdbc:postgresql://writer.example.test:5432/booking_test?sslmode=require&targetServerType=primary");
              assertThat(reader.getJdbcUrl())
                  .isEqualTo(
                      "jdbc:postgresql://reader.example.test:5432/booking_test?sslmode=require&targetServerType=secondary");
              assertThat(writer.getUsername()).isEqualTo("test-login");
              assertThat(reader.getUsername()).isEqualTo("test-login");
              assertThat(writer.getMaximumPoolSize()).isEqualTo(5);
              assertThat(reader.getMaximumPoolSize()).isEqualTo(2);
              assertThat(writer.getMinimumIdle()).isEqualTo(1);
              assertThat(reader.getMinimumIdle()).isZero();
              assertThat(writer.getConnectionInitSql()).isEqualTo("SET ROLE booking_owner");
              assertThat(reader.getConnectionInitSql()).isEqualTo("SET ROLE booking_owner");
              assertThat(reader.isReadOnly()).isTrue();
              assertThat(reader.getConnectionTimeout()).isEqualTo(5000);
              assertThat(writer.getHikariPoolMXBean()).isNull();
              assertThat(reader.getHikariPoolMXBean()).isNull();
            });
  }

  @Test
  void hasNoLegacyReaderInfrastructure() {
    configuredRunner()
        .withConfiguration(
            AutoConfigurations.of(
                org.springframework.boot.autoconfigure.context
                    .ConfigurationPropertiesAutoConfiguration.class))
        .withUserConfiguration(BookingDataSourceConfig.class)
        .withInitializer(
            context ->
                context.addBeanFactoryPostProcessor(
                    factory -> factory.getBeanDefinition("dataSource").setLazyInit(true)))
        .withPropertyValues(
            "PG_RW_HOST=writer.example.test",
            "PG_RO_HOST=reader.example.test",
            "PG_DB=booking_test",
            "PG_USER=test-login",
            "PG_PASSWORD=test-only")
        .run(
            context -> {
              assertThat(context)
                  .hasNotFailed()
                  .hasBean("writeDs")
                  .hasBean("readDs")
                  .doesNotHaveBean("bookingChartReplicaHealth")
                  .doesNotHaveBean("bookingChartReplicaScheduler")
                  .doesNotHaveBean("bookingAdminChartReadTransactionTemplate")
                  .doesNotHaveBean("bookingSalesReportReadTransactionTemplate");
              var factory = context.getSourceApplicationContext().getBeanFactory();
              assertThat(
                      ((org.springframework.beans.factory.support.AbstractBeanDefinition)
                              factory.getBeanDefinition("writeDs"))
                          .isDefaultCandidate())
                  .isFalse();
              assertThat(
                      ((org.springframework.beans.factory.support.AbstractBeanDefinition)
                              factory.getBeanDefinition("readDs"))
                          .isDefaultCandidate())
                  .isFalse();
              assertThat(factory.getBeanDefinition("dataSource").isPrimary()).isTrue();
            });
  }

  @Test
  void writerHealthIgnoresReaderAvailability() throws Exception {
    var writer = org.mockito.Mockito.mock(HikariDataSource.class);
    var reader = org.mockito.Mockito.mock(HikariDataSource.class);
    var connection = org.mockito.Mockito.mock(java.sql.Connection.class);
    var metadata = org.mockito.Mockito.mock(java.sql.DatabaseMetaData.class);
    org.mockito.Mockito.when(writer.getConnection()).thenReturn(connection);
    org.mockito.Mockito.when(connection.getMetaData()).thenReturn(metadata);
    org.mockito.Mockito.when(metadata.getDatabaseProductName()).thenReturn("PostgreSQL");
    org.mockito.Mockito.when(connection.isValid(org.mockito.ArgumentMatchers.anyInt()))
        .thenReturn(true);
    org.mockito.Mockito.when(reader.getConnection())
        .thenThrow(new java.sql.SQLException("test-only reader failure"));
    new ApplicationContextRunner()
        .withUserConfiguration(BookingDataSourceConfig.class)
        .withInitializer(
            context ->
                context.addBeanFactoryPostProcessor(
                    factory -> {
                      var beans =
                          (org.springframework.beans.factory.support.DefaultListableBeanFactory)
                              factory;
                      beans.removeBeanDefinition("writeDs");
                      beans.removeBeanDefinition("readDs");
                      beans.registerSingleton("writeDs", writer);
                      beans.registerSingleton("readDs", reader);
                    }))
        .run(
            context -> {
              assertThat(context).hasNotFailed();
              var health =
                  context.getBean(
                      org.springframework.boot.jdbc.health.DataSourceHealthIndicator.class);
              assertThat(health.health().getStatus())
                  .isEqualTo(org.springframework.boot.health.contributor.Status.UP);
              org.mockito.Mockito.verifyNoInteractions(reader);
            });
  }

  @Test
  void bindsApprovedBookingCachePolicyFromTheCentralYaml() {
    configuredRunner()
        .run(
            context -> {
              var environment = context.getEnvironment();
              assertThat(Duration.parse(environment.getProperty("booking.availability-cache.ttl")))
                  .isEqualTo(Duration.ofSeconds(2));
              assertThat(Duration.parse(environment.getProperty("booking.buyer-orders-cache.ttl")))
                  .isEqualTo(Duration.ofSeconds(10));
              assertThat(Duration.parse(environment.getProperty("booking.sales-summary-cache.ttl")))
                  .isEqualTo(Duration.ofSeconds(30));
              assertThat(
                      Duration.parse(environment.getProperty("booking.sales-statistics-cache.ttl")))
                  .isEqualTo(Duration.ofSeconds(30));
              assertThat(environment.getProperty("booking.availability-cache.key-prefix"))
                  .isEqualTo("flash-ticket:dev:booking:availability:v3:");
              assertThat(environment.getProperty("booking.buyer-orders-cache.key-prefix"))
                  .isEqualTo("flash-ticket:dev:booking:buyer-orders:v3:");
            });
  }

  private ApplicationContextRunner configuredRunner() {
    return new ApplicationContextRunner()
        .withInitializer(
            context -> {
              try {
                var path =
                    Path.of(System.getProperty("basedir", "."))
                        .resolve("src/main/resources/application.yaml");
                for (var source :
                    new YamlPropertySourceLoader().load("booking", new FileSystemResource(path))) {
                  context.getEnvironment().getPropertySources().addLast(source);
                }
              } catch (java.io.IOException e) {
                throw new IllegalStateException(e);
              }
            });
  }

  @Test
  void rabbitTemplateUsesTheConfiguredJsonConverterWithoutDeclaringTopology() {
    configuredRunner()
        .withConfiguration(
            AutoConfigurations.of(JacksonAutoConfiguration.class, RabbitAutoConfiguration.class))
        .withUserConfiguration(BookingJsonConfig.class, RabbitMqConfig.class)
        .withPropertyValues("RABBITMQ_HOST=broker.example.test", "RABBITMQ_PASSWORD=test-only")
        .run(
            context -> {
              assertThat(context).hasNotFailed().hasSingleBean(MessageConverter.class);
              var converter = context.getBean(MessageConverter.class);
              assertThat(context.getBean(RabbitTemplate.class).getMessageConverter())
                  .isSameAs(converter);
              assertThat(context.getBeansOfType(Queue.class)).isEmpty();
              assertThat(context.getBeansOfType(Exchange.class)).isEmpty();
              assertThat(context.getBeansOfType(Binding.class)).isEmpty();
              assertThat(context.getBeansOfType(RabbitAdmin.class)).isEmpty();
              var endpoint = new SimpleRabbitListenerEndpoint();
              endpoint.setId("error-probe");
              endpoint.setQueueNames("booking.sales-configured.q");
              endpoint.setAutoStartup(false);
              endpoint.setMessageListener(message -> {});
              var container =
                  context
                      .getBean(SimpleRabbitListenerContainerFactory.class)
                      .createListenerContainer(endpoint);
              assertThat(container.getErrorHandler()).isInstanceOf(BookingRabbitErrorHandler.class);
              assertThat(container.getAcknowledgeMode()).isEqualTo(AcknowledgeMode.MANUAL);
              container.destroy();
              var message = converter.toMessage(purchase(), new MessageProperties());
              var template = context.getBean(RabbitTemplate.class);
              var connectionFactory = context.getBean(CachingConnectionFactory.class);
              assertThat(connectionFactory.isPublisherConfirms()).isTrue();
              assertThat(connectionFactory.isSimplePublisherConfirms()).isFalse();
              assertThat(connectionFactory.isPublisherReturns()).isTrue();
              assertThat(template.isMandatoryFor(message)).isTrue();
              assertThat(template.getExchange()).isEqualTo("business.ex");
              var listener = context.getBean(RabbitProperties.class).getListener().getSimple();
              assertThat(listener.getAcknowledgeMode()).isEqualTo(AcknowledgeMode.MANUAL);
              assertThat(listener.getPrefetch()).isEqualTo(20);
              message.getMessageProperties().setInferredArgumentType(PurchaseSnapshot.class);
              assertThat(message.getMessageProperties().getContentType())
                  .isEqualTo("application/json");
              assertThat(converter.fromMessage(message)).isEqualTo(purchase());
              var tree = context.getBean(JsonMapper.class).readTree(message.getBody());
              assertThat(tree.get("subtotal").asString()).isEqualTo("200");
              assertThat(tree.get("frozenAt").asString()).isEqualTo("2026-10-24T00:00:00Z");
            });
  }

  @Test
  void redisClientBindsExternalConnectionPropertiesWithoutConnecting() {
    configuredRunner()
        .withConfiguration(AutoConfigurations.of(DataRedisAutoConfiguration.class))
        .withPropertyValues(
            "REDIS_HOST=cache.example.test", "REDIS_PORT=6380", "REDIS_PASSWORD=test-only")
        .run(
            context -> {
              assertThat(context).hasNotFailed().hasSingleBean(StringRedisTemplate.class);
              var factory = context.getBean(LettuceConnectionFactory.class);
              assertThat(factory.getHostName()).isEqualTo("cache.example.test");
              assertThat(factory.getPort()).isEqualTo(6380);
              assertThat(factory.getPassword()).isEqualTo("test-only");
              assertThat(factory.getClientConfiguration().getCommandTimeout())
                  .isEqualTo(Duration.ofSeconds(2));
              assertThat(
                      factory
                          .getClientConfiguration()
                          .getClientOptions()
                          .orElseThrow()
                          .getSocketOptions()
                          .getConnectTimeout())
                  .isEqualTo(Duration.ofSeconds(2));
              assertThat(context.getBean(StringRedisTemplate.class).getConnectionFactory())
                  .isSameAs(factory);
            });
  }
}
