package com.processing.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.github.tomakehurst.wiremock.WireMockServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.RabbitMQContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlMatching;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * Сквозной интеграционный тест цепочки сервисов (задание 3):
 * Switch -> Authorization -> Card Management -> Transaction Logger
 *
 * PostgreSQL и RabbitMQ поднимаются в Testcontainers, unmanaged-зависимости
 * (BIN-lookup и Merchant Acquirer) заменяются WireMock-стабами, а четыре сервиса
 * запускаются как реальные процессы с реальными БД и брокером
 */
@Testcontainers
class TransactionChainIT {

    private static final int CARD_MGMT_PORT = 18081;
    private static final int SWITCH_PORT = 18082;
    private static final int AUTH_PORT = 18083;
    private static final int LOGGER_PORT = 18088;

    private static final AtomicInteger SEQ = new AtomicInteger(100_000);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("smp")
            .withUsername("smp")
            .withPassword("smp");

    @Container
    static RabbitMQContainer rabbit = new RabbitMQContainer("rabbitmq:3.13-management")
            .withStartupTimeout(Duration.ofMinutes(2))
            // Ждём пока RabbitMQ полностью инициализируется (лог о завершении старта)
            // иначе сервисы подключаются к ещё не готовому брокеру и получают "Socket closed"
            .waitingFor(Wait.forLogMessage(".*Server startup complete.*", 1));

    private static WireMockServer binLookup;
    private static WireMockServer merchant;
    private static List<ServiceProcess> services = new ArrayList<>();
    private static String cardPan;

    @BeforeAll
    static void startEnvironment() throws Exception {
        Path logDir = Files.createDirectories(
                Path.of(System.getProperty("user.dir"), "target", "it-logs"));

        binLookup = startBinLookupStub();
        merchant = startMerchantStub();

        String pgUrl = postgres.getJdbcUrl();
        int rabbitPort = rabbit.getMappedPort(5672);
        List<String> common = List.of(
                "--spring.datasource.url=" + pgUrl,
                "--spring.datasource.username=smp",
                "--spring.datasource.password=smp",
                "--spring.rabbitmq.host=localhost",
                "--spring.rabbitmq.port=" + rabbitPort,
                "--spring.rabbitmq.username=guest",
                "--spring.rabbitmq.password=guest",
                "--app.metrics.scheduler.enabled=false");

        services.add(startService("card-management", CARD_MGMT_PORT,
                common, List.of(), logDir));
        services.add(startService("authorization", AUTH_PORT,
                common, List.of(
                        "--card-management.url=http://localhost:" + CARD_MGMT_PORT,
                        "--services-to-health-check=http://localhost:" + CARD_MGMT_PORT,
                        "--bin-lookup.url=http://localhost:" + binLookup.port()),
                logDir));
        services.add(startService("transaction-logger", LOGGER_PORT,
                common, List.of(), logDir));
        services.add(startService("switch", SWITCH_PORT,
                common, List.of(
                        "--switch.authorization-url=http://localhost:" + AUTH_PORT,
                        "--switch.logger-url=http://localhost:" + LOGGER_PORT,
                        "--switch.merchant-acquirer-url=http://localhost:" + merchant.port()),
                logDir));

        await().atMost(Duration.ofSeconds(150)).pollInterval(Duration.ofSeconds(2))
                .until(() -> services.stream().allMatch(ServiceProcess::healthy));
    }

    @AfterAll
    static void stopEnvironment() {
        services.forEach(ServiceProcess::close);
        if (binLookup != null) {
            binLookup.stop();
        }
        if (merchant != null) {
            merchant.stop();
        }
    }

    @Test
    void approvedTransaction_leavesTracesInAllServices() throws Exception {
        cardPan = createCard();

        JsonNode authorizeResponse = authorize(cardPan, "000001", "1000");
        assertThat(authorizeResponse.get("status").asText()).isEqualTo("APPROVED");
        String rrn = authorizeResponse.get("rrn").asText();
        assertThat(rrn).isNotBlank();

        // 1. Асинхронный след в Transaction Logger через RabbitMQ
        await().atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(500))
                .untilAsserted(() ->
                        assertThat(rowExists("SELECT count(*) FROM transactions WHERE rrn = ?", rrn))
                                .isTrue());

        // 2. Лимит в Authorization изменился на сумму транзакции
        await().atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(500))
                .untilAsserted(() ->
                        assertThat(limitUsageDailyAmount(cardPan)).isEqualByComparingTo(new BigDecimal("1000")));

        // 3. Резерв в Card Management создан
        await().atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(500))
                .untilAsserted(() ->
                        assertThat(rowExists(
                                "SELECT count(*) FROM reservations WHERE pan = ? AND rrn = ?",
                                cardPan, rrn)).isTrue());
    }

    // Подготовка данных и вызовы сервисов

    private static String createCard() throws Exception {
        ObjectNode body = MAPPER.createObjectNode();
        body.put("bin", "400000");
        body.put("cardholderName", "TEST CARDHOLDER");
        body.put("currencyCode", "643");
        body.put("dailyLimit", 15000000);
        body.put("monthlyLimit", 300000000);
        body.put("initialBalance", 100000000);
        HttpResponse<String> response = postJson("http://localhost:" + CARD_MGMT_PORT + "/api/cards", body);
        assertThat(response.statusCode()).isEqualTo(201);
        return MAPPER.readTree(response.body()).get("pan").asText();
    }

    private static JsonNode authorize(String pan, String stan, String amount) throws Exception {
        ObjectNode body = MAPPER.createObjectNode();
        body.put("mti", "0100");
        body.put("stan", stan);
        body.put("pan", pan);
        body.put("processingCode", "000000");
        body.put("amount", amount);
        body.put("currencyCode", "643");
        body.put("transmissionDateTime", Instant.now().toString());
        body.put("terminalId", "TERM0001");
        body.put("terminalType", "POS");
        body.put("merchantId", "MERCH0000000002");
        body.put("mcc", "5045");
        body.put("acquirerId", "ACQ002");
        body.put("issuerId", "ISS001");
        HttpResponse<String> response = postJson("http://localhost:" + SWITCH_PORT + "/api/internal/route", body);
        assertThat(response.statusCode()).isEqualTo(200);
        return MAPPER.readTree(response.body());
    }

    private static HttpResponse<String> postJson(String url, JsonNode body) throws Exception {
        HttpClient client = HttpClient.newHttpClient();
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(15))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
                .build();
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }

    //  Проверки следов в БД

    private static boolean rowExists(String sql, String... params) throws SQLException {
        try (Connection connection = openDb();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) {
                statement.setString(i + 1, params[i]);
            }
            try (ResultSet resultSet = statement.executeQuery()) {
                resultSet.next();
                return resultSet.getInt(1) > 0;
            }
        }
    }

    private static BigDecimal limitUsageDailyAmount(String pan) throws SQLException {
        try (Connection connection = openDb();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT daily_amount FROM limit_usage WHERE pan = ?")) {
            statement.setString(1, pan);
            try (ResultSet resultSet = statement.executeQuery()) {
                return resultSet.next() ? resultSet.getBigDecimal(1) : null;
            }
        }
    }

    private static Connection openDb() throws SQLException {
        return DriverManager.getConnection(postgres.getJdbcUrl(), "smp", "smp");
    }

    // WireMock-стабы зависимостей

    private static WireMockServer startBinLookupStub() {
        WireMockServer server = new WireMockServer(options().dynamicPort());
        server.start();
        server.stubFor(get(urlMatching("/api/bin/.*"))
                .willReturn(aResponse()
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"issuerId\":\"ISS001\"}")));
        return server;
    }

    private static WireMockServer startMerchantStub() {
        WireMockServer server = new WireMockServer(options().dynamicPort());
        server.start();
        server.stubFor(post(urlMatching("/api/simulator/merchant/fee"))
                .willReturn(aResponse()
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"acquirerFee\":0}")));
        return server;
    }

    // Запуск сервисов

    private static ServiceProcess startService(String artifact, int port,
                                               List<String> commonArgs,
                                               List<String> specificArgs,
                                               Path logDir) throws Exception {
        Path jar = Path.of("..", artifact, "target", artifact + "-1.0.0.jar").toAbsolutePath().normalize();
        List<String> args = new ArrayList<>(commonArgs);
        args.add("--server.port=" + port);
        args.addAll(specificArgs);
        return new ServiceProcess(artifact, port, jar, args, logDir.resolve(artifact + ".log"));
    }
}
