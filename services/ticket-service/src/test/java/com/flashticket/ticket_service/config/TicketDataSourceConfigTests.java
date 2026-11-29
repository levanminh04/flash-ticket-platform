package com.flashticket.ticket_service.config;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.Statement;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.LazyConnectionDataSourceProxy;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionSynchronizationManager;

class TicketDataSourceConfigTests {
  private final ApplicationContextRunner runner =
      new ApplicationContextRunner()
          .withInitializer(new ConfigDataApplicationContextInitializer())
          .withConfiguration(AutoConfigurations.of(DataSourceAutoConfiguration.class))
          .withUserConfiguration(TicketDataSourceConfig.class)
          .withPropertyValues(
              "spring.config.location=classpath:service-config/application.yaml",
              "PG_RW_HOST=writer.fixture",
              "PG_RO_HOST=reader.fixture",
              "PG_DB=ticket_test_c1",
              "PG_USER=fixture",
              "PG_PASSWORD=fixture-only");
  private HikariDataSource write;
  private HikariDataSource read;
  private Connection writerConnection;
  private Connection readerConnection;

  @BeforeEach
  void setUp() throws Exception {
    write = mock(HikariDataSource.class);
    read = mock(HikariDataSource.class);
    writerConnection = mock(Connection.class);
    readerConnection = mock(Connection.class);
    when(write.getConnection()).thenReturn(writerConnection);
    when(read.getConnection()).thenReturn(readerConnection);
    for (Connection connection : new Connection[] {writerConnection, readerConnection}) {
      when(connection.getAutoCommit()).thenReturn(true);
      when(connection.getTransactionIsolation()).thenReturn(Connection.TRANSACTION_READ_COMMITTED);
      when(connection.createStatement()).thenReturn(mock(Statement.class));
    }
  }

  @AfterEach
  void clearTransactionContext() {
    TransactionSynchronizationManager.clear();
  }

  @Test
  void bindsBothPoolsAndRetainsSchemaRoleTlsAndBudget() throws Exception {
    runner.run(
        context -> {
          assertThat(context).hasNotFailed().hasBean("writeDs").hasBean("readDs");
          var writer = context.getBean("writeDs", HikariDataSource.class);
          var reader = context.getBean("readDs", HikariDataSource.class);
          assertThat(writer.getJdbcUrl())
              .isEqualTo("jdbc:postgresql://writer.fixture:5432/ticket_test_c1");
          assertThat(reader.getJdbcUrl())
              .isEqualTo("jdbc:postgresql://reader.fixture:5432/ticket_test_c1");
          assertThat(writer.getMaximumPoolSize()).isEqualTo(5);
          assertThat(reader.getMaximumPoolSize()).isEqualTo(2);
          assertThat(writer.getMinimumIdle()).isEqualTo(1);
          assertThat(reader.getMinimumIdle()).isZero();
          for (var pool : new HikariDataSource[] {writer, reader}) {
            assertThat(pool.getUsername()).isEqualTo("fixture");
            assertThat(pool.getPassword()).isEqualTo("fixture-only");
            assertThat(pool.getSchema()).isEqualTo("ticket_schema");
            assertThat(pool.getConnectionInitSql()).isEqualTo("SET ROLE ticket_owner");
            assertThat(pool.getConnectionTimeout()).isEqualTo(5000);
            assertThat(pool.isAutoCommit()).isTrue();
            assertThat(pool.getTransactionIsolation()).isEqualTo("TRANSACTION_READ_COMMITTED");
            assertThat(pool.getDataSourceProperties()).containsEntry("sslmode", "require");
            assertThat(pool.isRunning()).isFalse();
          }
          assertThat(writer.getDataSourceProperties()).containsEntry("targetServerType", "primary");
          assertThat(reader.getDataSourceProperties())
              .containsEntry("targetServerType", "secondary");
          assertThat(reader.isReadOnly()).isTrue();
        });
    runner
        .withPropertyValues("PG_WRITE_POOL_SIZE=3", "PG_READ_POOL_SIZE=1")
        .run(
            context -> {
              assertThat(context).hasNotFailed();
              assertThat(context.getBean("writeDs", HikariDataSource.class).getMaximumPoolSize())
                  .isEqualTo(3);
              assertThat(context.getBean("readDs", HikariDataSource.class).getMaximumPoolSize())
                  .isEqualTo(1);
            });
    runner
        .withPropertyValues("PG_READ_POOL_SIZE=0")
        .run(context -> assertThat(context).hasFailed());
  }

  @Test
  void readOnlyTransactionSelectsRead() throws Exception {
    runner.run(
        context -> {
          assertThat(context).hasBean("writeDs").hasBean("readDs");
          DataSource lazy =
              ReflectionTestUtils.invokeMethod(
                  new TicketDataSourceConfig(), "dataSource", write, read);
          TransactionSynchronizationManager.setActualTransactionActive(true);
          TransactionSynchronizationManager.setCurrentTransactionReadOnly(true);
          TransactionSynchronizationManager.setCurrentTransactionName("not-the-old-marker");
          new JdbcTemplate(lazy).execute("SELECT 1");
          verify(read).getConnection();
          verifyNoInteractions(write);
        });
  }

  @Test
  void ordinaryTransactionSelectsWrite() throws Exception {
    runner.run(
        context -> {
          assertThat(context).hasBean("writeDs").hasBean("readDs");
          DataSource lazy =
              ReflectionTestUtils.invokeMethod(
                  new TicketDataSourceConfig(), "dataSource", write, read);
          TransactionSynchronizationManager.setActualTransactionActive(true);
          TransactionSynchronizationManager.setCurrentTransactionReadOnly(false);
          TransactionSynchronizationManager.setCurrentTransactionName("ticketListRead");
          new JdbcTemplate(lazy).execute("SELECT 1");
          verify(write).getConnection();
          verifyNoInteractions(read);
        });
  }

  @Test
  void jdbcWithoutTransactionSelectsWrite() throws Exception {
    runner.run(
        context -> {
          assertThat(context).hasBean("writeDs").hasBean("readDs");
          DataSource lazy =
              ReflectionTestUtils.invokeMethod(
                  new TicketDataSourceConfig(), "dataSource", write, read);
          new JdbcTemplate(lazy).execute("SELECT 1");
          verify(write).getConnection();
          verifyNoInteractions(read);
        });
  }

  @Test
  void requestConnectionRemainsLazyUntilStatement() throws Exception {
    runner.run(
        context -> {
          assertThat(context).hasBean("writeDs").hasBean("readDs");
          DataSource lazy =
              ReflectionTestUtils.invokeMethod(
                  new TicketDataSourceConfig(), "dataSource", write, read);
          try (var empty = lazy.getConnection()) {
            empty.commit();
          }
          try (var connection = lazy.getConnection()) {
            verifyNoInteractions(write, read);
            connection.setAutoCommit(false);
            connection.setReadOnly(true);
            connection.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            TransactionSynchronizationManager.setCurrentTransactionReadOnly(true);
            try (var statement = connection.createStatement()) {
              statement.execute("SELECT 1");
            }
            verify(read).getConnection();
            verify(readerConnection)
                .setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            verify(readerConnection).setReadOnly(true);
            verify(readerConnection).setAutoCommit(false);
            verifyNoInteractions(write);
          }
        });
  }

  @Test
  void databaseHealthUsesOnlyWritePool() throws Exception {
    when(writerConnection.isValid(anyInt())).thenReturn(true);
    var metadata = mock(java.sql.DatabaseMetaData.class);
    when(writerConnection.getMetaData()).thenReturn(metadata);
    when(metadata.getDatabaseProductName()).thenReturn("PostgreSQL");
    var health = new TicketDataSourceConfig().dbHealthContributor(write).health();
    assertThat(health.getStatus().getCode()).isEqualTo("UP");
    verify(write, atLeastOnce()).getConnection();
    verifyNoInteractions(read);
  }

  @Test
  void newConfigurationRetiresEveryReplicaGateBean() throws Exception {
    runner
        .withPropertyValues("TICKET_LIST_REPLICA_ENABLED=false")
        .run(
            context -> {
              assertThat(context).hasNotFailed().hasBean("writeDs").hasBean("readDs");
              assertThat(context.getBean(DataSource.class))
                  .isInstanceOf(LazyConnectionDataSourceProxy.class);
              for (String old :
                  new String[] {
                    "ticketWriterDataSource",
                    "ticketListReaderDataSource",
                    "ticketListReadTransactionTemplate",
                    "ticketListReplicaScheduler",
                    "ticketListReplicaHealth"
                  }) {
                assertThat(context).doesNotHaveBean(old);
              }
            });
  }
}
