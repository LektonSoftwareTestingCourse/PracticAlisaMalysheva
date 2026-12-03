package com.processing.authorization.it;

import com.processing.authorization.repositories.LimitUsageRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.test.context.TestPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Интеграционный тест атомарного upsert лимитов (задание 2)
 *
 * Тестируется нативный SQL {@code INSERT ... ON CONFLICT (pan, usage_date)
 * DO UPDATE} на реальном PostgreSQL. Схема таблицы {@code limit_usage}
 * создаётся Hibernate ({@code ddl-auto: update}), Flyway управляет только
 * последовательностью {@code rrn_seq}.
 */
@DataJpaTest
@Testcontainers
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(properties = {
        "spring.jpa.hibernate.ddl-auto=update",
        "spring.flyway.enabled=true"
})
class LimitUsageRepositoryIT {

    private static final AtomicInteger SEQ = new AtomicInteger(100_000_000);
    private static final BigDecimal AMOUNT = new BigDecimal("1000");
    private static final BigDecimal DAILY_LIMIT = new BigDecimal("100000");
    private static final BigDecimal MONTHLY_LIMIT = new BigDecimal("1000000");

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    @Autowired
    private LimitUsageRepository repository;

    @PersistenceContext
    private EntityManager entityManager;

    @BeforeEach
    void cleanDatabase() {
        entityManager.createNativeQuery("TRUNCATE TABLE limit_usage RESTART IDENTITY CASCADE")
                .executeUpdate();
        entityManager.flush();
    }

    @Test
    void shouldInsertLimitUsageOnFirstUpsert() {
        String pan = uniquePan();
        LocalDate date = LocalDate.now();

        int result = repository.upsertLimitUsage(pan, date, AMOUNT, DAILY_LIMIT, MONTHLY_LIMIT);

        assertThat(result).isEqualTo(1);
        LimitUsageRow row = findRow(pan, date);
        assertThat(row).isNotNull();
        assertThat(row.daily()).isEqualByComparingTo(AMOUNT);
        assertThat(row.monthly()).isEqualByComparingTo(AMOUNT);
    }

    @Test
    void shouldAccumulateAmountsAtomicallyOnRepeatedUpsert() {
        String pan = uniquePan();
        LocalDate date = LocalDate.now();

        int first = repository.upsertLimitUsage(pan, date, AMOUNT, DAILY_LIMIT, MONTHLY_LIMIT);
        int second = repository.upsertLimitUsage(pan, date, AMOUNT, DAILY_LIMIT, MONTHLY_LIMIT);

        assertThat(first).isEqualTo(1);
        assertThat(second).isEqualTo(1);
        // Одна строка на пару (pan, usage_date), суммы накоплены без потерь
        LimitUsageRow row = findRow(pan, date);
        assertThat(row).isNotNull();
        assertThat(row.daily()).isEqualByComparingTo(AMOUNT.add(AMOUNT));
        assertThat(row.monthly()).isEqualByComparingTo(AMOUNT.add(AMOUNT));
    }

    @Test
    void shouldRejectUpsertExceedingDailyLimit() {
        String pan = uniquePan();
        LocalDate date = LocalDate.now();
        BigDecimal tooBig = DAILY_LIMIT.add(BigDecimal.ONE);

        int result = repository.upsertLimitUsage(pan, date, tooBig, DAILY_LIMIT, MONTHLY_LIMIT);

        assertThat(result).isZero();
        assertThat(findRow(pan, date)).isNull();
    }

    @Test
    void shouldNotChangeStateWhenUpsertExceedsLimit() {
        String pan = uniquePan();
        LocalDate date = LocalDate.now();

        // Заполняем запись ровно до дневного лимита
        assertThat(repository.upsertLimitUsage(pan, date, DAILY_LIMIT, DAILY_LIMIT, MONTHLY_LIMIT))
                .isEqualTo(1);

        // Следующая операция превысила бы лимит - обновления не происходит
        int result = repository.upsertLimitUsage(pan, date, BigDecimal.ONE, DAILY_LIMIT, MONTHLY_LIMIT);

        assertThat(result).isZero();
        LimitUsageRow row = findRow(pan, date);
        assertThat(row).isNotNull();
        assertThat(row.daily()).isEqualByComparingTo(DAILY_LIMIT);
    }

    /** PAN из 16 цифр, уникальный для каждого теста */
    private static String uniquePan() {
        StringBuilder builder = new StringBuilder("400000");
        for (int i = 0; i < 10; i++) {
            builder.append((SEQ.incrementAndGet() + i) % 10);
        }
        return builder.toString();
    }

    @SuppressWarnings("unchecked")
    private LimitUsageRow findRow(String pan, LocalDate date) {
        List<Object[]> rows = entityManager.createNativeQuery(
                        "SELECT daily_amount, monthly_amount FROM limit_usage "
                                + "WHERE pan = :pan AND usage_date = :date")
                .setParameter("pan", pan)
                .setParameter("date", date)
                .getResultList();
        if (rows.isEmpty()) {
            return null;
        }
        Object[] row = rows.get(0);
        return new LimitUsageRow((BigDecimal) row[0], (BigDecimal) row[1]);
    }

    /** Строка таблицы limit_usage, прочитанная нативным запросом */
    private record LimitUsageRow(BigDecimal daily, BigDecimal monthly) {
    }
}
