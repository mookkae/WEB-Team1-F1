package com.softeer.race.auctionroom.presentation;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.web.server.GracefulShutdownResult;
import org.springframework.test.annotation.DirtiesContext;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 만료된 직후 앱이 내려갈 때의 경매방 연결
 * 시나리오 : 통이 찬 안 읽는 연결이 만료된 직후 내려감 -> 우아한 종료가 곧바로 끝난다.
 */
// 만료를 기다릴 수 없어 이 클래스만 짧게, 우아한 종료를 부른 서버는 다시 못 씀
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "race.room.stream-timeout=4s")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
@DisplayName("경매방 만료 직후 종료 통합 테스트")
class RoomStreamExpiryShutdownIntegrationTest extends RoomStreamShutdownTestSupport {

    // 만료 4초에 여유를 둠
    private static final long EXPIRY_WAIT_MILLIS = 10_000L;

    @Test
    @DisplayName("통이 찬 안 읽는 연결이 만료된 직후 내려감 -> 우아한 종료가 곧바로 끝난다")
    void unreadConnectionJustExpiredDoesNotHoldGracefulShutdown() throws Exception {
        // given : 통이 찬 안 읽는 연결이 만료돼 명부에서 빠짐
        long auctionId = liveRoom();

        openFilledUnread(auctionId);
        assertThat(awaitViewers(auctionId, 0, EXPIRY_WAIT_MILLIS)).isTrue();

        // when
        roomStreamShutdown.stop();
        GracefulShutdownResult result = shutDownGracefully();

        // then : 명부에서 빠져도 안 끝난 응답은 끝냄
        assertThat(result).isEqualTo(GracefulShutdownResult.IDLE);
    }
}
