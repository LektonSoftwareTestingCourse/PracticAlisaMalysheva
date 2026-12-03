package com.processing.integration;

import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Обёртка над процессом сервиса СМП. Обеспечивает запуск,
 * проверку готовности по /health и корректное завершение.
 */
final class ServiceProcess implements AutoCloseable {

    private final String name;
    private final int port;
    private final Process process;

    ServiceProcess(String name, int port, Path jar, List<String> args, Path logFile) throws Exception {
        this.name = name;
        this.port = port;
        ProcessBuilder builder = new ProcessBuilder(buildCommand(jar, args));
        builder.redirectErrorStream(true);
        builder.redirectOutput(logFile.toFile());
        // Необходимо для десериализации Java-сообщений в transaction-logger
        builder.environment().put("SPRING_AMQP_DESERIALIZATION_TRUST_ALL", "true");
        this.process = builder.start();
    }

    private static List<String> buildCommand(Path jar, List<String> args) {
        String javaBin = Paths.get(System.getProperty("java.home"), "bin", "java").toString();
        List<String> command = new ArrayList<>();
        command.add(javaBin);
        command.add("-jar");
        command.add(jar.toString());
        command.addAll(args);
        return command;
    }

    String name() {
        return name;
    }

    int port() {
        return port;
    }

    /** true, если HTTP /health отвечает кодом 200 */
    boolean healthy() {
        try {
            HttpURLConnection connection = (HttpURLConnection) new URL(
                    "http://localhost:" + port + "/health").openConnection();
            connection.setConnectTimeout(1000);
            connection.setReadTimeout(1000);
            int code = connection.getResponseCode();
            connection.disconnect();
            return code == 200;
        } catch (Exception e) {
            return false;
        }
    }

    @Override
    public void close() {
        process.destroy();
        try {
            if (!process.waitFor(5, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                process.waitFor(5, TimeUnit.SECONDS);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
        }
    }
}
