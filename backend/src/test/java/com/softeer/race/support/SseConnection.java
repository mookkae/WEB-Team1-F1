package com.softeer.race.support;

import com.softeer.race.auth.presentation.support.SessionCookieFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import java.util.stream.Stream;

// MockMvc 응답은 WriteListener 를 받지 않아 경매방 스트림을 실제 서버에 연다
public final class SseConnection {

    private static final Duration WAIT = Duration.ofSeconds(5);
    private static final long POLL_MILLIS = 20L;

    private final List<String> lines = Collections.synchronizedList(new ArrayList<>());
    private final CompletableFuture<HttpResponse<Stream<String>>> head;
    private volatile boolean completed;

    private SseConnection(HttpClient client, HttpRequest request) {
        // 헤더가 오면 응답이 오고, 끝나지 않는 본문은 다른 스레드에서 읽는다
        this.head = client.sendAsync(request, HttpResponse.BodyHandlers.ofLines());
        this.head.thenAcceptAsync(response -> {
            try (Stream<String> body = response.body()) {
                body.forEach(lines::add);
            } finally {
                completed = true;
            }
        }).exceptionally(failure -> {
            completed = true;
            return null;
        });
    }

    public static SseConnection openRoom(HttpClient client, int port, long auctionId, String sessionToken) {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:%d/api/auctions/%d/room/stream".formatted(port, auctionId)))
                .header(HttpHeaders.COOKIE, SessionCookieFactory.COOKIE_NAME + "=" + sessionToken)
                .header(HttpHeaders.ACCEPT, MediaType.TEXT_EVENT_STREAM_VALUE)
                .GET()
                .build();

        return new SseConnection(client, request);
    }

    private HttpResponse<Stream<String>> head() {
        return head.orTimeout(WAIT.toSeconds(), TimeUnit.SECONDS).join();
    }

    public int status() {
        return head().statusCode();
    }

    public String contentType() {
        return head().headers().firstValue(HttpHeaders.CONTENT_TYPE).orElse("");
    }

    // 못 기다리면 모은 본문을 그대로 준다, 던지면 무엇이 안 왔는지가 안 보인다
    public String awaitUntil(Predicate<String> arrived) {
        long deadline = System.nanoTime() + WAIT.toNanos();
        String body = body();

        while (!arrived.test(body) && System.nanoTime() < deadline) {
            sleep();
            body = body();
        }

        return body;
    }

    public boolean awaitCompleted() {
        long deadline = System.nanoTime() + WAIT.toNanos();

        while (!completed && System.nanoTime() < deadline) {
            sleep();
        }

        return completed;
    }

    public boolean isCompleted() {
        return completed;
    }

    public String body() {
        synchronized (lines) {
            return String.join("\n", lines);
        }
    }

    private static void sleep() {
        try {
            Thread.sleep(POLL_MILLIS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("스트림을 기다리는 중 끊겼다", e);
        }
    }
}
