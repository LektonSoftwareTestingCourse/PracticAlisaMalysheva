package com.processing.cardmanagement.it;

import com.processing.cardmanagement.config.MapperConfig;
import com.processing.cardmanagement.exceptions.PanCollisionException;
import com.processing.cardmanagement.mappers.CardExpiryDateMapper;
import com.processing.cardmanagement.models.Card;
import com.processing.cardmanagement.models.CardStatus;
import com.processing.cardmanagement.repositories.CardJpaRepository;
import com.processing.cardmanagement.repositories.CardRepository;
import com.processing.cardmanagement.repositories.CardRepositoryPersistenceAdapter;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.time.YearMonth;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Интеграционный тест персистентности карт (задание 1)
 *
 * Выполняется на реальном PostgreSQL в Testcontainers. Схема создаётся
 * миграциями Flyway V5.1–V5.8, включая частичный уникальный индекс
 * {@code uk_cards_pan ... WHERE status != 'DELETED'} из V5.8.
 */
@DataJpaTest
@Testcontainers
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(properties = {
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.flyway.enabled=true"
})
@Import({CardRepositoryPersistenceAdapter.class, CardExpiryDateMapper.class, MapperConfig.class})
class CardRepositoryIT {

    private static final AtomicInteger SEQ = new AtomicInteger(100_000_000);
    private static final String BIN = "400000";

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    @Autowired
    private CardRepository repository;

    @Autowired
    private CardJpaRepository jpaRepository;

    @PersistenceContext
    private EntityManager entityManager;

    @BeforeEach
    void cleanDatabase() {
        entityManager.createNativeQuery("TRUNCATE TABLE cards CASCADE").executeUpdate();
        entityManager.flush();
    }

    @Test
    void shouldCreateAndFindCard() {
        Card card = newCard(uniquePan());

        repository.create(card);
        Optional<Card> found = repository.findByPan(card.pan());

        assertThat(found).isPresent();
        assertThat(found.get().status()).isEqualTo(CardStatus.ACTIVE);
        assertThat(found.get().pan()).isEqualTo(card.pan());
        assertThat(found.get().bin()).isEqualTo(BIN);
        assertThat(found.get().availableBalance()).isEqualByComparingTo(card.availableBalance());
        assertThat(found.get().expiryDate()).isEqualTo(card.expiryDate());
    }

    @Test
    void shouldRejectDuplicateActivePan() {
        String pan = uniquePan();
        repository.create(newCard(pan));

        assertThatThrownBy(() -> repository.create(newCard(pan)))
                .isInstanceOf(PanCollisionException.class);
    }

    @Test
    void shouldAllowReusingPanOfDeletedCard() {
        String pan = uniquePan();
        Card active = repository.create(newCard(pan));

        Card deleted = repository.update(active.deleted());
        assertThat(deleted.status()).isEqualTo(CardStatus.DELETED);
        // Принудительно применяем UPDATE статуса до INSERT новой карты
        // порядок flush в Hibernate (INSERT раньше UPDATE) иначе дал бы коллизию
        // по частичному индексу, хотя в БД удалённая строка уже не учитывается
        entityManager.flush();

        // PAN удалённой карты можно переиспользовать
        // частичный индекс uk_cards_pan WHERE status != 'DELETED' не мешает новой вставке
        Card reused = repository.create(newCard(pan));

        assertThat(reused.pan()).isEqualTo(pan);
        assertThat(reused.status()).isEqualTo(CardStatus.ACTIVE);
    }

    /** PAN из 16 цифр, уникальный для каждого теста */
    private static String uniquePan() {
        StringBuilder builder = new StringBuilder(BIN);
        for (int i = 0; i < 10; i++) {
            builder.append((SEQ.incrementAndGet() + i) % 10);
        }
        return builder.toString();
    }

    /** Создаёт модель карты со статусом ACTIVE и валидными лимитами */
    private static Card newCard(String pan) {
        return new Card(
                UUID.randomUUID(),
                pan,
                BIN,
                "TEST CARDHOLDER",
                YearMonth.now().plusYears(3),
                CardStatus.ACTIVE,
                "643",
                new BigDecimal("15000000"),
                new BigDecimal("300000000"),
                new BigDecimal("100000000"),
                "ISS001"
        );
    }
}
