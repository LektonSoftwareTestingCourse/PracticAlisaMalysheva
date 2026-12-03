# Практика 6. Интеграционное тестирование с PostgreSQL и RabbitMQ в Testcontainers

**Артефакт**: интеграционные тесты сервисов СМП + сквозной проход транзакции
**Ветка**: `practice-6`
**Статус CI**: зелёный - job `integration-tests`, двойной прогон `mvn verify` успешен (см. раздел «Результаты»)

---

## 1. Граница уровней: unit vs интеграционные тесты

В практике 4 (unit-тесты) стыки с БД подменялись моками - проверялась логика сервиса,
а не реальное взаимодействие с PostgreSQL/RabbitMQ. В этой практике те же стыки
тестируются «как есть»: БД и брокер поднимаются в реальных контейнерах Testcontainers,
unmanaged-зависимости заменяются заглушками WireMock.

**Обязательный пример - `upsertLimitUsage`:**

- практика 4: в `AuthServiceImplSimpleTest` метод `upsertLimitUsage` был моком
  (`Mockito`), проверялась только логика вызова и обработки результата;
- практика 6: `LimitUsageRepositoryIT` вызывает настоящий нативный SQL
  `INSERT ... ON CONFLICT (pan, usage_date) DO UPDATE` на реальном PostgreSQL -
  проверяется атомарное наращивание сумм, отсутствие дубликатов и граница лимита.

| Проверка                                             | Unit (пр. 4)    | Интеграционный (пр. 6)   |
|------------------------------------------------------|-----------------|--------------------------|
| Логика `AuthServiceImpl` (какой код вернуть при 0/1) | мок репозитория | -                        |
| SQL `ON CONFLICT ... DO UPDATE` - атомарность        | мок             | `LimitUsageRepositoryIT` |
| Персистентность карт, частичный индекс V5.8          | -               | `CardRepositoryIT`       |
| Poison message → DLQ (брокер)                        | -               | `TransactionLoggerIT`    |
| Сквозной проход с реальными БД и брокером            | -               | `TransactionChainIT`     |

### Почему H2 это не поймал бы (задание 1)

Миграция V5.8 создаёт **частичный уникальный индекс** `uk_cards_pan ON cards (pan)
WHERE status != 'DELETED'`. Проверка по каждой ветке `CardRepositoryIT` на H2:

- **Round-trip**: на H2 **прошёл бы**, но по совпадению - базовое «сохранил/прочитал»
  не отличает полный индекс от частичного. Расхождения в схеме он не ловит.
- **Запрет дубликата PAN** (две активные карты): на H2 **прошёл бы** - Hibernate
  сгенерировал бы полный уникальный индекс из `@Entity` (`@Index(unique=true)` на
  `pan`), и второй INSERT бы отклонился. Но это снова «зелёный по совпадению»:
  тест не проверяет ту ветку, где полный и частичный индекс расходятся.
- **Переиспользование PAN удалённой карты**: на H2 **упал бы**. H2 не поддерживает
  частичные индексы (`WHERE ...`), поэтому миграцию V5.8 пришлось бы отключить,
  а схему генерировал бы Hibernate с **полным** уникальным индексом. Такой индекс
  запретил бы повторную вставку PAN удалённой карты, хотя по бизнес-правилу её можно
  переиспользовать. Только эта ветка вскрывает расхождение H2 и продовой СУБД.

---

## 2. Persistence-checklist

| Проверка                                                            | Покрытие | Где                                                                                                          |
|---------------------------------------------------------------------|----------|--------------------------------------------------------------------------------------------------------------|
| Round-trip (сохранение → чтение, поля без искажений)                | ✅        | `CardRepositoryIT.shouldCreateAndFindCard`                                                                   |
| Ограничение целостности (дубликат PAN)                              | ✅        | `CardRepositoryIT.shouldRejectDuplicateActivePan`                                                            |
| Ветка переиспользования PAN удалённой карты (частичный индекс V5.8) | ✅        | `CardRepositoryIT.shouldAllowReusingPanOfDeletedCard`                                                        |
| Миграции на чистой БД (V5.1–V5.8)                                   | ✅        | сам факт старта `CardRepositoryIT` на пустом контейнере                                                      |
| Диалектный нативный SQL (`ON CONFLICT ... DO UPDATE`)               | ✅        | `LimitUsageRepositoryIT` (4 сценария)                                                                        |
| Атомарность upsert, отсутствие дубликатов                           | ✅        | `LimitUsageRepositoryIT.shouldAccumulateAmountsAtomicallyOnRepeatedUpsert`                                   |
| Граница лимита (нет обновления при превышении)                      | ✅        | `LimitUsageRepositoryIT.shouldRejectUpsertExceedingDailyLimit`, `shouldNotChangeStateWhenUpsertExceedsLimit` |
| Транзакционность / порядок flush                                    | ✅        | явный `flush()` в `CardRepositoryIT` (см. раздел 3)                                                          |
| Асинхронный эффект через брокер (Awaitility)                        | ✅        | `TransactionChainIT`, `TransactionLoggerIT`                                                                  |

Схема Authorization создаётся Hibernate (`ddl-auto: update`), Flyway управляет только
sequence `rrn_seq` (V3.1) - отдельная проверка миграций здесь не требуется;
`LimitUsageRepositoryIT` проверяет совместимость entity и нативного запроса с реальной СУБД.

---

## 3. Стратегия изоляции

- **Жизненный цикл контейнеров**: статические `@Container` поля - один контейнер на
  класс (PostgreSQL + RabbitMQ), а не на каждый метод. Снижает накладные расходы,
  так как старт контейнера - секунды.
- **Очистка данных - в `@BeforeEach`** (не `@AfterEach`): тест гарантирует чистое
  состояние до себя.
    - БД: `TRUNCATE TABLE ... RESTART IDENTITY CASCADE` (CardManagement / Authorization)
      и `TRUNCATE TABLE transactions ...` (Transaction Logger);
    - очереди: `AmqpAdmin.purgeQueue` для `transaction-log` и `transaction-log-dlq`.
- **Уникальные бизнес-ключи**: каждый тест генерирует собственные PAN/STAN (счётчик +
  вкрапление случайности) - тесты не конфликтуют по уникальным индексам и переживают
  повторные прогоны.
- **Правило трёх транзакций**: тестовые методы без `@Transactional`; в `@DataJpaTest`
  (обязателен образцом из части 2) применён явный `entityManager.flush()` после
  `update(status = DELETED)` - иначе порядок flush в Hibernate (INSERT раньше UPDATE)
  дал бы ложную коллизию по частичному индексу, хотя в БД удалённая строка не учитывается.
- **Асинхронные ожидания - только Awaitility** (`await().atMost(...).pollInterval(...)
  .untilAsserted(...)`), без `Thread.sleep`.
- **Детерминизм**: каждый прогон стартует свежие Testcontainers и свежие процессы
  сервисов; остаточного состояния нет. Подтверждено двумя подряд зелёными прогонами
  (`mvn -Pintegration-tests verify` дважды).

---

## 4. Диаграмма цепочки задания 3 (managed / unmanaged)

```
                        ┌──────────────────────────────────────────────┐
                        │                 TransactionChainIT           │
                        └──────────────────────┬───────────────────────┘
                                               │ HTTP
                                               ▼
                                     ┌─────────────────────┐
        (managed)  PostgreSQL ─────► │   Switch :18082      │ ◄── RabbitMQ (managed)
        (managed)  RabbitMQ   ─────► │  /api/internal/route │
                                     └──────────┬──────────┘
                                                │ HTTP /api/internal/route
                                                ▼
                                     ┌─────────────────────┐
        (unmanaged) BIN-lookup ────► │   Authorization     │ ──► PostgreSQL (managed, limit_usage)
        WireMock stub                │     :18083          │
                                     └──────────┬──────────┘
                                                │ HTTP (getCard, reserve)
                                                ▼
                                     ┌─────────────────────┐
                                     │  Card Management    │ ──► PostgreSQL (managed, cards/reservations)
                                     │     :18081          │
                                     └─────────────────────┘
                                               │ RabbitMQ smp.transactions → transaction.log
                                               ▼
                                     ┌─────────────────────┐
                                     │ Transaction Logger  │ ──► PostgreSQL (managed, transactions)
                                     │     :18088          │
                                     └─────────────────────┘
        (unmanaged) Merchant Acquirer ───► вызывается Switch (WireMock stub)
```

- **managed** (подняты как есть в Testcontainers): PostgreSQL `postgres:16-alpine`,
  RabbitMQ `rabbitmq:3.13-management`, четыре сервиса как реальные процессы `java -jar`.
- **unmanaged** (заглушки WireMock по контрактам сервисов):
    - `BIN-lookup`: `GET /api/bin/{bin}` → `{"issuerId":"ISS001"}`;
    - `Merchant Acquirer`: `POST /api/simulator/merchant/fee` → `{"acquirerFee":0}`.

Сценарий (соответствует `TransactionChainIT`):

1. через API Card Management создаётся карта (BIN `400000`, известный Switch);
2. в Switch отправляется авторизация с уникальными STAN/PAN;
3. ответ `APPROVED`;
4. следы проверяются **изнутри** (не только HTTP):
    - через Awaitility в БД Transaction Logger появляется запись с тем же RRN
      (асинхронный эффект через брокер);
    - в БД Authorization `limit_usage.daily_amount` карты равен сумме транзакции;
    - в БД Card Management создан резерв (`reservations`).

> Примечание: в ТЗ эндпоинт Switch указан как `POST /api/internal/authorize`, но по
> коду `RouteController` фактический путь - `POST /api/internal/route` (источник
> истины - код). Тест использует реальный эндпоинт.

---

## 5. Результаты прогонов и запуск

### Результаты

Полный набор (`mvn -f services/pom.xml -Pintegration-tests verify`), **два прогона
подряд** - оба зелёные, checkstyle - 0 нарушений:

| Тест                                       | Методы | Статус |
|--------------------------------------------|--------|--------|
| `CardRepositoryIT` (card-management)       | 3      | ✅      |
| `LimitUsageRepositoryIT` (authorization)   | 4      | ✅      |
| `TransactionLoggerIT` (transaction-logger) | 1      | ✅      |
| `TransactionChainIT` (integration-tests)   | 1      | ✅      |
| **Итого**                                  | **9**  | ✅      |

### Как запустить одной командой

```bash
# JDK 21 + Docker (Testcontainers поднимет PostgreSQL и RabbitMQ)
mvn -f services/pom.xml -Pintegration-tests verify
```

Все тесты именуются суффиксом `*IT` и выполняются плагином **maven-failsafe** на фазе
`verify`. Специфичные для практики 6 модули подключены через Maven-профиль
`integration-tests` (common, card-management, switch, authorization, transaction-logger,
integration-tests), поэтому обычный лёгкий `mvn test` / `install -DskipTests` их не запускает.

### CI

Job `integration-tests` в `.github/workflows/practice-run.yml` (ручной запуск, practice = 6):

- `mvn -f services/pom.xml -Pintegration-tests verify` - первый прогон;
- тот же `verify` - второй прогон (проверка детерминизма);
- на `ubuntu-latest` (нативный Docker) - без docker-compose, только Testcontainers;
- артефакт с отчётами failsafe и логами сервисов выгружается при любом исходе.
