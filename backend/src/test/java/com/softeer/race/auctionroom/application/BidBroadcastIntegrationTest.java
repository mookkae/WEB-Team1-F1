package com.softeer.race.auctionroom.application;

import com.softeer.race.bid.application.BidService;
import com.softeer.race.support.IntegrationTestSupport;
import com.softeer.race.user.domain.Role;
import com.softeer.race.user.domain.User;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.jdbc.Sql;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

// 입찰이 방을 갱신하는 경로만, 입찰 계약은 BidIntegrationTest
@DisplayName("입찰 브로드캐스트 통합 테스트")
@Sql("/sql/bid-increment-bands.sql")
class BidBroadcastIntegrationTest extends IntegrationTestSupport {

    private static final LocalDateTime NOW = LocalDateTime.of(2026, 8, 3, 20, 45, 12);

    // 시더 기본 시작가와 상승가, 첫 입찰도 시작가 + 상승가 배수
    private static final long START_PRICE = 10_000_000L;
    private static final long INCREMENT = 50_000L;
    private static final long BID_AMOUNT = START_PRICE + INCREMENT;

    @Autowired
    private BidService bidService;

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
    @DisplayName("시나리오 1 : 입찰이 성립하면 보고 있던 사람의 현황이 갱신된다")
    void bidReachesWatchers() {
        // given : 진행 중 방을 한 사람이 봄, 첫 현황은 시작가
        auctionId = liveRoom();
        roomStreamService.subscribe(auctionId, watcher);

        // 첫 현황은 입찰 전이라 입찰에서 온 현황과 갈림
        assertThat(watcher.received()).hasSize(1);
        assertThat(watcher.lastState().bidCounts().bidCount()).isZero();

        // when : 다른 사람이 입찰
        User bidder = users.user("김입찰", Role.DEALER);
        bidService.place(auctionId, bidder.getId(), BID_AMOUNT);

        // then : 조회 없이 갱신된 현황을 받음
        RoomState last = watcher.lastState();

        assertThat(last.currentPrice()).isEqualTo(BID_AMOUNT);
        assertThat(last.bidCounts().bidCount()).isEqualTo(1);
        assertThat(last.bidCounts().bidderCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("시나리오 2 : 마감 직전 입찰로 연장되면 밀린 마감도 함께 나간다")
    void extendedDeadlineReachesWatchers() {
        // given : 마감 10초 전 방을 한 사람이 봄
        auctionId = closingRoom();
        roomStreamService.subscribe(auctionId, watcher);

        // 첫 현황은 밀리기 전 마감이라 밀린 마감과 갈림
        assertThat(watcher.received()).hasSize(1);
        assertThat(watcher.lastState().endAt()).isNotEqualTo(NOW.plusSeconds(30));

        // when : 소프트 클로즈 임계 안 입찰
        User bidder = users.user("김입찰", Role.DEALER);
        bidService.place(auctionId, bidder.getId(), BID_AMOUNT);

        // then : 밀린 마감이 현황에 실림
        assertThat(watcher.lastState().endAt()).isEqualTo(NOW.plusSeconds(30));
    }

    @Test
    @Transactional
    @DisplayName("시나리오 3 : 입찰이 롤백되면 방송도 나가지 않는다")
    void rolledBackBidIsNotBroadcast() {
        // given : 진행 중 방을 한 사람이 봄
        auctionId = liveRoom();
        roomStreamService.subscribe(auctionId, watcher);
        int beforeBid = watcher.received().size();

        // when : 테스트 트랜잭션 안에서 입찰, 끝나며 롤백
        User bidder = users.user("김입찰", Role.DEALER);
        bidService.place(auctionId, bidder.getId(), BID_AMOUNT);

        // then : 롤백될 입찰은 방에 안 나감
        assertThat(watcher.received()).hasSize(beforeBid);
    }

    // 마감 30초 임계 밖, 입찰이 마감을 안 밂
    private long liveRoom() {
        return rooms.room(users.user("박판매", Role.GENERAL), NOW.minusMinutes(15))
                .create();
    }

    // 마감 10초 전, 임계(30초) 안이라 입찰이 마감을 NOW + 30초로 밂
    private long closingRoom() {
        return rooms.room(users.user("박판매", Role.GENERAL), NOW.minusMinutes(20).plusSeconds(10))
                .create();
    }

    // 받은 현황만 기록, 끊김은 안 봄
    private static final class RecordingSubscription implements RoomSubscription {

        // 사람 수는 안 봄, 서로 다른 사람이면 됨
        private static final AtomicLong VIEWER_SERIAL = new AtomicLong();

        private final List<RoomState> received = new ArrayList<>();
        private final long viewerId = VIEWER_SERIAL.incrementAndGet();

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
        }

        @Override
        public boolean isOpen() {
            return true;
        }
    }
}
