package com.softeer.race.auctionroom.presentation;

import com.softeer.race.auctionroom.application.RoomChannel;
import com.softeer.race.auctionroom.application.RoomStreamService;
import com.softeer.race.auth.application.SessionService;
import com.softeer.race.auth.presentation.support.SessionCookieFactory;
import com.softeer.race.support.IntegrationTestSupport;
import com.softeer.race.support.SseConnection;
import com.softeer.race.user.domain.Role;
import com.softeer.race.user.domain.User;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 경매방 현황 구독을 컨트롤러에서 DB까지, 열린 채 남는지와 프레이밍과 끊김은 응답 객체로 알 수 없다
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("경매방 현황 구독 통합 테스트")
class RoomStreamIntegrationTest extends IntegrationTestSupport {

    @LocalServerPort
    private int port;

    @Autowired
    private SessionService sessionService;

    @Autowired
    private RoomChannel roomChannel;

    @Autowired
    private RoomStreamService roomStreamService;

    private final HttpClient client = HttpClient.newHttpClient();

    private static final LocalDateTime NOW = LocalDateTime.of(2026, 8, 3, 20, 45, 12);

    // 마감(시작 + 20분)에 결과 확인 5분까지 지난 시각이 되도록 뒤로 물린다
    private static final LocalDateTime CLOSED_START_AT = LocalDateTime.of(2026, 8, 3, 18, 30);

    // 마감은 지났고 결과 확인 5분은 아직 남은 시각
    private static final LocalDateTime RESULT_START_AT = LocalDateTime.of(2026, 8, 3, 20, 23);

    private static final long MISSING_AUCTION_ID = 999L;

    @BeforeEach
    void fixClock() {
        fixClockAt(NOW);
    }

    @Test
    @DisplayName("시나리오 1 : 진행 중 경매방 구독 -> 연결이 열린 채 사람 수가 오고, 사건이 생기면 현황도 흘러 들어간다")
    void subscribingReceivesViewerCountThenState() {
        // given
        long liveAuctionId = liveRoomWithTopBid("김민현", 12_500_000L);

        // when : 첫 사람이 구독
        SseConnection first = subscribe(liveAuctionId);

        // then 1 : 응답이 끝나지 않고 열린 채 남는다
        assertThat(first.status()).isEqualTo(200);
        assertThat(first.contentType()).startsWith(MediaType.TEXT_EVENT_STREAM_VALUE);
        assertThat(first.isCompleted()).isFalse();

        // then 2 : 구독하자마자 지금 현황 한 장과 사람 수가 온다
        String afterFirst = first.awaitUntil(
                sse -> sse.contains("event:viewers") && sse.contains("\"phase\""));
        assertThat(afterFirst)
                .contains("\"viewerCount\":1")
                .containsOnlyOnce("\"phase\"");

        // when : 방에 사건이 생겨 현황이 나간다
        roomStreamService.refresh(liveAuctionId);

        // then 3 : 현황이 한 장 더 흘러 들어간다. 집계 둘이 실리고, 한 사람이 두 번 넣었으므로 건수와 사람 수가 다르다
        String afterRefresh = first.awaitUntil(sse -> countPhases(sse) >= 2);
        assertThat(afterRefresh)
                .contains("\"auctionId\":" + liveAuctionId)
                .contains("\"phase\":\"LIVE\"")
                .contains("\"currentPrice\":12500000")
                .contains("\"bidCount\":2")
                .contains("\"bidderCount\":1");

        // then 4 : 보는 사람을 가리지 않으므로 내 입찰 표시가 없고, 이름은 마스킹된 채로만 나간다
        assertThat(afterRefresh)
                .contains("\"name\":\"김*현\"")
                .doesNotContain("\"mine\"")
                .doesNotContain("bidderId")
                .doesNotContain("viewerId")
                .doesNotContain("김민현");

        // when : 두 번째 사람이 같은 방에 들어온다
        assertThat(subscribe(liveAuctionId).status()).isEqualTo(200);

        // then 5 : 먼저 열려 있던 연결로 늘어난 접속자 수가 흘러 들어간다, 다시 조회하지 않았는데 갱신된다
        assertThat(first.awaitUntil(sse -> sse.contains("\"viewerCount\":2")))
                .contains("\"viewerCount\":2")
                .isNotEqualTo(afterRefresh);
    }

    @Test
    @DisplayName("시나리오 2 : 완전히 닫힌 방 구독 -> 열어 둘 이유가 없으므로 거절한다")
    void closedRoomIsRejected() throws Exception {
        // given : 마감 후 5분이 지난 방, 낙찰자는 이 판정과 무관하다
        long closedAuctionId = rooms.room(users.user("최판매", Role.GENERAL), CLOSED_START_AT).create();

        // when : 구독을 건다
        HttpResponse<String> response = subscribeAndRead(closedAuctionId, loginAs(users.user("한구경", Role.DEALER)));

        // then : 자원이 없는 게 아니라 단계가 맞지 않아 409 다, 다시 올 방이 아님을 code 로 알린다
        assertThat(response.statusCode()).isEqualTo(409);
        assertThat(response.body()).contains("\"code\":\"ROOM_ALREADY_CLOSED\"");
    }

    @Test
    @DisplayName("시나리오 2-1 : 마감 직후 결과 구간 방 구독 -> 방은 열려 있지만 보낼 현황이 없어 거절한다")
    void resultRoomIsRejected() throws Exception {
        // given : 마감은 지났고 결과 확인 5분은 남은 방
        long resultAuctionId = rooms.room(users.user("최판매", Role.GENERAL), RESULT_START_AT).create();

        // when : 구독을 건다
        HttpResponse<String> response = subscribeAndRead(resultAuctionId, loginAs(users.user("한구경", Role.DEALER)));

        // then : 조회는 열려 있는 단계라 닫힌 방과 사유가 다르다, 화면은 이 코드로 결과를 받으러 간다
        assertThat(response.statusCode()).isEqualTo(409);
        assertThat(response.body()).contains("\"code\":\"ROOM_STREAM_ENDED\"");
    }

    @Test
    @DisplayName("시나리오 3 : 없는 경매 구독 -> 구독을 만들지 않고 404 다")
    void missingAuctionIsNotFound() throws Exception {
        // when : 존재하지 않는 경매를 구독
        HttpResponse<String> response = subscribeAndRead(MISSING_AUCTION_ID, loginAs(users.user("한구경", Role.DEALER)));

        // then : 열 연결이 없으므로 404 다, 채널에도 아무 흔적이 남지 않는다
        assertThat(response.statusCode()).isEqualTo(404);
        assertThat(response.body()).contains("\"code\":\"ROOM_NOT_FOUND\"");
    }

    @Test
    @DisplayName("시나리오 4 : 세션 없이 구독 -> 연결을 열지 않고 401")
    void sessionlessSubscribeIsUnauthorized() throws Exception {
        // given : 쿠키만 있으면 열렸을 진행 중인 방이다, 401 이 방 단계 때문이 아님을 분명히 한다
        long liveAuctionId = liveRoomWithTopBid("김민현", 12_500_000L);

        // when
        HttpResponse<String> response = subscribeAndRead(liveAuctionId, null);

        // then : 인터셉터에서 끊기므로 스트림이 아니라 오류 본문으로 끝난다
        assertThat(response.statusCode()).isEqualTo(401);
        assertThat(response.body()).contains("\"code\":\"AUTH_UNAUTHENTICATED\"");
    }

    @Test
    @DisplayName("시나리오 5 : 서버가 방을 끊음 -> 열려 있던 연결이 실제로 끝난다")
    void serverClosingRoomEndsConnection() {
        // given : 진행 중인 방에 한 사람이 붙어 있다
        long liveAuctionId = liveRoomWithTopBid("김민현", 12_500_000L);
        SseConnection opened = subscribe(liveAuctionId);
        opened.awaitUntil(sse -> sse.contains("\"phase\""));

        // when : 서버가 그 방을 끊는다
        roomChannel.closeRoom(liveAuctionId);

        // then : 열린 채로 남아 있던 응답이 실제로 끝난다
        assertThat(opened.awaitCompleted()).isTrue();
        assertThat(opened.status()).isEqualTo(200);
    }

    @Test
    @DisplayName("시나리오 6 : 구독 중 세션 만료 -> 다 내려간 응답이 인증 때문에 뒤집히지 않는다")
    void expiredSessionDoesNotOverturnSentResponse() throws Exception {
        // given : 붙어 있는 사이 세션이 만료된다, 수명이 Redis TTL 이라 키를 지워 만료시킨다
        long liveAuctionId = liveRoomWithTopBid("김민현", 12_500_000L);
        String sessionToken = loginAs(users.user("한구경", Role.DEALER));
        SseConnection opened = subscribeAs(liveAuctionId, sessionToken);
        opened.awaitUntil(sse -> sse.contains("\"phase\""));
        sessions.expire(sessionToken);

        // when : 서버가 끊는다, 끝내는 길에서 인증이 다시 돌면 만료된 세션에 걸린다
        roomChannel.closeRoom(liveAuctionId);

        // then : 커밋된 200 은 401 로 덮이지 않는다, 인증 예외가 나면 본문 뒤에 오류가 따라붙는다
        assertThat(opened.awaitCompleted()).isTrue();
        assertThat(opened.status()).isEqualTo(200);
        assertThat(opened.body()).doesNotContain("AUTH_UNAUTHENTICATED");
    }

    // 끊는 순서가 옳은지는 여기서 볼 수 없다, 그것은 채널 단위테스트가 콜백을 흉내 내어 잡는다
    @Test
    @DisplayName("시나리오 7 : 여럿이 있는 방을 끊음 -> 모두의 연결이 끝나고 아무에게도 현황이 더 가지 않는다")
    void closingRoomEndsEveryConnection() {
        // given : 같은 방에 둘이 붙어 있다, 두 번째가 들어오며 첫 번째는 갱신을 한 번 더 받았다
        long liveAuctionId = liveRoomWithTopBid("김민현", 12_500_000L);
        SseConnection first = subscribe(liveAuctionId);
        first.awaitUntil(sse -> sse.contains("\"phase\""));
        SseConnection second = subscribe(liveAuctionId);

        // 첫 사람은 첫 현황과 사람 수 둘로 셋, 두 번째는 첫 현황과 사람 수로 둘
        int sentToFirst = awaitStateCount(first, 3);
        int sentToSecond = awaitStateCount(second, 2);

        // when : 서버가 방을 끊는다, 한 명이 끝날 때마다 해제 콜백이 돌아온다
        roomChannel.closeRoom(liveAuctionId);
        assertThat(first.awaitCompleted()).isTrue();
        assertThat(second.awaitCompleted()).isTrue();

        // then : 둘 다 끝났고 그 사이 현황이 더 나가지 않았다, 닫힘 표시가 끝내기보다 먼저 선다
        assertThat(stateCount(first)).isEqualTo(sentToFirst);
        assertThat(stateCount(second)).isEqualTo(sentToSecond);
    }

    @Test
    @DisplayName("시나리오 8 : 한 사람이 창을 둘 열어 구독 -> 접속자는 한 명으로 센다")
    void sameSessionTwiceCountsOneViewer() {
        // given : 같은 사람이 창을 두 개 여는 것이라 쿠키가 같다
        long liveAuctionId = liveRoomWithTopBid("김민현", 12_500_000L);
        String sessionToken = loginAs(users.user("한구경", Role.DEALER));

        // when : 같은 세션으로 두 번 구독한다
        SseConnection first = subscribeAs(liveAuctionId, sessionToken);
        first.awaitUntil(sse -> sse.contains("\"phase\""));
        assertThat(subscribeAs(liveAuctionId, sessionToken).status()).isEqualTo(200);

        // then : 연결은 둘인데 사람은 하나다, 셋 다 닿은 뒤에 봐야 단정이 공허하지 않다
        assertThat(awaitStateCount(first, 3))
                .isEqualTo(3);
        assertThat(first.body())
                .contains("\"viewerCount\":1")
                .doesNotContain("\"viewerCount\":2");
    }

    @Test
    @DisplayName("연결마다 재연결 간격을 한 번 내려준다")
    void streamAdvertisesReconnectDelayOnce() {
        // given
        long liveAuctionId = liveRoomWithTopBid("김민현", 12_500_000L);

        // when : 첫 현황, 사람 수, 사건 현황이 잇달아 나가는 상태를 만든다
        SseConnection first = subscribe(liveAuctionId);
        first.awaitUntil(sse -> sse.contains("\"phase\""));
        roomStreamService.refresh(liveAuctionId);

        // then : 다시 걸기 간격을 서버가 정해 첫 이벤트에 한 번 싣는다
        String body = first.awaitUntil(sse -> countPhases(sse) >= 2);
        assertThat(body)
                .contains("retry:1500")
                .containsOnlyOnce("retry:");
    }

    @Test
    @DisplayName("구독하기 전에 커밋된 입찰이 구독의 첫 현황에 실린다")
    void stateCommittedBeforeSubscribingIsTheFirstState() {
        // given : 보는 사람이 없을 때 커밋된 입찰이라 방송이 나갈 곳이 없었다
        long liveAuctionId = liveRoomWithTopBid("김민현", 12_500_000L);

        // when
        SseConnection opened = subscribe(liveAuctionId);

        // then : 다음 사건을 기다리지 않고 그 입찰이 실린 현황을 받는다
        String body = opened.awaitUntil(sse -> sse.contains("\"phase\""));
        assertThat(body).contains("\"currentPrice\":12500000");
    }

    @Test
    @DisplayName("방송이 나간 방에 새로 붙은 구독도 지금 현황을 받는다")
    void laterSubscriberAlsoReceivesCurrentState() {
        // given : 먼저 붙은 사람에게 현황이 한 번 더 나간 방
        long liveAuctionId = liveRoomWithTopBid("김민현", 12_500_000L);
        SseConnection first = subscribe(liveAuctionId);
        first.awaitUntil(sse -> sse.contains("\"phase\""));
        roomStreamService.refresh(liveAuctionId);
        first.awaitUntil(sse -> countPhases(sse) >= 2);

        // when : 두 번째 사람이 들어온다, 처음 들어오든 끊겼다 다시 붙든 같은 길이다
        SseConnection second = subscribe(liveAuctionId);

        // then
        String body = second.awaitUntil(sse -> sse.contains("\"phase\""));
        assertThat(body).contains("\"currentPrice\":12500000");
    }

    // ================= 준비 ====================
    // 한 사람이 두 번 넣는 진행 중인 방, 건수와 사람 수가 달라야 바꿔 실린 것을 잡는다
    private long liveRoomWithTopBid(String bidderName, long amount) {
        User bidder = users.user(bidderName, Role.DEALER);

        return rooms
                .room(users.user("박판매", Role.GENERAL), NOW.minusMinutes(15))
                .bid(NOW.minusMinutes(3), bidder, amount - 1_500_000L)
                .bid(NOW.minusMinutes(1), bidder, amount)
                .create();
    }

    // ================= 요청 ====================
    // 부를 때마다 다른 사람이 붙는다, UserSeeder 가 호출마다 새 회원을 만든다
    private SseConnection subscribe(long auctionId) {
        return subscribeAs(auctionId, loginAs(users.user("한구경", Role.DEALER)));
    }

    // 한 사람이 창을 여럿 여는 것을 흉내내려면 세션을 밖에서 정할 수 있어야 한다
    private SseConnection subscribeAs(long auctionId, String sessionToken) {
        return SseConnection.openRoom(client, port, auctionId, sessionToken);
    }

    // 거절은 오류 본문으로 바로 끝난다, EventSource 처럼 Accept 를 text/event-stream 으로만 보낸다
    private HttpResponse<String> subscribeAndRead(long auctionId, String sessionToken) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:%d/api/auctions/%d/room/stream".formatted(port, auctionId)))
                .header(HttpHeaders.ACCEPT, MediaType.TEXT_EVENT_STREAM_VALUE)
                .GET();

        if (sessionToken != null) {
            request.header(HttpHeaders.COOKIE, SessionCookieFactory.COOKIE_NAME + "=" + sessionToken);
        }

        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    // 그 연결로 나간 현황의 개수, SSE 는 현황 하나가 data 한 줄이다
    private static int stateCount(SseConnection opened) {
        return countStates(opened.body());
    }

    // 기다려도 안 차면 그 수를 그대로 준다, 단정이 몇 개가 모자란지 보이게 한다
    private static int awaitStateCount(SseConnection opened, int expected) {
        return countStates(opened.awaitUntil(sse -> countStates(sse) >= expected));
    }

    private static int countStates(String sse) {
        return sse.split("data:", -1).length - 1;
    }

    // 현황만 센다, 사람 수는 phase 를 싣지 않는다
    private static int countPhases(String sse) {
        return sse.split("\"phase\"", -1).length - 1;
    }

    // 세션 수명은 Redis TTL 이라 고정된 시각과 무관하게 발급 직후 유효하다
    private String loginAs(User user) {
        return sessionService.issue(user);
    }
}
