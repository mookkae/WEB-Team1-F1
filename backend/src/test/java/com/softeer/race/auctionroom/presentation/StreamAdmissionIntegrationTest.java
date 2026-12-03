package com.softeer.race.auctionroom.presentation;

import com.softeer.race.auctionroom.application.RoomChannel;
import com.softeer.race.auth.application.SessionService;
import com.softeer.race.auth.presentation.support.SessionCookieFactory;
import com.softeer.race.support.IntegrationTestSupport;
import com.softeer.race.user.domain.Role;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;

// 열린 스트림 수가 일꾼 상한을 넘지 않는지는 실제 연결을 열어야 드러난다
// 상한을 둘로 좁힌다, 넘는 순간이 세 번째 연결에서 바로 보인다
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "race.room.broadcast-core-workers=2",
                "race.room.broadcast-workers=2",
                "race.list.broadcast-core-workers=2",
                "race.list.broadcast-workers=2"
        })
@DisplayName("스트림 입장 제한 통합 테스트")
class StreamAdmissionIntegrationTest extends IntegrationTestSupport {

    private static final LocalDateTime NOW = LocalDateTime.of(2026, 8, 3, 20, 45, 12);
    private static final int SEATS = 2;

    // 혼잡 응답은 바로 끝난다, 이 안에 안 끝나면 열린 채 남은 것이다
    private static final Duration BUSY_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration SUBSCRIBE_TIMEOUT = Duration.ofSeconds(10);
    private static final long POLL_INTERVAL_MILLIS = 50L;

    @LocalServerPort
    private int port;

    @Autowired
    private RoomChannel roomChannel;

    @Autowired
    private SessionService sessionService;

    private final HttpClient client = HttpClient.newHttpClient();
    private final List<CompletableFuture<?>> opened = new ArrayList<>();
    private final List<Long> openedRooms = new ArrayList<>();

    @BeforeEach
    void fixClock() {
        fixClockAt(NOW);
    }

    // 열어 둔 연결을 끝내야 다음 테스트가 자리를 다시 얻는다
    @AfterEach
    void closeStreams() {
        openedRooms.forEach(roomChannel::closeRoom);
        opened.forEach(stream -> stream.cancel(true));
    }

    @Test
    @DisplayName("시나리오 1 : 경매방 자리가 다 찬 뒤 구독 -> 혼잡과 재연결 간격을 받고 응답이 끝난다")
    void roomOverflowGetsBusy() throws Exception {
        // given : 자리만큼 붙어 있다
        long auctionId = liveRoom();
        openRoomStreams(auctionId, SEATS);
        awaitSubscribed(auctionId, SEATS);

        // when : 한 사람이 더 붙는다
        HttpResponse<String> response = client.send(roomRequest(auctionId).timeout(BUSY_TIMEOUT).build(),
                HttpResponse.BodyHandlers.ofString());

        // then : 200 으로 열고 혼잡을 알린 뒤 끝낸다, 200 이 아니면 브라우저가 다시 붙지 않는다
        assertThat(response.statusCode()).isEqualTo(HttpStatus.OK.value());
        assertThat(response.body()).contains("event:busy").contains("retry:1500");

        // then : 넘친 사람은 명부에 들지 않는다
        assertThat(roomChannel.viewerCount(auctionId)).isEqualTo(SEATS);
    }

    @Test
    @DisplayName("시나리오 2 : 경매방 자리가 다 찬 뒤 방이 닫혀 연결이 끝남 -> 다음 사람은 정상으로 붙는다")
    void roomSeatsComeBackWhenStreamsEnd() {
        // given : 자리가 다 찼다
        long full = liveRoom();
        openRoomStreams(full, SEATS);
        awaitSubscribed(full, SEATS);

        // when : 서버가 그 방의 연결을 끝낸다
        roomChannel.closeRoom(full);

        // then : 끝난 연결의 자리가 돌아와 다른 방에 자리만큼 다시 붙는다
        long next = liveRoom();
        openRoomStreams(next, SEATS);
        awaitSubscribed(next, SEATS);

        assertThat(roomChannel.viewerCount(next)).isEqualTo(SEATS);
    }

    @Test
    @DisplayName("시나리오 3 : 안 열린 방 구독이 거절됨 -> 자리가 줄지 않는다")
    void rejectedSubscriptionReturnsSeat() throws Exception {
        // given : 아직 안 열린 방
        long notOpen = rooms.room(users.user("박판매", Role.GENERAL), NOW.plusHours(2)).create();

        // when : 자리보다 많이 구독을 시도해 모두 거절된다
        for (int attempt = 0; attempt <= SEATS; attempt++) {
            HttpResponse<String> response = client.send(roomRequest(notOpen).timeout(BUSY_TIMEOUT).build(),
                    HttpResponse.BodyHandlers.ofString());

            assertThat(response.statusCode()).isEqualTo(HttpStatus.CONFLICT.value());
        }

        // then : 거절된 시도가 자리를 쥐고 있지 않아 열린 방에 자리만큼 붙는다
        long live = liveRoom();
        openRoomStreams(live, SEATS);
        awaitSubscribed(live, SEATS);

        assertThat(roomChannel.viewerCount(live)).isEqualTo(SEATS);
    }

    @Test
    @DisplayName("시나리오 4 : 목록 자리가 다 찬 뒤 구독 -> 혼잡과 재연결 간격을 받고 응답이 끝난다")
    void listOverflowGetsBusy() throws Exception {
        // given : 자리만큼 목록 스트림이 열려 있다, 첫 확인 신호가 와야 서버가 등록을 마친 것이다
        for (int viewer = 0; viewer < SEATS; viewer++) {
            awaitFirstLine(openListStream());
        }

        // when : 한 사람이 더 붙는다
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:%d/api/auctions/stream".formatted(port)))
                .header(HttpHeaders.ACCEPT, MediaType.TEXT_EVENT_STREAM_VALUE)
                .timeout(BUSY_TIMEOUT)
                .GET()
                .build();
        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());

        // then : 경매방과 같이 200 으로 열고 혼잡을 알린 뒤 끝낸다
        assertThat(response.statusCode()).isEqualTo(HttpStatus.OK.value());
        assertThat(response.body()).contains("event:busy").contains("retry:1500");
    }

    // 회원을 먼저 다 만들고 연다, 시더가 공유 시계를 잠깐 과거로 옮겨 그사이 도착한 구독이 방을 안 열린 것으로 본다
    private void openRoomStreams(long auctionId, int count) {
        List<HttpRequest> requests = new ArrayList<>();
        for (int viewer = 0; viewer < count; viewer++) {
            requests.add(roomRequest(auctionId).build());
        }

        requests.forEach(request -> opened.add(client.sendAsync(request, HttpResponse.BodyHandlers.discarding())));
    }

    // 응답이 끝나지 않으므로 줄이 들어오는 것만 본다
    private List<String> openListStream() {
        List<String> lines = java.util.Collections.synchronizedList(new ArrayList<>());
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:%d/api/auctions/stream".formatted(port)))
                .header(HttpHeaders.ACCEPT, MediaType.TEXT_EVENT_STREAM_VALUE)
                .GET()
                .build();

        opened.add(client.sendAsync(request, HttpResponse.BodyHandlers.ofLines())
                .thenAccept(response -> response.body().forEach(lines::add)));

        return lines;
    }

    private HttpRequest.Builder roomRequest(long auctionId) {
        String sessionToken = sessionService.issue(users.user("한구경", Role.DEALER));

        return HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:%d/api/auctions/%d/room/stream".formatted(port, auctionId)))
                .header(HttpHeaders.COOKIE, SessionCookieFactory.COOKIE_NAME + "=" + sessionToken)
                .header(HttpHeaders.ACCEPT, MediaType.TEXT_EVENT_STREAM_VALUE)
                .GET();
    }

    private void awaitSubscribed(long auctionId, int expected) {
        Instant deadline = Instant.now().plus(SUBSCRIBE_TIMEOUT);

        while (roomChannel.viewerCount(auctionId) < expected) {
            if (Instant.now().isAfter(deadline)) {
                throw new IllegalStateException("구독이 " + expected + "개까지 차지 않았다");
            }

            sleep();
        }
    }

    private static void awaitFirstLine(List<String> lines) {
        Instant deadline = Instant.now().plus(SUBSCRIBE_TIMEOUT);

        while (lines.isEmpty()) {
            if (Instant.now().isAfter(deadline)) {
                throw new IllegalStateException("목록 스트림이 열리지 않았다");
            }

            sleep();
        }
    }

    private static void sleep() {
        try {
            Thread.sleep(POLL_INTERVAL_MILLIS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private long liveRoom() {
        long auctionId = rooms.room(users.user("박판매", Role.GENERAL), NOW.minusMinutes(15)).create();
        openedRooms.add(auctionId);

        return auctionId;
    }
}
