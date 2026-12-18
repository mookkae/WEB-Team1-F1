package com.softeer.race.auctionroom.application;

import com.softeer.race.support.IntegrationTestSupport;
import com.softeer.race.user.domain.Role;
import com.softeer.race.user.domain.User;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

// 주기 정리 둘: 조용히 끊긴 구독 걷어내기, 끝난 방 끊기
// 조용한 끊김은 MockMvc로 재현 안 돼 흉내 낸 구독을 채널에 직접 검
// 구독은 바깥 연결이라 대역, 채널과 DB는 실물
@DisplayName("경매방 구독 정리 통합 테스트")
class RoomCleanupIntegrationTest extends IntegrationTestSupport {

    private static final LocalDateTime NOW = LocalDateTime.of(2026, 8, 3, 20, 45, 12);

    @Autowired
    private RoomStreamService roomStreamService;

    @Autowired
    private RoomChannel roomChannel;

    private final FakeSubscription alive = new FakeSubscription();
    private final FakeSubscription gone = new FakeSubscription();

    // 채널은 컨텍스트에 남아 정리 훅이 안 지움, 건 것을 모았다 끝나고 뺌
    private final List<Subscription> subscriptions = new ArrayList<>();

    @BeforeEach
    void fixClock() {
        fixClockAt(NOW);
    }

    @AfterEach
    void leaveRooms() {
        subscriptions.forEach(it -> roomChannel.unsubscribe(it.auctionId(), it.subscription()));
    }

    private void subscribe(long auctionId, RoomSubscription subscription) {
        roomChannel.subscribe(auctionId, subscription);
        subscriptions.add(new Subscription(auctionId, subscription));
    }

    private record Subscription(long auctionId, RoomSubscription subscription) {
    }

    @Test
    @DisplayName("시나리오 1 : 조용히 끊긴 구독을 걷어내면 남은 구독이 줄어든 접속자 수를 받는다")
    void sweepNotifiesRemainingSubscribers() {
        // given : 진행 중 방의 두 사람 중 하나가 알리지 않고 사라짐
        long auctionId = liveRoom();
        subscribe(auctionId, alive);
        subscribe(auctionId, gone);
        gone.disconnect();

        // when
        roomStreamService.sweepClosedSubscriptions();

        // then 1 : 남은 사람은 줄어든 수를 받음
        assertThat(alive.lastViewerCount()).isEqualTo(1);
        assertThat(roomChannel.viewerCount(auctionId)).isEqualTo(1);

        // then 2 : 사람 수만 나가고 현황은 안 나감
        assertThat(alive.received()).isEmpty();

        // then 3 : 사라진 쪽엔 안 보냄
        assertThat(gone.received()).isEmpty();
    }

    @Test
    @DisplayName("시나리오 1-1 : 한 사람이 나가면 남은 사람은 사람 수만 받는다")
    void releaseSendsOnlyViewerCount() {
        // given : 진행 중 방에 두 사람
        long auctionId = liveRoom();
        subscribe(auctionId, alive);
        subscribe(auctionId, gone);

        // when : 한쪽이 정상으로 나감
        roomStreamService.unsubscribe(auctionId, gone);

        // then : 줄어든 수만 받고 현황은 안 받음
        assertThat(alive.lastViewerCount()).isEqualTo(1);
        assertThat(alive.received()).isEmpty();
    }

    @Test
    @DisplayName("시나리오 2 : 아무도 끊기지 않았으면 현황을 새로 보내지 않는다")
    void sweepStaysQuietWhenAllOpen() {
        // given
        subscribe(liveRoom(), alive);

        // when
        roomStreamService.sweepClosedSubscriptions();

        // then : 걷어낸 방이 없으면 아무것도 안 보냄(주기를 짧게 잡는 근거)
        assertThat(alive.received()).isEmpty();
    }

    @Test
    @DisplayName("시나리오 4 : 한 방의 데이터 결함이 다른 방의 갱신을 멈추지 않는다")
    void brokenRoomDoesNotStopOtherRooms() {
        // given : 실명이 한 글자인 입찰자가 있어 마스킹에서 터지는 방
        long brokenRoom = liveRoomWithOneLetterBidder();
        FakeSubscription brokenAlive = new FakeSubscription();
        FakeSubscription brokenGone = new FakeSubscription();
        subscribe(brokenRoom, brokenAlive);
        subscribe(brokenRoom, brokenGone);

        // given : 결함 없는 방
        long healthyRoom = liveRoom();
        FakeSubscription healthyAlive = new FakeSubscription();
        FakeSubscription healthyGone = new FakeSubscription();
        subscribe(healthyRoom, healthyAlive);
        subscribe(healthyRoom, healthyGone);

        // when : 두 방에서 한 명씩 사라져 청소가 둘 다 갱신
        brokenGone.disconnect();
        healthyGone.disconnect();
        Throwable thrown = catchThrowable(() -> roomStreamService.sweepClosedSubscriptions());

        // then 1 : 한 방이 터져도 청소는 안 멈춤
        assertThat(thrown).isNull();

        // then 2 : 멀쩡한 방은 순서와 무관하게 줄어든 수를 받음
        assertThat(healthyAlive.lastViewerCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("시나리오 5 : 걷어낸 뒤 뒤늦게 온 해제는 현황을 다시 보내지 않는다")
    void lateReleaseAfterSweepDoesNotRefreshAgain() {
        // given : 청소가 조용히 사라진 한 명을 걷어냈고 남은 사람은 줄어든 수를 받음
        long auctionId = liveRoom();
        subscribe(auctionId, alive);
        subscribe(auctionId, gone);
        gone.disconnect();
        roomStreamService.sweepClosedSubscriptions();

        int receivedAfterSweep = alive.received().size();

        // when : 끝난 연결의 해제 콜백이 늦게 옴(실제 컨테이너 순서)
        roomStreamService.unsubscribe(auctionId, gone);

        // then : 이미 빠진 구독이라 같은 수를 다시 안 보냄
        assertThat(alive.received()).hasSize(receivedAfterSweep);
    }

    @Test
    @DisplayName("시나리오 5-1 : 방송이 끊긴 구독을 걷어내도 남은 구독이 다음 청소에서 줄어든 접속자 수를 받는다")
    void broadcastDiscardIsFollowedByViewerCount() {
        // given : 둘 다 2명을 받은 뒤 한쪽이 알리지 않고 사라짐
        long auctionId = liveRoom();
        subscribe(auctionId, alive);
        subscribe(auctionId, gone);
        roomChannel.broadcast(auctionId, roomChannel.readViewerCount(auctionId));
        gone.disconnect();

        // when : 방송이 끊긴 구독을 걷어낸 뒤 청소가 돎
        roomStreamService.refresh(auctionId);
        roomStreamService.sweepClosedSubscriptions();

        // then : 해제 콜백은 이미 빠져 안 보내므로 청소가 줄어든 수를 보냄
        roomStreamService.unsubscribe(auctionId, gone);
        assertThat(roomChannel.viewerCount(auctionId)).isEqualTo(1);
        assertThat(alive.lastViewerCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("시나리오 6 : 결과 구간까지 지난 방은 남은 연결을 서버가 끊는다")
    void closedRoomConnectionsAreCutByServer() {
        // given : 진행 중에 둘이 들어옴
        long auctionId = liveRoom();
        subscribe(auctionId, alive);
        subscribe(auctionId, gone);

        // when : 결과 구간까지 지나 방이 닫힘
        fixClockAt(NOW.plusMinutes(30));
        roomStreamService.closeStreamEndedRooms();

        // then 1 : 둘 다 서버가 끝냈고 명부에 없음
        assertThat(alive.closedByServer).isTrue();
        assertThat(gone.closedByServer).isTrue();
        assertThat(roomChannel.viewerCount(auctionId)).isZero();

        // then 2 : 명부를 먼저 비워 끊는 동안 현황을 다시 안 보냄
        assertThat(alive.received()).isEmpty();
    }

    @Test
    @DisplayName("시나리오 7 : 아직 열려 있는 방의 연결은 끊지 않는다")
    void openRoomKeepsConnections() {
        // given : 진행 중 방에 한 사람
        long auctionId = liveRoom();
        subscribe(auctionId, alive);

        // when : 같은 주기 작업이 돎
        roomStreamService.closeStreamEndedRooms();

        // then : 볼 것이 남은 방이라 그대로 둠
        assertThat(alive.closedByServer).isFalse();
        assertThat(roomChannel.viewerCount(auctionId)).isEqualTo(1);
    }

    private long liveRoom() {
        return rooms.room(users.user("박판매", Role.GENERAL), NOW.minusMinutes(15))
                .create();
    }

    // User.create가 두 글자 미만을 막아 DB를 직접 고침, 결함이 남는 실제 경로가 이것뿐
    private long liveRoomWithOneLetterBidder() {
        User bidder = users.user("김입찰", Role.DEALER);

        long auctionId = rooms.room(users.user("박판매", Role.GENERAL), NOW.minusMinutes(15))
                .bid(NOW.minusMinutes(1), bidder, 12_500_000L)
                .create();

        jdbcTemplate.update("update users set real_name = ? where id = ?", "김", bidder.getId());

        return auctionId;
    }

    // 알리지 않고 끊긴 연결, 청소가 찔러야 드러남
    private static class FakeSubscription implements RoomSubscription {

        // 사람 수는 안 봄, 서로 다른 사람이면 됨
        private static final AtomicLong VIEWER_SERIAL = new AtomicLong();

        private final List<RoomState> received = new ArrayList<>();
        private final List<ViewerCount> viewerCounts = new ArrayList<>();
        private final long viewerId = VIEWER_SERIAL.incrementAndGet();
        private boolean open = true;
        private boolean closedByServer;

        @Override
        public long viewerId() {
            return viewerId;
        }

        void disconnect() {
            open = false;
        }

        List<RoomState> received() {
            return received;
        }

        int lastViewerCount() {
            return viewerCounts.getLast().viewerCount();
        }

        @Override
        public void send(RoomMessage message) {
            switch (message) {
                case RoomState state -> received.add(state);
                case ViewerCount viewers -> viewerCounts.add(viewers);
            }
        }

        @Override
        public void ping() {
        }

        @Override
        public void close() {
            closedByServer = true;
            open = false;
        }

        @Override
        public boolean isOpen() {
            return open;
        }
    }
}