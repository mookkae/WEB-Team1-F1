package com.softeer.race.auctionroom.presentation;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.web.server.GracefulShutdownResult;
import org.springframework.test.annotation.DirtiesContext;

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
class RoomStreamShutdownIntegrationTest extends RoomStreamShutdownTestSupport {

    @Test
    @DisplayName("시나리오 1 : 안 읽는 연결의 통이 찬 채 내려감 -> 우아한 종료가 곧바로 끝난다")
    void unreadConnectionDoesNotHoldGracefulShutdown() throws Exception {
        // given : 통이 찬 안 읽는 연결
        long auctionId = liveRoom();

        openFilledUnread(auctionId);

        // when
        roomStreamShutdown.stop();
        GracefulShutdownResult result = shutDownGracefully();

        // then : 진행 중인 요청 없음
        assertThat(result).isEqualTo(GracefulShutdownResult.IDLE);
    }

    @Test
    @DisplayName("시나리오 2 : 방을 닫은 직후 내려감 -> 우아한 종료가 곧바로 끝난다")
    void unreadConnectionOfClosedRoomDoesNotHoldGracefulShutdown() throws Exception {
        // given : 통이 찬 안 읽는 연결, 방 닫음
        long auctionId = liveRoom();

        openFilledUnread(auctionId);
        // 명부에서 빠졌지만 마지막 프레임을 못 넣어 안 끝남
        roomChannel.closeRoom(auctionId);

        // when
        roomStreamShutdown.stop();
        GracefulShutdownResult result = shutDownGracefully();

        // then : 명부에서 빠져도 안 끝난 연결은 끝냄
        assertThat(result).isEqualTo(GracefulShutdownResult.IDLE);
    }
}
