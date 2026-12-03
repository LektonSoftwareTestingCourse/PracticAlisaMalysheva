package com.processing.transactionlogger.it;

import com.processing.common.dto.transactionlogger.TransactionRequest;
import com.processing.common.dto.transactionlogger.TransactionStatus;
import com.processing.transactionlogger.config.RabbitMQConfig;
import com.processing.transactionlogger.repository.TransactionRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.AmqpAdmin;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.core.QueueInformation;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.RabbitMQContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * Интеграционный тест поведения брокера при недесериализуемом сообщении
 * (практика 6, задание 4): poison message уходит в DLQ, не блокируя поток,
 * а сервис продолжает обрабатывать валидные сообщения.
 */
@SpringBootTest
@Testcontainers
class TransactionLoggerIT {

    // SimpleMessageConverter читает trust.all из системного свойства/переменной окружения
    // поэтому выставляем его до загрузки контекста
    // чтобы валидное Java-сериализованное сообщение десериализовалось
    static {
        System.setProperty("spring.amqp.deserialization.trust.all", "true");
    }

    private static final AtomicInteger SEQ = new AtomicInteger(100_000);

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    @Container
    @ServiceConnection
    static RabbitMQContainer rabbit = new RabbitMQContainer("rabbitmq:3.13-management");

    @Autowired
    private RabbitTemplate rabbitTemplate;

    @Autowired
    private AmqpAdmin amqpAdmin;

    @Autowired
    private TransactionRepository transactionRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @BeforeEach
    void cleanState() {
        // Очистка данных в начале теста: очереди и таблица транзакций
        amqpAdmin.purgeQueue(RabbitMQConfig.QUEUE);
        amqpAdmin.purgeQueue(RabbitMQConfig.DLQ_QUEUE);
        jdbcTemplate.execute("TRUNCATE TABLE transactions RESTART IDENTITY CASCADE");
    }

    @Test
    void shouldRoutePoisonMessageToDlqAndKeepProcessing() {
        // Диагностика существования DLQ
        QueueInformation dlqInfo = amqpAdmin.getQueueInfo(RabbitMQConfig.DLQ_QUEUE);
        QueueInformation mainInfo = amqpAdmin.getQueueInfo(RabbitMQConfig.QUEUE);
        assertThat(dlqInfo).as("DLQ queue must be declared by test topology").isNotNull();
        assertThat(mainInfo).as("main queue must be declared").isNotNull();

        // Act 1: публикуем недесериализуемые байты
        rabbitTemplate.send(RabbitMQConfig.EXCHANGE, RabbitMQConfig.ROUTING_KEY, poisonMessage());

        // Assert 1: сообщение быстро попадает в DLQ
        await().atMost(15, java.util.concurrent.TimeUnit.SECONDS)
                .pollInterval(200, java.util.concurrent.TimeUnit.MILLISECONDS)
                .untilAsserted(() ->
                        assertThat(amqpAdmin.getQueueInfo(RabbitMQConfig.DLQ_QUEUE).getMessageCount())
                                .isGreaterThan(0));

        // Assert 2: основная очередь пуста - невалидное сообщение не блокирует поток
        assertThat(amqpAdmin.getQueueInfo(RabbitMQConfig.QUEUE).getMessageCount()).isZero();

        // Act 2: сервис жив - публикуем валидное сообщение
        TransactionRequest valid = validRequest();
        rabbitTemplate.convertAndSend(RabbitMQConfig.EXCHANGE, RabbitMQConfig.ROUTING_KEY, valid);

        // Assert 3: валидное сообщение обрабатывается и сохраняется в БД
        await().atMost(15, java.util.concurrent.TimeUnit.SECONDS)
                .pollInterval(200, java.util.concurrent.TimeUnit.MILLISECONDS)
                .untilAsserted(() ->
                        assertThat(transactionRepository.findById(valid.id())).isPresent());

        assertThat(amqpAdmin.getQueueInfo(RabbitMQConfig.QUEUE).getMessageCount()).isZero();
    }

    /**
     * Сообщение, которое нельзя десериализовать. Провод использует Java-сериализацию
     * поэтому «битый JSON» отправляется как байты, не являющиеся сериализованным объектом
     * конвертер не сможет их прочитать и отбракует сообщение при первой доставке
     */
    private static Message poisonMessage() {
        return MessageBuilder.withBody("not-a-serialized-transaction".getBytes(StandardCharsets.UTF_8))
                .setContentType(MessageProperties.CONTENT_TYPE_SERIALIZED_OBJECT)
                .setContentEncoding(StandardCharsets.UTF_8.name())
                .build();
    }

    /** Собирает валидный {@link TransactionRequest}, сериализуемый как объект */
    private static TransactionRequest validRequest() {
        String pan = "4000" + String.format("%012d", Math.floorMod(SEQ.incrementAndGet(), 1_000_000_000_000L));
        String stan = String.format("%06d", Math.floorMod(SEQ.incrementAndGet(), 1_000_000));
        return new TransactionRequest(
                UUID.randomUUID(),
                "0110",
                stan,
                "012345678901",
                pan,
                "000000",
                new BigDecimal("1000"),
                "643",
                "TERM0001",
                "POS",
                "MERCH0000000002",
                "5045",
                "ACQ002",
                "ISS001",
                new BigDecimal("0"),
                TransactionStatus.APPROVED,
                null,
                "TEST01",
                12,
                Instant.now(),
                Instant.now()
        );
    }

    /** Декларирует DLQ-топологию, которую в Switch объявляет конфигурация */
    @TestConfiguration
    static class DlqTopologyConfig {

        @Bean
        public DirectExchange smpTransactionsDlx() {
            return new DirectExchange(RabbitMQConfig.DLX_EXCHANGE, true, false);
        }

        @Bean
        public Queue transactionLogDlq() {
            return QueueBuilder.durable(RabbitMQConfig.DLQ_QUEUE)
                    .ttl(60_000)
                    .build();
        }

        @Bean
        public Binding dlqBinding(DirectExchange smpTransactionsDlx, Queue transactionLogDlq) {
            return BindingBuilder.bind(transactionLogDlq)
                    .to(smpTransactionsDlx)
                    .with(RabbitMQConfig.DLQ_ROUTING_KEY);
        }
    }
}
