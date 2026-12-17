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
 * 시나리오 1 : 안 읽는 연결의 통이 찬 채 내려감 -> 우아한 종료가 그 응답을 기다리지 않고 곧바로 끝난다.
 * 남은 바이트를 기다리면 우아한 종료가 쓰기 시한까지 그 응답을 붙잡아 배포 유예를 넘긴다.
 */
// 우아한 종료를 부른 서버는 다시 못 쓴다, 다른 테스트가 이 컨텍스트를 받지 않게 버린다
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DirtiesContext
@DisplayName("경매방 종료 통합 테스트")
class RoomStreamShutdownIntegrationTest extends IntegrationTestSupport {

    private static final LocalDateTime NOW = LocalDateTime.of(2026, 8, 3, 20, 45, 12);

    // 구독하면 첫 현황이 시작가를 싣는다, 밀어 넣는 현황이 이보다 낮으면 사서함이 낡았다고 모두 버린다
    private static final long START_PRICE = 10_000_000L;

    // 이 시간 동안 현황을 밀어 넣으면 받기 버퍼와 Tomcat 쓰기 버퍼가 찬다
    private static final long FILL_MILLIS = 2_000L;

    private static final long SUBSCRIBE_WAIT_MILLIS = 5_000L;

    // 버리면 곧바로 끝나고, 기다리면 쓰기 시한 전에는 안 끝난다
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
        // given : 받기 버퍼를 아주 작게 잡고 한 바이트도 읽지 않는 연결, 그 통이 찰 때까지 현황을 밀어 넣었다
        fixClockAt(NOW);
        long auctionId = rooms.room(users.user("박판매", Role.GENERAL), NOW.minusMinutes(15))
                .startPrice(START_PRICE)
                .create();
        String sessionToken = sessionService.issue(users.user("안읽음", Role.DEALER));

        try (Socket unread = new Socket()) {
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

            // when : RoomStreamShutdown 이 정지 단계에서 부르는 것과 같은 순서다, 방을 끊고 우아한 종료
            roomChannel.closeAll();
            AtomicReference<GracefulShutdownResult> result = new AtomicReference<>();
            CountDownLatch finished = new CountDownLatch(1);
            Objects.requireNonNull(webServerContext.getWebServer()).shutDownGracefully(outcome -> {
                result.set(outcome);
                finished.countDown();
            });

            // then : 진행 중인 요청이 없어 우아한 종료가 스스로 끝난다
            assertThat(finished.await(SHUTDOWN_WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
            assertThat(result.get()).isEqualTo(GracefulShutdownResult.IDLE);
        }
    }

    // 현재가를 올려 사서함이 낡았다고 버리지 않게 한다
    private void fill(long auctionId) throws InterruptedException {
        Instant deadline = Instant.now().plusMillis(FILL_MILLIS);
        long raise = 0;

        while (Instant.now().isBefore(deadline)) {
            roomChannel.broadcast(auctionId, bigStateAt(auctionId, START_PRICE + ++raise));
            Thread.sleep(1L);
        }
    }

    // 최근 호가 20건을 실어 한 장을 크게 만든다, 작은 현황으로는 버퍼가 차기 전에 시간이 끝난다
    private static RoomState bigStateAt(long auctionId, long price) {
        List<RecentBid> recentBids = IntStream.range(0, 20)
                .mapToObj(i -> new RecentBid(i, "김민현", Role.DEALER, price, NOW))
                .toList();

        return new RoomState(auctionId, RoomPhase.LIVE, price, NOW.plusMinutes(5), NOW,
                new BidCounts(20, 1), null, recentBids);
    }

    private void awaitSubscribed(long auctionId) throws InterruptedException {
        Instant deadline = Instant.now().plusMillis(SUBSCRIBE_WAIT_MILLIS);

        while (roomChannel.viewerCount(auctionId) == 0 && Instant.now().isBefore(deadline)) {
            Thread.sleep(20L);
        }
    }
}
