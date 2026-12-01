package com.flashticket.event_service.web;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.sql.SQLException;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.mock.web.MockHttpServletRequest;
import tools.jackson.databind.json.JsonMapper;

class EventErrorsTests {
  private final EventErrors errors =
      new EventErrors(new ProblemResponses(JsonMapper.builder().build()));

  @Test
  void storageFailureLogsSafeCauseAndPreserves503() {
    var logger = (Logger) LoggerFactory.getLogger(EventErrors.class);
    var appender = new ListAppender<ILoggingEvent>();
    appender.setContext(logger.getLoggerContext());
    appender.start();
    logger.addAppender(appender);
    try {
      var cause = new SQLException("SENTINEL_DB_MESSAGE", "08001", 7);
      var failure = new UncategorizedSQLException("read", "SELECT SENTINEL_SQL", cause);

      var response = errors.database(failure, new MockHttpServletRequest());

      assertThat(response.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
      assertThat(response.getBody()).isNotNull();
      assertThat(response.getBody().code()).isEqualTo("STORAGE_UNAVAILABLE");
      assertThat(appender.list).hasSize(1);

      var event = appender.list.getFirst();
      var fields =
          event.getKeyValuePairs().stream()
              .collect(Collectors.toMap(pair -> pair.key, pair -> String.valueOf(pair.value)));
      assertThat(fields)
          .containsEntry("errorType", "SQLException")
          .containsEntry("errorCode", "SQLSTATE_08001");
      assertThat(fields.values())
          .doesNotContain("SENTINEL_DB_MESSAGE", "SELECT SENTINEL_SQL");
      assertThat(event.getFormattedMessage())
          .doesNotContain("SENTINEL_DB_MESSAGE", "SELECT SENTINEL_SQL");
      assertThat(event.getThrowableProxy()).isNull();
    } finally {
      logger.detachAppender(appender);
      appender.stop();
    }
  }
}
