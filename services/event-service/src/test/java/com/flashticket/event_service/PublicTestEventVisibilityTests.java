package com.flashticket.event_service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;

import com.flashticket.event_service.persistence.EventRepository;
import com.flashticket.event_service.persistence.SeatMapRepository;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;

class PublicTestEventVisibilityTests {
  @Test
  void demoFilterIsOptionalAndRecognizesTestPrefix() {
    var repository = new EventRepository(mock(JdbcTemplate.class), mock(SeatMapRepository.class));
    assertThat(repository.hiddenFromPublic("[Test] Concert")).isFalse();
    ReflectionTestUtils.setField(repository, "hideTestEvents", true);
    assertThat(repository.hiddenFromPublic("  [TEST] Concert")).isTrue();
    assertThat(repository.hiddenFromPublic("Concert [Test]")).isFalse();
    assertThat(repository.hiddenFromPublic("Real concert")).isFalse();
    assertThat(repository.hiddenFromPublic("[K6 TEST — KHÔNG THANH TOÁN] pilot")).isTrue();
    assertThat(repository.hiddenFromPublic("test seatmap")).isTrue();
    assertThat(repository.hiddenFromPublic("k6-pilot")).isTrue();
  }

  @Test
  void homeAggregatesExcludeTestEventsWhileEnabled() {
    var jdbc = mock(org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate.class);
    org.mockito.Mockito.when(
            jdbc.queryForObject(
                org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.anyMap(),
                org.mockito.ArgumentMatchers.eq(Long.class)))
        .thenReturn(0L);
    var repository = new EventRepository(mock(JdbcTemplate.class), mock(SeatMapRepository.class));
    ReflectionTestUtils.setField(repository, "jdbc", jdbc);
    ReflectionTestUtils.setField(repository, "hideTestEvents", true);
    repository.homeDiscovery();
    var queries =
        mockingDetails(jdbc).getInvocations().stream()
            .map(invocation -> invocation.getArguments()[0])
            .filter(String.class::isInstance)
            .map(String.class::cast)
            .filter(sql -> sql.contains("FROM event_schema.tbl_events e"))
            .toList();
    assertThat(queries).hasSize(5);
    assertThat(queries)
        .allSatisfy(sql -> assertThat(sql).contains("lower(ltrim(e.title)) NOT LIKE '[test]%"));
  }
}
