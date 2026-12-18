package com.softeer.race.auctionroom.presentation;

import com.softeer.race.auctionroom.application.RoomChannel;
import com.softeer.race.auctionroom.application.RoomState;
import com.softeer.race.auctionroom.domain.BidCounts;
import com.softeer.race.auctionroom.domain.RecentBid;
import com.softeer.race.auctionroom.domain.RoomPhase;
import com.softeer.race.auth.application.SessionService;
import com.softeer.race.auth.presentation.support.SessionCookieFactory;
import com.softeer.race.support.IntegrationTestSupport;
import com.softeer.race.user.domain.Role;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.web.server.GracefulShutdownResult;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.test.annotation.DirtiesContext;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 앱이 내려갈 때의 경매방 연결
 * 시나리오 1 : 안 읽는 연결의 통이 찬 채 내려감 -> 우아한 종료가 곧바로 끝난다.
 * 시나리오 2 : 방을 닫은 직후 내려감 -> 우아한 종료가 곧바로 끝난다.
 */
// 우아한 종료를 부른 서버는 다시 못 씀, 테스트마다 버림
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
@DisplayName("경매방 종료 통합 테스트")
class RoomStreamShutdownIntegrationTest extends IntegrationTestSupport {

    private static final LocalDateTime NOW = LocalDateTime.of(2026, 8, 3, 20, 45, 12);

    // 첫 현황이 시작가, 이보다 낮으면 낡았다고 버려짐
    private static final long START_PRICE = 10_000_000L;

    // 받기 버퍼와 Tomcat 쓰기 버퍼가 차는 시간
    private static final long FILL_MILLIS = 2_000L;

    private static final long SUBSCRIBE_WAIT_MILLIS = 5_000L;

    // 버리면 곧바로, 기다리면 쓰기 시한까지 안 끝남
    private static final long SHUTDOWN_WAIT_SECONDS = 5L;

    @LocalServerPort
    private int port;

    @Autowired
    private SessionService sessionService;

    @Autowired
    private RoomChannel roomChannel;

    @Autowired
    private WebServerApplicationContext webServerContext;

    @Test
    @DisplayName("시나리오 1 : 안 읽는 연결의 통이 찬 채 내려감 -> 우아한 종료가 곧바로 끝난다")
    void unreadConnectionDoesNotHoldGracefulShutdown() throws Exception {
        // given : 통이 찬 안 읽는 연결
        fixClockAt(NOW);
        long auctionId = rooms.room(users.user("박판매", Role.GENERAL), NOW.minusMinutes(15))
                .startPrice(START_PRICE)
                .create();
        String sessionToken = sessionService.issue(users.user("안읽음", Role.DEALER));

        try (Socket unread = openFilledUnread(auctionId, sessionToken)) {
            // when : RoomStreamShutdown 정지 단계와 같은 순서
            roomChannel.closeAll();
            GracefulShutdownResult result = shutDownGracefully();

            // then : 진행 중인 요청 없음
            assertThat(result).isEqualTo(GracefulShutdownResult.IDLE);
        }
    }

    @Test
    @DisplayName("시나리오 2 : 방을 닫은 직후 내려감 -> 우아한 종료가 곧바로 끝난다")
    void unreadConnectionOfClosedRoomDoesNotHoldGracefulShutdown() throws Exception {
        // given : 통이 찬 안 읽는 연결, 방 닫음
        fixClockAt(NOW);
        long auctionId = rooms.room(users.user("박판매", Role.GENERAL), NOW.minusMinutes(15))
                .startPrice(START_PRICE)
                .create();
        String sessionToken = sessionService.issue(users.user("안읽음", Role.DEALER));

        try (Socket unread = openFilledUnread(auctionId, sessionToken)) {
            // 명부에서 빠졌지만 마지막 프레임을 못 넣어 안 끝남
            roomChannel.closeRoom(auctionId);

            // when
            roomChannel.closeAll();
            GracefulShutdownResult result = shutDownGracefully();

            // then : 명부에서 빠져도 안 끝난 연결은 끝냄
            assertThat(result).isEqualTo(GracefulShutdownResult.IDLE);
        }
    }

    // 받기 버퍼가 작고 읽지 않는 연결, 통이 찰 때까지 채움
    private Socket openFilledUnread(long auctionId, String sessionToken) throws Exception {
        Socket unread = new Socket();
        unread.setReceiveBufferSize(1024);
        unread.connect(new InetSocketAddress("localhost", port));
        OutputStream request = unread.getOutputStream();
        request.write(("GET /api/auctions/%d/room/stream HTTP/1.1\r\nHost: localhost\r\n"
                + "Accept: text/event-stream\r\nCookie: %s=%s\r\n\r\n")
                .formatted(auctionId, SessionCookieFactory.COOKIE_NAME, sessionToken)
                .getBytes(StandardCharsets.UTF_8));
        request.flush();
        awaitSubscribed(auctionId);
        fill(auctionId);

        return unread;
    }

    private void awaitSubscribed(long auctionId) throws InterruptedException {
        Instant deadline = Instant.now().plusMillis(SUBSCRIBE_WAIT_MILLIS);

        while (roomChannel.viewerCount(auctionId) == 0 && Instant.now().isBefore(deadline)) {
            Thread.sleep(20L);
        }
    }

    // 현재가를 올려야 낡았다고 안 버려짐
    private void fill(long auctionId) throws InterruptedException {
        Instant deadline = Instant.now().plusMillis(FILL_MILLIS);
        long raise = 0;

        while (Instant.now().isBefore(deadline)) {
            roomChannel.broadcast(auctionId, bigStateAt(auctionId, START_PRICE + ++raise));
            Thread.sleep(1L);
        }
    }

    // 한 장을 크게, 작으면 버퍼가 차기 전에 시간이 끝남
    private static RoomState bigStateAt(long auctionId, long price) {
        List<RecentBid> recentBids = IntStream.range(0, 20)
                .mapToObj(i -> new RecentBid(i, "김민현", Role.DEALER, price, NOW))
                .toList();

        return new RoomState(auctionId, RoomPhase.LIVE, price, NOW.plusMinutes(5), NOW,
                new BidCounts(20, 1), null, recentBids);
    }

    // 정해 둔 시간 안에 안 끝나면 널이다
    private GracefulShutdownResult shutDownGracefully() throws InterruptedException {
        AtomicReference<GracefulShutdownResult> result = new AtomicReference<>();
        CountDownLatch finished = new CountDownLatch(1);
        Objects.requireNonNull(webServerContext.getWebServer()).shutDownGracefully(outcome -> {
            result.set(outcome);
            finished.countDown();
        });
        finished.await(SHUTDOWN_WAIT_SECONDS, TimeUnit.SECONDS);

        return result.get();
    }
}
