package com.softeer.race.auctionroom.application;

import com.softeer.race.auction.application.AuctionCloser;
import com.softeer.race.auction.application.AuctionStarter;
import com.softeer.race.auctionroom.domain.RoomPhase;
import com.softeer.race.support.IntegrationTestSupport;
import com.softeer.race.user.domain.Role;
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

// 시간으로 단계가 바뀌는 경로만, 입찰 경로는 BidBroadcastIntegrationTest
// 주기 작업이 꺼져 있어 전이 협력자를 직접 부름
// 구독은 바깥 연결이라 대역, 채널과 DB는 실물
@DisplayName("경매 단계 전이 브로드캐스트 통합 테스트")
class AuctionPhaseBroadcastIntegrationTest extends IntegrationTestSupport {

    private static final LocalDateTime NOW = LocalDateTime.of(2026, 8, 3, 20, 45, 12);

    // 방은 열렸고 입찰 전인 시각(개장은 시작 30분 전)
    private static final LocalDateTime START_AT = NOW.plusMinutes(10);

    // 이미 시작된 방의 시작과 마감(시작 20분 뒤)
    private static final LocalDateTime STARTED_AT = NOW.minusMinutes(15);
    private static final LocalDateTime END_AT = STARTED_AT.plusMinutes(20);

    @Autowired
    private AuctionStarter auctionStarter;

    @Autowired
    private AuctionCloser auctionCloser;

    @Autowired
    private RoomStreamService roomStreamService;

    @Autowired
    private RoomChannel roomChannel;

    private final RecordingSubscription watcher = new RecordingSubscription();

    private long auctionId;

    @BeforeEach
    void fixClock() {
        fixClockAt(NOW);
    }

    // 채널은 컨텍스트에 남아 정리 훅이 안 지움
    @AfterEach
    void leaveRoom() {
        roomChannel.unsubscribe(auctionId, watcher);
    }

    @Test
    @DisplayName("시나리오 1 : 시작 시각이 되면 대기 중이던 방에 진행중 현황이 나간다")
    void liveStateReachesWatchers() {
        // given : 시작 전 방을 한 사람이 봄
        auctionId = waitingRoom();
        roomStreamService.subscribe(auctionId, watcher);

        // 첫 현황은 대기 단계라 전이에서 온 현황과 갈림
        assertThat(watcher.received()).hasSize(1);
        assertThat(watcher.lastState().phase()).isEqualTo(RoomPhase.WAITING);

        // when : 시작 시각, 진행중으로 넘어감
        fixClockAt(START_AT);
        auctionStarter.start(auctionId);

        // then : 조회 없이 진행중 현황을 받음
        assertThat(watcher.received()).hasSize(2);
        assertThat(watcher.lastState().phase()).isEqualTo(RoomPhase.LIVE);
    }

    @Test
    @DisplayName("시나리오 2 : 마감 시각이 지나 낙찰이 확정되면 결과 현황과 낙찰자가 나간다")
    void resultAndWinnerReachWatchers() {
        // given : 입찰 한 건 있는 진행중 방을 한 사람이 봄
        auctionId = liveRoomWithBid();
        auctionInProgress();
        roomStreamService.subscribe(auctionId, watcher);

        // 첫 현황은 진행중이라 마감에서 온 현황과 갈림
        assertThat(watcher.received()).hasSize(1);
        assertThat(watcher.lastState().phase()).isEqualTo(RoomPhase.LIVE);

        // when : 마감 시각, 낙찰 확정
        fixClockAt(END_AT);
        auctionCloser.close(auctionId);

        // then 1 : 조회 없이 결과 단계 현황을 받음
        assertThat(watcher.lastState().phase()).isEqualTo(RoomPhase.RESULT);

        // then 2 : 낙찰자가 마스킹된 이름으로 실림
        assertThat(watcher.lastState().winnerName().value()).isEqualTo("김*찰");
    }

    @Test
    @DisplayName("시나리오 3 : 입찰 없이 끝난 방에도 결과 현황이 나가고 낙찰자는 없다")
    void unsoldResultReachesWatchers() {
        // given : 입찰 없는 진행중 방을 한 사람이 봄
        auctionId = liveRoom();
        auctionInProgress();
        roomStreamService.subscribe(auctionId, watcher);

        // when : 마감 시각, 유찰
        fixClockAt(END_AT);
        auctionCloser.close(auctionId);

        // then 1 : 낙찰이 없어도 끝남은 닿음
        assertThat(watcher.lastState().phase()).isEqualTo(RoomPhase.RESULT);

        // then 2 : 낙찰자 없음, 화면은 이것으로 유찰을 앎
        assertThat(watcher.lastState().winnerName()).isNull();
    }

    @Test
    @DisplayName("시나리오 4 : 이미 시작된 경매에 시작 전이가 다시 들어와도 현황을 또 보내지 않는다")
    void alreadyStartedAuctionStaysQuiet() {
        // given : 이미 진행중으로 넘어간 방을 한 사람이 봄
        auctionId = waitingRoom();
        roomStreamService.subscribe(auctionId, watcher);
        fixClockAt(START_AT);
        auctionStarter.start(auctionId);
        int receivedAfterStart = watcher.received().size();

        // when : 시작 전이가 한 번 더 옴(서버 여러 대면 같은 후보를 뽑음)
        auctionStarter.start(auctionId);

        // then : 잠금 안에서 되돌아가 사건이 안 나감
        assertThat(watcher.received()).hasSize(receivedAfterStart);
    }

    @Test
    @DisplayName("시나리오 5 : 이미 끝난 경매에 마감 확정이 다시 들어와도 현황을 또 보내지 않는다")
    void alreadyEndedAuctionStaysQuiet() {
        // given : 낙찰까지 확정된 방을 한 사람이 봄
        auctionId = liveRoomWithBid();
        auctionInProgress();
        roomStreamService.subscribe(auctionId, watcher);
        fixClockAt(END_AT);
        auctionCloser.close(auctionId);
        int receivedAfterClose = watcher.received().size();

        // when : 확정이 한 번 더 옴
        auctionCloser.close(auctionId);

        // then : 다시 확정되지 않아 사건이 안 나감
        assertThat(watcher.received()).hasSize(receivedAfterClose);
    }

    @Test
    @DisplayName("시나리오 6 : 마감되면 결과 현황을 보내고 나서 연결을 끝낸다")
    void closingEndsConnectionAfterLastState() {
        // given : 입찰 한 건 있는 진행중 방을 한 사람이 봄
        auctionId = liveRoomWithBid();
        auctionInProgress();
        roomStreamService.subscribe(auctionId, watcher);

        // when : 마감 시각, 낙찰 확정
        fixClockAt(END_AT);
        auctionCloser.close(auctionId);

        // then 1 : 마지막 현황이 끊김보다 먼저 닿음(뒤집히면 결과를 못 받음)
        assertThat(watcher.receivedWhenClosed()).isEqualTo(watcher.received().size());
        assertThat(watcher.lastState().phase()).isEqualTo(RoomPhase.RESULT);

        // then 2 : 바뀔 값이 없어 연결을 바로 끝냄, 주기 정리를 안 기다림
        assertThat(roomChannel.viewerCount(auctionId)).isZero();
    }

    private long waitingRoom() {
        return rooms.room(users.user("박판매", Role.GENERAL), START_AT)
                .create();
    }

    private long liveRoom() {
        return rooms.room(users.user("박판매", Role.GENERAL), STARTED_AT)
                .create();
    }

    private long liveRoomWithBid() {
        return rooms.room(users.user("박판매", Role.GENERAL), STARTED_AT)
                .bid(NOW.minusMinutes(10), users.user("김입찰", Role.DEALER), 12_500_000L)
                .create();
    }

    // 확정은 진행중만 받아 스케줄러 순서대로 상태를 올림
    private void auctionInProgress() {
        auctionStarter.start(auctionId);
    }

    private static final class RecordingSubscription implements RoomSubscription {

        // 사람 수는 안 봄, 서로 다른 사람이면 됨
        private static final AtomicLong VIEWER_SERIAL = new AtomicLong();

        private final List<RoomState> received = new ArrayList<>();
        private final long viewerId = VIEWER_SERIAL.incrementAndGet();

        // 끊긴 시점까지 받은 개수를 남겨 순서를 가림
        private int receivedWhenClosed = -1;

        @Override
        public long viewerId() {
            return viewerId;
        }

        List<RoomState> received() {
            return received;
        }

        RoomState lastState() {
            return received.getLast();
        }

        @Override
        public void send(RoomMessage message) {
            if (message instanceof RoomState state) {
                received.add(state);
            }
        }

        @Override
        public void ping() {
        }

        @Override
        public void close() {
            receivedWhenClosed = received.size();
        }

        @Override
        public boolean isOpen() {
            return receivedWhenClosed < 0;
        }

        int receivedWhenClosed() {
            return receivedWhenClosed;
        }
    }
}