package com.flashticket.booking_service.config;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.Statement;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.BeanDefinitionBuilder;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.context.ConfigurationPropertiesAutoConfiguration;
import org.springframework.boot.convert.ApplicationConversionService;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;

class BookingDataSourceConfigTests {
  @Test
  void routesUnnamedReadOnlyTransactionToReader() throws Exception {
    var writer = mock(HikariDataSource.class);
    var reader = mock(HikariDataSource.class);
    var writerConnection = mock(Connection.class);
    var readerConnection = mock(Connection.class);
    when(writer.getConnection()).thenReturn(writerConnection);
    when(reader.getConnection()).thenReturn(readerConnection);
    when(writerConnection.createStatement()).thenReturn(mock(Statement.class));
    when(readerConnection.createStatement()).thenReturn(mock(Statement.class));
    routingContext(writer, reader)
        .run(
            context -> {
              assertThat(context).hasNotFailed();
              var source = context.getBean("dataSource", DataSource.class);
              clearInvocations(writer, reader);
              TransactionSynchronizationManager.setCurrentTransactionReadOnly(true);
              try (var connection = source.getConnection();
                  var statement = connection.createStatement()) {
                statement.execute("select 1");
              }
              verify(reader).getConnection();
              verify(writer, never()).getConnection();
            });
  }

  @Test
  void routesOrdinaryTransactionToWriterDespiteLegacyName() throws Exception {
    var writer = mock(HikariDataSource.class);
    var reader = mock(HikariDataSource.class);
    var connection = mock(Connection.class);
    when(writer.getConnection()).thenReturn(connection);
    when(connection.createStatement()).thenReturn(mock(Statement.class));
    routingContext(writer, reader)
        .run(
            context -> {
              assertThat(context).hasNotFailed();
              var source = context.getBean("dataSource", DataSource.class);
              clearInvocations(writer, reader);
              TransactionSynchronizationManager.setActualTransactionActive(true);
              TransactionSynchronizationManager.setCurrentTransactionName("bookingAdminChartRead");
              TransactionSynchronizationManager.setCurrentTransactionReadOnly(false);
              try (var session = source.getConnection();
                  var statement = session.createStatement()) {
                statement.execute("select 1");
              }
              verify(writer).getConnection();
              verify(reader, never()).getConnection();
            });
  }

  @Test
  void routesSqlWithoutTransactionToWriter() throws Exception {
    var writer = mock(HikariDataSource.class);
    var reader = mock(HikariDataSource.class);
    var connection = mock(Connection.class);
    when(writer.getConnection()).thenReturn(connection);
    when(connection.createStatement()).thenReturn(mock(Statement.class));
    routingContext(writer, reader)
        .run(
            context -> {
              assertThat(context).hasNotFailed();
              var source = context.getBean("dataSource", DataSource.class);
              clearInvocations(writer, reader);
              assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
              new JdbcTemplate(source).execute("select 1");
              verify(writer).getConnection();
              verify(reader, never()).getConnection();
            });
  }

  @Test
  void defersPhysicalAcquisitionUntilStatement() throws Exception {
    var writer = mock(HikariDataSource.class);
    var reader = mock(HikariDataSource.class);
    var writerConnection = mock(Connection.class);
    var readerConnection = mock(Connection.class);
    when(writer.getConnection()).thenReturn(writerConnection);
    when(reader.getConnection()).thenReturn(readerConnection);
    when(writerConnection.getAutoCommit()).thenReturn(true);
    when(writerConnection.getTransactionIsolation())
        .thenReturn(Connection.TRANSACTION_READ_COMMITTED);
    when(writerConnection.createStatement()).thenReturn(mock(Statement.class));
    when(readerConnection.createStatement()).thenReturn(mock(Statement.class));
    routingContext(writer, reader)
        .run(
            context -> {
              assertThat(context).hasNotFailed();
              var source = context.getBean("dataSource", DataSource.class);
              // Không tính lần đọc default properties của writer lúc bootstrap.
              clearInvocations(writer, reader);
              try (var connection = source.getConnection()) {
                connection.setReadOnly(true);
                connection.setAutoCommit(false);
                connection.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
                verify(writer, never()).getConnection();
                verify(reader, never()).getConnection();
                TransactionSynchronizationManager.setCurrentTransactionReadOnly(true);
                try (var statement = connection.createStatement()) {
                  statement.execute("select 1");
                }
              }
              verify(reader).getConnection();
              verify(writer, never()).getConnection();
              verify(readerConnection).setReadOnly(true);
              verify(readerConnection).setAutoCommit(false);
              verify(readerConnection)
                  .setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            });
  }

  @Test
  void closesBothPoolsWithTheApplicationContext() {
    var writer = mock(HikariDataSource.class);
    var reader = mock(HikariDataSource.class);
    routingContext(writer, reader)
        .withInitializer(
            context ->
                context.addBeanFactoryPostProcessor(
                    factory -> factory.getBeanDefinition("dataSource").setLazyInit(true)))
        .run(context -> assertThat(context).hasNotFailed());
    verify(writer).close();
    verify(reader).close();
  }

  @Test
  void bindsWriteAndReadHikariProperties() {
    new ApplicationContextRunner()
        .withConfiguration(AutoConfigurations.of(ConfigurationPropertiesAutoConfiguration.class))
        .withUserConfiguration(BookingDataSourceConfig.class)
        .withInitializer(
            context ->
                context.addBeanFactoryPostProcessor(
                    factory -> factory.getBeanDefinition("dataSource").setLazyInit(true)))
        .withPropertyValues(
            "app.db.write.jdbc-url=jdbc:postgresql://writer.example.test:5432/booking_test",
            "app.db.write.username=test-login",
            "app.db.write.password=test-only",
            "app.db.write.maximum-pool-size=5",
            "app.db.write.minimum-idle=1",
            "app.db.write.connection-init-sql=SET ROLE booking_owner",
            "app.db.read.jdbc-url=jdbc:postgresql://reader.example.test:5432/booking_test",
            "app.db.read.username=test-login",
            "app.db.read.password=test-only",
            "app.db.read.maximum-pool-size=2",
            "app.db.read.minimum-idle=0",
            "app.db.read.connection-timeout=5000",
            "app.db.read.read-only=true",
            "app.db.read.connection-init-sql=SET ROLE booking_owner")
        .run(
            context -> {
              assertThat(context).hasNotFailed();
              assertThat(context).hasBean("writeDs").hasBean("readDs");
              var writer = context.getBean("writeDs", HikariDataSource.class);
              var reader = context.getBean("readDs", HikariDataSource.class);
              assertThat(writer.getJdbcUrl())
                  .isEqualTo("jdbc:postgresql://writer.example.test:5432/booking_test");
              assertThat(reader.getJdbcUrl())
                  .isEqualTo("jdbc:postgresql://reader.example.test:5432/booking_test");
              assertThat(writer.getMaximumPoolSize()).isEqualTo(5);
              assertThat(writer.getMinimumIdle()).isEqualTo(1);
              assertThat(reader.getMaximumPoolSize()).isEqualTo(2);
              assertThat(reader.getMinimumIdle()).isZero();
              assertThat(reader.isReadOnly()).isTrue();
              assertThat(reader.getConnectionTimeout()).isEqualTo(5000);
              assertThat(writer.getConnectionInitSql()).isEqualTo("SET ROLE booking_owner");
              assertThat(reader.getConnectionInitSql()).isEqualTo("SET ROLE booking_owner");
            });
  }

  @AfterEach
  void clearTransactionState() {
    TransactionSynchronizationManager.clear();
  }

  private ApplicationContextRunner routingContext(
      HikariDataSource writer, HikariDataSource reader) {
    return new ApplicationContextRunner()
        .withUserConfiguration(BookingDataSourceConfig.class)
        .withInitializer(
            context -> {
              context
                  .getBeanFactory()
                  .setConversionService(ApplicationConversionService.getSharedInstance());
              context.addBeanFactoryPostProcessor(
                  factory -> {
                    var beans = (DefaultListableBeanFactory) factory;
                    String writerName = "writeDs";
                    String readerName = "readDs";
                    beans.removeBeanDefinition(writerName);
                    beans.removeBeanDefinition(readerName);
                    var writerDefinition =
                        BeanDefinitionBuilder.genericBeanDefinition(
                                HikariDataSource.class, () -> writer)
                            .setDestroyMethodName("close")
                            .getBeanDefinition();
                    writerDefinition.setDefaultCandidate(false);
                    beans.registerBeanDefinition(writerName, writerDefinition);
                    var readerDefinition =
                        BeanDefinitionBuilder.genericBeanDefinition(
                                HikariDataSource.class, () -> reader)
                            .setDestroyMethodName("close")
                            .getBeanDefinition();
                    readerDefinition.setDefaultCandidate(false);
                    beans.registerBeanDefinition(readerName, readerDefinition);
                  });
            });
  }
}
