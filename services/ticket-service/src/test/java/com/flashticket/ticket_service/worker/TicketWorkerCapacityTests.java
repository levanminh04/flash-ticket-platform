package com.flashticket.ticket_service.worker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

import com.flashticket.ticket_service.application.TicketService;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.convert.ApplicationConversionService;
import org.springframework.boot.convert.DurationStyle;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.io.FileSystemResource;
import org.springframework.scheduling.annotation.Scheduled;

class TicketWorkerCapacityTests {
  @Test
  void preservesLegacyTicketJobDefaults() throws Exception {
    try (var context = new AnnotationConfigApplicationContext()) {
      context
          .getBeanFactory()
          .setConversionService(ApplicationConversionService.getSharedInstance());
      for (var source :
          new YamlPropertySourceLoader()
              .load(
                  "ticket", new FileSystemResource(Path.of("src/main/resources/application.yaml"))))
        context.getEnvironment().getPropertySources().addLast(source);
      context
          .getEnvironment()
          .getPropertySources()
          .addFirst(
              new MapPropertySource(
                  "worker-fixture",
                  Map.of("TICKET_BUSINESS_ENABLED", "true", "TICKET_WORKERS_ENABLED", "true")));
      var tickets = mock(TicketService.class);
      var outbox = mock(TicketOutboxPublisher.class);
      var delivery = mock(TicketDeliveryWorker.class);
      context.getBeanFactory().registerSingleton("tickets", tickets);
      context.getBeanFactory().registerSingleton("outbox", outbox);
      context.getBeanFactory().registerSingleton("delivery", delivery);
      context.register(TicketJobs.class);
      context.refresh();
      var worker = context.getBean(TicketJobs.class);
      worker.publish();
      worker.deliver();
      worker.cancel();
      verify(outbox).publishBatch(20);
      verify(delivery).deliverBatch(20);
      verify(tickets).voidCancelled(20);
      for (String job : new String[] {"publish", "deliver", "cancel"}) {
        String delay =
            context
                .getEnvironment()
                .resolveRequiredPlaceholders(
                    TicketJobs.class
                        .getMethod(job)
                        .getAnnotation(Scheduled.class)
                        .fixedDelayString());
        assertThat(DurationStyle.detectAndParse(delay)).as(job).isEqualTo(Duration.ofSeconds(1));
      }
    }
  }

  @Test
  void separatesOutboxFromDeliveryAndCancellation() throws Exception {
    try (var context = new AnnotationConfigApplicationContext()) {
      context
          .getBeanFactory()
          .setConversionService(ApplicationConversionService.getSharedInstance());
      for (var source :
          new YamlPropertySourceLoader()
              .load(
                  "ticket", new FileSystemResource(Path.of("src/main/resources/application.yaml"))))
        context.getEnvironment().getPropertySources().addLast(source);
      context
          .getEnvironment()
          .getPropertySources()
          .addFirst(
              new MapPropertySource(
                  "worker-fixture",
                  Map.of(
                      "TICKET_BUSINESS_ENABLED",
                      "true",
                      "TICKET_WORKERS_ENABLED",
                      "true",
                      "TICKET_OUTBOX_BATCH_SIZE",
                      "100",
                      "TICKET_OUTBOX_POLL_DELAY",
                      "20ms")));
      var tickets = mock(TicketService.class);
      var outbox = mock(TicketOutboxPublisher.class);
      var delivery = mock(TicketDeliveryWorker.class);
      context.getBeanFactory().registerSingleton("tickets", tickets);
      context.getBeanFactory().registerSingleton("outbox", outbox);
      context.getBeanFactory().registerSingleton("delivery", delivery);
      context.register(TicketJobs.class);
      context.refresh();
      var worker = context.getBean(TicketJobs.class);
      // Lỗi relay vẫn phải được cô lập; không tăng batch của delivery/cancel.
      doThrow(new IllegalStateException("fixture broker unavailable"))
          .when(outbox)
          .publishBatch(100);
      worker.publish();
      worker.deliver();
      worker.cancel();
      verify(outbox).publishBatch(100);
      verify(delivery).deliverBatch(20);
      verify(tickets).voidCancelled(20);
      String delay =
          context
              .getEnvironment()
              .resolveRequiredPlaceholders(
                  TicketJobs.class
                      .getMethod("publish")
                      .getAnnotation(Scheduled.class)
                      .fixedDelayString());
      assertThat(DurationStyle.detectAndParse(delay)).isEqualTo(Duration.ofMillis(20));
      for (String job : new String[] {"deliver", "cancel"}) {
        String backgroundDelay =
            context
                .getEnvironment()
                .resolveRequiredPlaceholders(
                    TicketJobs.class
                        .getMethod(job)
                        .getAnnotation(Scheduled.class)
                        .fixedDelayString());
        assertThat(DurationStyle.detectAndParse(backgroundDelay))
            .as(job)
            .isEqualTo(Duration.ofSeconds(1));
      }
      assertThat(
              context
                  .getEnvironment()
                  .getProperty("spring.task.scheduling.pool.size", Integer.class))
          .isEqualTo(3);
    }
  }
}
