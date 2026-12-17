package com.softeer.race.auctionroom.presentation;

import com.softeer.race.auction.application.AuctionCloser;
import com.softeer.race.auction.application.AuctionStarter;
import com.softeer.race.auth.application.SessionService;
import com.softeer.race.auth.presentation.support.SessionCookieFactory;
import com.softeer.race.support.IntegrationTestSupport;
import com.softeer.race.support.SseConnection;
import com.softeer.race.user.domain.Role;
import com.softeer.race.user.domain.User;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.Set;
import java.util.TreeSet;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 같은 방을 조회와 방송으로 받으면 같은 모양인지, 필드를 하나씩 적지 않아 한쪽에만 늘면 깨진다
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("경매방 조회·방송 응답 일치 통합 테스트")
class RoomResponseParityIntegrationTest extends IntegrationTestSupport {

    @LocalServerPort
    private int port;

    private final HttpClient client = HttpClient.newHttpClient();

    @Autowired
    private SessionService sessionService;

    // Boot 4 의 Jackson auto-config 가 등록하는 것은 JsonMapper 다, 응용이 쓰는 것과 같은 것으로 읽는다
    @Autowired
    private JsonMapper jsonMapper;

    private static final LocalDateTime NOW = LocalDateTime.of(2026, 8, 3, 20, 45, 12);

    // 구독은 진행 중에만 열리고 낙찰은 마감 뒤라, 구독을 열어 둔 채 시계를 마감 뒤로 옮긴다
    private static final LocalDateTime LIVE_START_AT = LocalDateTime.of(2026, 8, 3, 20, 30);
    private static final LocalDateTime END_AT = LIVE_START_AT.plusMinutes(20);

    @Autowired
    private AuctionStarter auctionStarter;

    @Autowired
    private AuctionCloser auctionCloser;

    @BeforeEach
    void fixClock() {
        fixClockAt(NOW);
    }

    @Test
    @DisplayName("낙찰까지 끝난 방을 조회와 방송으로 받으면 -> 개인화 둘을 빼고 완전히 같다")
    void queryAndBroadcast_MatchExceptPersonalization() throws Exception {
        // given : 두 사람이 네 번 넣어 이준호가 낙찰됐고, 보는 사람이 그 낙찰자다
        User winner = users.user("이준호", Role.DEALER);
        User loser = users.user("남궁민수", Role.DEALER);

        long auctionId = liveRoomBidBy(winner, loser);
        String session = sessionService.issue(winner);

        // when : 진행 중에 구독을 열어 둔 채 마감을 맞고, 끊기기 직전 마지막 현황과 같은 시각의 조회를 견준다
        SseConnection subscribed = subscribe(auctionId, session);

        fixClockAt(END_AT);
        auctionCloser.close(auctionId);

        JsonNode broadcast = lastBroadcast(subscribed);
        JsonNode query = queryRoom(auctionId, session);

        // then 1 : 개인화 둘이 조회에서 실제로 참이다, 이 단정이 없으면 아래 대조가 공허해진다
        assertThat(query.at("/winner/mine").asBoolean()).isTrue();
        assertThat(query.at("/recentBids/0/mine").asBoolean()).isTrue();

        // then 2 : 방송은 한 벌을 모두에게 보내므로 그 둘은 거짓이 아니라 키가 없어야 한다
        assertThat(broadcast.at("/winner/mine").isMissingNode()).isTrue();
        assertThat(broadcast.at("/recentBids/0/mine").isMissingNode()).isTrue();

        // then 2-0 : 판매자 여부도 방송에는 키가 없다, 참인 경우는 RoomIntegrationTest 시나리오 6이 본다
        assertThat(broadcast.at("/sellerIsMine").isMissingNode()).isTrue();

        // then 2-1 : 차량은 방 안에서 바뀌지 않으므로 방송에 실리지 않는다, 조회가 한 번 준다
        assertThat(broadcast.at("/vehicle").isMissingNode()).isTrue();
        assertThat(query.at("/vehicle").isMissingNode()).isFalse();

        // then 2-1-1 : 사람 수는 들고 나는 것만으로 바뀌어 자기 이벤트로 나간다, 현황에는 키가 없다
        assertThat(broadcast.at("/viewerCount").isMissingNode()).isTrue();
        assertThat(query.at("/viewerCount").isMissingNode()).isFalse();

        // then 2-2 : 시작가와 개장·시작 시각도 방 안에서 바뀌지 않는다, 방이 열리기 전에만 고칠 수 있다
        assertThat(broadcast.at("/startPrice").isMissingNode()).isTrue();
        assertThat(broadcast.at("/openAt").isMissingNode()).isTrue();
        assertThat(broadcast.at("/startAt").isMissingNode()).isTrue();
        assertThat(query.at("/startPrice").isMissingNode()).isFalse();
        assertThat(query.at("/openAt").isMissingNode()).isFalse();
        assertThat(query.at("/startAt").isMissingNode()).isFalse();

        // then 3 : 그 둘을 걷어내면 나머지는 키도 값도 완전히 같다
        assertSameTree("", broadcast, withoutQueryOnlyFields(query));
    }

    // ================= 대조 ====================
    // 경로를 달고 단정해 실패 메시지에 필드 이름이 찍히게 한다
    private static void assertSameTree(String path, JsonNode broadcast, JsonNode query) {
        if (query.isObject() || broadcast.isObject()) {
            for (String key : fieldUnion(broadcast, query)) {
                String child = path.isEmpty() ? key : path + "." + key;

                assertThat(broadcast.has(key))
                        .as("%s 키가 한쪽에만 있다", child)
                        .isEqualTo(query.has(key));

                assertSameTree(child, broadcast.path(key), query.path(key));
            }
            return;
        }

        if (query.isArray() || broadcast.isArray()) {
            assertThat(broadcast.size()).as("%s 길이", path).isEqualTo(query.size());

            for (int index = 0; index < query.size(); index++) {
                assertSameTree(path + "[" + index + "]", broadcast.get(index), query.get(index));
            }
            return;
        }

        assertThat(broadcast).as("%s 값", path).isEqualTo(query);
    }

    // 정렬해서 돌린다, 깨지는 필드가 실행마다 달라지면 실패 메시지를 비교할 수 없다
    private static Set<String> fieldUnion(JsonNode broadcast, JsonNode query) {
        Set<String> keys = new TreeSet<>(broadcast.propertyNames());
        keys.addAll(query.propertyNames());

        return keys;
    }

    // 방송에 없는 것은 보는 사람 기준의 판정 셋과 방 안에서 바뀌지 않는 값들이다
    private JsonNode withoutQueryOnlyFields(JsonNode query) {
        ObjectNode copy = (ObjectNode) query.deepCopy();

        ((ObjectNode) copy.get("winner")).remove("mine");
        copy.get("recentBids").forEach(bid -> ((ObjectNode) bid).remove("mine"));
        copy.remove("sellerIsMine");
        copy.remove("vehicle");
        copy.remove("viewerCount");
        copy.remove("startPrice");
        copy.remove("openAt");
        copy.remove("startAt");

        return copy;
    }

    // ================= 준비 ====================
    // 마지막 입찰은 연장이 안 걸리게 마감 30초 밖에 두고, 확정을 받도록 진행중으로 올린다
    private long liveRoomBidBy(User winner, User loser) {
        long auctionId = rooms.room(users.user("최판매", Role.GENERAL), LIVE_START_AT)
                .photos("https://cdn.race.dev/seltos-1.jpg", "https://cdn.race.dev/seltos-2.jpg")
                .startPrice(20_000_000L)
                .bid(LIVE_START_AT.plusMinutes(5), loser, 21_000_000L)
                .bid(LIVE_START_AT.plusMinutes(10), winner, 22_000_000L)
                .bid(LIVE_START_AT.plusMinutes(12), loser, 23_000_000L)
                .bid(LIVE_START_AT.plusMinutes(14), winner, 24_000_000L)
                .create();

        auctionStarter.start(auctionId);

        return auctionId;
    }

    // ================= 요청 ====================
    private SseConnection subscribe(long auctionId, String sessionToken) {
        SseConnection connection = SseConnection.openRoom(client, port, auctionId, sessionToken);
        connection.awaitUntil(sse -> sse.contains("\"phase\""));

        return connection;
    }

    private JsonNode queryRoom(long auctionId, String sessionToken) throws Exception {
        String body = mockMvc.perform(get("/api/auctions/{auctionId}/room", auctionId)
                        .cookie(new Cookie(SessionCookieFactory.COOKIE_NAME, sessionToken)))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString(StandardCharsets.UTF_8);

        return jsonMapper.readTree(body);
    }

    // 마감 현황은 구독 직후 현황 뒤에 오므로 마지막 data 줄을 읽는다
    private JsonNode lastBroadcast(SseConnection subscribed) {
        String body = subscribed.awaitUntil(sse -> sse.contains("\"phase\":\"RESULT\""));

        String json = body.lines()
                .filter(line -> line.startsWith("data:"))
                .reduce((first, second) -> second)
                .orElseThrow(() -> new AssertionError("현황이 한 번도 오지 않았다"))
                .substring("data:".length());

        return jsonMapper.readTree(json);
    }
}