package com.softeer.race.auctionroom.presentation;

import com.softeer.race.auctionroom.application.RoomChannel;
import com.softeer.race.auctionroom.application.RoomState;
import com.softeer.race.auctionroom.domain.BidCounts;
import com.softeer.race.auctionroom.domain.RecentBid;
import com.softeer.race.auctionroom.domain.RoomPhase;
import com.softeer.race.auth.application.SessionService;
import com.softeer.race.auth.presentation.support.SessionCookieFactory;
import com.softeer.race.support.IntegrationTestSupport;
import com.softeer.race.support.SseConnection;
import com.softeer.race.user.domain.Role;
import org.junit.jupiter.api.AfterEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.web.server.GracefulShutdownResult;
import org.springframework.boot.web.server.context.WebServerApplicationContext;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;

// 종료 테스트들이 함께 쓰는 연결 열기·우아한 종료
abstract class RoomStreamShutdownTestSupport extends IntegrationTestSupport {

    protected static final LocalDateTime NOW = LocalDateTime.of(2026, 8, 3, 20, 45, 12);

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
    protected RoomChannel roomChannel;

    @Autowired
    protected RoomStreamShutdown roomStreamShutdown;

    @Autowired
    private WebServerApplicationContext webServerContext;

    private final List<Socket> unreadSockets = new ArrayList<>();

    private final HttpClient client = HttpClient.newHttpClient();

    @AfterEach
    void closeUnreadSockets() throws IOException {
        for (Socket unread : unreadSockets) {
            unread.close();
        }
    }

    protected long liveRoom() {
        fixClockAt(NOW);

        return rooms.room(users.user("박판매", Role.GENERAL), NOW.minusMinutes(15))
                .startPrice(START_PRICE)
                .create();
    }

    // 받기 버퍼가 작고 읽지 않는 연결, 통이 찰 때까지 채움
    protected void openFilledUnread(long auctionId) throws Exception {
        String sessionToken = sessionService.issue(users.user("안읽음", Role.DEALER));
        Socket unread = new Socket();
        unreadSockets.add(unread);
        unread.setReceiveBufferSize(1024);
        unread.connect(new InetSocketAddress("localhost", port));
        OutputStream request = unread.getOutputStream();
        request.write(("GET /api/auctions/%d/room/stream HTTP/1.1\r\nHost: localhost\r\n"
                + "Accept: text/event-stream\r\nCookie: %s=%s\r\n\r\n")
                .formatted(auctionId, SessionCookieFactory.COOKIE_NAME, sessionToken)
                .getBytes(StandardCharsets.UTF_8));
        request.flush();
        awaitViewers(auctionId, 1, SUBSCRIBE_WAIT_MILLIS);
        fill(auctionId);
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

    // 회원 저장 중 UserSeeder 가 시계를 돌려 먼저 연 연결이 거절됨, 세션부터 다 만듦
    protected List<SseConnection> openReading(long auctionId, int count) {
        List<String> sessionTokens = IntStream.range(0, count)
                .mapToObj(i -> sessionService.issue(users.user("읽는손님", Role.DEALER)))
                .toList();

        return sessionTokens.stream()
                .map(sessionToken -> SseConnection.openRoom(client, port, auctionId, sessionToken))
                .toList();
    }

    protected boolean awaitViewers(long auctionId, int expected, long waitMillis) throws InterruptedException {
        Instant deadline = Instant.now().plusMillis(waitMillis);

        while (roomChannel.viewerCount(auctionId) != expected && Instant.now().isBefore(deadline)) {
            Thread.sleep(20L);
        }

        return roomChannel.viewerCount(auctionId) == expected;
    }

    // 정해 둔 시간 안에 안 끝나면 널이다
    protected GracefulShutdownResult shutDownGracefully() throws InterruptedException {
        AtomicReference<GracefulShutdownResult> result = new AtomicReference<>();
        CountDownLatch finished = new CountDownLatch(1);
        Objects.requireNonNull(webServerContext.getWebServer()).shutDownGracefully(outcome -> {
            result.set(outcome);
            finished.countDown();
        });
        if (!finished.await(SHUTDOWN_WAIT_SECONDS, TimeUnit.SECONDS)) {
            return null;
        }

        return result.get();
    }
}
