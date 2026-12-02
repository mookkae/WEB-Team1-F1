package com.softeer.race.auctionroom.application;

import com.softeer.race.auctionroom.domain.BidCounts;
import com.softeer.race.auctionroom.domain.RoomPhase;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

// 사서함이 이 판정으로 늦게 온 현황을 버린다
class RoomStateTest {

    private static final LocalDateTime NOW = LocalDateTime.of(2026, 8, 16, 12, 0);

    @Test
    @DisplayName("현재가가 더 낮은 현황은 낡았다")
    void lowerPriceIsStale() {
        assertThat(state(RoomPhase.LIVE, 15_000_000L).isStalerThan(state(RoomPhase.LIVE, 20_000_000L))).isTrue();
    }

    @Test
    @DisplayName("현재가가 같고 단계도 같으면 낡지 않았다, 호가창과 집계가 갱신되어야 한다")
    void samePriceSamePhaseIsNotStale() {
        assertThat(state(RoomPhase.LIVE, 20_000_000L).isStalerThan(state(RoomPhase.LIVE, 20_000_000L))).isFalse();
    }

    // 마감 직전 입찰의 갱신이 늦어 결과 현황 뒤에 오는 경우다, 현재가가 같아 값으로는 못 가린다
    @Test
    @DisplayName("현재가가 같아도 결과 뒤에 온 진행 중 현황은 낡았다")
    void livePriceAfterResultIsStale() {
        assertThat(state(RoomPhase.LIVE, 20_000_000L).isStalerThan(state(RoomPhase.RESULT, 20_000_000L))).isTrue();
    }

    @Test
    @DisplayName("현재가가 같고 단계가 앞으로 가면 낡지 않았다")
    void resultAfterLiveIsNotStale() {
        assertThat(state(RoomPhase.RESULT, 20_000_000L).isStalerThan(state(RoomPhase.LIVE, 20_000_000L))).isFalse();
    }

    @Test
    @DisplayName("더 높은 현재가는 단계가 앞이어도 낡지 않았다")
    void higherPriceWinsOverPhase() {
        assertThat(state(RoomPhase.LIVE, 25_000_000L).isStalerThan(state(RoomPhase.RESULT, 20_000_000L))).isFalse();
    }

    private static RoomState state(RoomPhase phase, long currentPrice) {
        return new RoomState(1L, phase, currentPrice, NOW.plusMinutes(19), NOW, new BidCounts(1, 1), null, List.of());
    }
}
