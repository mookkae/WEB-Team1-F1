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

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 읽지 않는 구독자의 쓰기가 시한에 걸렸을 때, 구독이 안 풀리면 명부와 입장 자리가 그 연결을 계속 센다
 */
// 시한을 1초로 좁혀 오래 기다리지 않게 한다, 기본 60초로는 테스트가 1분을 넘긴다
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "server.tomcat.connection-timeout=1s")
@DisplayName("경매방 쓰기 시한 통합 테스트")
class RoomStreamWriteTimeoutIntegrationTest extends IntegrationTestSupport {

    private static final LocalDateTime NOW = LocalDateTime.of(2026, 8, 3, 20, 45, 12);

    // 구독하면 첫 현황이 시작가를 싣는다, 밀어 넣는 현황이 이보다 낮으면 사서함이 낡았다고 모두 버린다
    private static final long START_PRICE = 10_000_000L;

    // 버퍼가 차기까지 + 시한 1초 + 오류 처리가 끝날 여유
    private static final long OBSERVE_MILLIS = 5_000L;

    @LocalServerPort
    private int port;

    @Autowired
    private SessionService sessionService;

    @Autowired
    private RoomChannel roomChannel;

    @Test
    @DisplayName("시나리오 1 : 안 읽는 연결이 쓰기 시한에 걸림 -> 구독이 풀린다")
    void unreadConnectionIsUnsubscribedOnWriteTimeout() throws Exception {
        // given : 받기 버퍼를 아주 작게 잡고 한 바이트도 읽지 않는 연결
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

            // when : 구독이 풀릴 때까지 현황을 계속 밀어 넣는다, 붙기 전에 넣은 것은 사서함에서 한 장으로 줄어 버퍼를 못 채운다
            // 현재가를 올려 사서함이 낡았다고 버리지 않게 한다
            Instant deadline = Instant.now().plusMillis(OBSERVE_MILLIS);
            long raise = 0;

            while (roomChannel.viewerCount(auctionId) > 0 && Instant.now().isBefore(deadline)) {
                roomChannel.broadcast(auctionId, bigStateAt(auctionId, START_PRICE + ++raise));
                Thread.sleep(1L);
            }

            // then
            assertThat(roomChannel.viewerCount(auctionId)).isZero();
        }
    }

    // 최근 호가 20건을 실어 한 장을 크게 만든다, 작은 현황으로는 버퍼가 차기 전에 루프가 끝난다
    private static RoomState bigStateAt(long auctionId, long price) {
        List<RecentBid> recentBids = IntStream.range(0, 20)
                .mapToObj(i -> new RecentBid(i, "김민현", Role.DEALER, price, NOW))
                .toList();

        return new RoomState(auctionId, RoomPhase.LIVE, price, NOW.plusMinutes(5), NOW,
                new BidCounts(20, 1), null, recentBids);
    }

    private void awaitSubscribed(long auctionId) throws InterruptedException {
        Instant deadline = Instant.now().plusMillis(OBSERVE_MILLIS);

        while (roomChannel.viewerCount(auctionId) == 0 && Instant.now().isBefore(deadline)) {
            Thread.sleep(20L);
        }
    }
}
