package com.softeer.race.auctionroom.domain;

import com.softeer.race.auction.domain.Auction;
import com.softeer.race.auctionpost.domain.AuctionPost;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.stream.Stream;

import static com.softeer.race.auctionroom.domain.RoomErrorCode.ROOM_ALREADY_CLOSED;
import static com.softeer.race.auctionroom.domain.RoomErrorCode.ROOM_ALREADY_OPEN;
import static com.softeer.race.auctionroom.domain.RoomErrorCode.ROOM_NOT_OPEN_YET;
import static com.softeer.race.auctionroom.domain.RoomErrorCode.ROOM_STREAM_ENDED;
import static com.softeer.race.auctionroom.domain.RoomPhase.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.params.provider.Arguments.arguments;

// 단계 이름은 응답에 그대로 실려 FE 화면 분기의 기준이 된다
// 방 단계는 경매 상태가 아니라 시각에서 파생되고, 경계는 포함/배제를 명시적으로 고정한다
class RoomPhaseTest {

    private static final LocalDateTime PUBLISHED_AT = LocalDateTime.of(2026, 7, 27, 15, 30);
    private static final LocalDateTime START_TIME = LocalDateTime.of(2026, 7, 27, 16, 30);

    // schedule()이 계산하는 값이다, 개장은 시작 30분 전이고 마감은 시작 20분 뒤다
    private static final LocalDateTime ROOM_OPEN_AT = LocalDateTime.of(2026, 7, 27, 16, 0);
    private static final LocalDateTime END_TIME = LocalDateTime.of(2026, 7, 27, 16, 50);

    @Test
    @DisplayName("방 단계 이름과 순서는 화면 계약이라 바뀌면 안 된다")
    void phaseNamesArePartOfTheContract() {
        assertThat(RoomPhase.values())
                .extracting(Enum::name)
                .containsExactly("NOT_OPEN", "WAITING", "LIVE", "RESULT", "CLOSED");
    }

    // 현황 순서를 가릴 때 쓰는 판정이다
    @Test
    @DisplayName("단계의 앞뒤는 시각이 흐르는 순서와 같다")
    void phaseOrderFollowsTime() {
        assertThat(WAITING.isBefore(LIVE)).isTrue();
        assertThat(LIVE.isBefore(RESULT)).isTrue();
        assertThat(RESULT.isBefore(LIVE)).isFalse();
        assertThat(LIVE.isBefore(LIVE)).isFalse();
    }

    @Test
    @DisplayName("입장 거절 사유는 아직 열리지 않음과 이미 끝남으로 갈린다")
    void entryRejectionSplitsByReason() {
        assertThat(RoomPhase.NOT_OPEN.entryRejection()).contains(ROOM_NOT_OPEN_YET);
        assertThat(RoomPhase.CLOSED.entryRejection()).contains(ROOM_ALREADY_CLOSED);

        assertThat(RoomPhase.WAITING.entryRejection()).isEmpty();
        assertThat(RoomPhase.LIVE.entryRejection()).isEmpty();
        assertThat(RoomPhase.RESULT.entryRejection()).isEmpty();
    }

    @Test
    @DisplayName("연결을 열어 두는 단계는 대기와 진행뿐이다, 결과 구간은 들어올 수는 있어도 연결은 받지 않는다")
    void connectionEndsAtDeadline() {
        assertThat(Arrays.stream(RoomPhase.values()).filter(RoomPhase::allowsConnection))
                .containsExactly(RoomPhase.WAITING, RoomPhase.LIVE);

        // 두 문이 갈라지는 유일한 지점이다, 입장 거절 사유가 없는데도 연결은 거절된다
        assertThat(RoomPhase.RESULT.entryRejection()).isEmpty();
    }

    @Test
    @DisplayName("구독 거절 사유는 아직 열리지 않음과 마감됨과 이미 끝남으로 갈린다")
    void streamRejectionSplitsByReason() {
        assertThat(RoomPhase.NOT_OPEN.streamRejection()).contains(ROOM_NOT_OPEN_YET);
        assertThat(RoomPhase.RESULT.streamRejection()).contains(ROOM_STREAM_ENDED);
        assertThat(RoomPhase.CLOSED.streamRejection()).contains(ROOM_ALREADY_CLOSED);

        assertThat(RoomPhase.WAITING.streamRejection()).isEmpty();
        assertThat(RoomPhase.LIVE.streamRejection()).isEmpty();
    }

    @Test
    @DisplayName("개장 안내는 아직 열리지 않은 방만 열어 주고, 끝난 방은 이미 열렸다고 답하지 않는다")
    void openingOpensOnlyBeforeOpen() {
        assertThat(RoomPhase.NOT_OPEN.openingRejection()).isEmpty();

        assertThat(Arrays.stream(RoomPhase.values())
                .filter(phase -> phase.openingRejection().isPresent()))
                .containsExactly(RoomPhase.WAITING, RoomPhase.LIVE, RoomPhase.RESULT, RoomPhase.CLOSED);

        assertThat(RoomPhase.WAITING.openingRejection()).contains(ROOM_ALREADY_OPEN);
        assertThat(RoomPhase.LIVE.openingRejection()).contains(ROOM_ALREADY_OPEN);
        assertThat(RoomPhase.RESULT.openingRejection()).contains(ROOM_ALREADY_OPEN);
        assertThat(RoomPhase.CLOSED.openingRejection()).contains(ROOM_ALREADY_CLOSED);
    }

    @DisplayName("경매방 단계는 조회 시각으로 결정된다")
    @ParameterizedTest(name = "{0}")
    @MethodSource
    void at(String scenario, LocalDateTime now, RoomPhase expected) {
        assertThat(RoomPhase.at(now, ROOM_OPEN_AT, START_TIME, END_TIME)).isEqualTo(expected);
    }

    static Stream<Arguments> at() {
        return Stream.of(
                arguments("개장 직전에는 아직 열리지 않았다", ROOM_OPEN_AT.minusSeconds(1), NOT_OPEN),
                arguments("개장 정각부터 대기가 시작된다", ROOM_OPEN_AT, WAITING),
                arguments("개장과 시작 사이는 대기다", START_TIME.minusSeconds(1), WAITING),
                arguments("시작 정각부터 진행이다", START_TIME, LIVE),
                arguments("마감 직전까지 진행이 유지된다", END_TIME.minusSeconds(1), LIVE),
                arguments("마감 정각부터 결과 확인 구간이다", END_TIME, RESULT),
                arguments("마감 5분 직전까지 결과 구간이다", END_TIME.plusMinutes(5).minusSeconds(1), RESULT),
                arguments("마감 5분이 지나면 완전히 닫힌다", END_TIME.plusMinutes(5), CLOSED)
        );
    }

    // 화면이 남은 열람 시간을 세려면 이 시각이 필요하다, 상수를 열어 화면이 다시 더하게 하지 않는다
    @Test
    @DisplayName("결과 열람이 끝나는 시각이 곧 방이 완전히 닫히는 경계다")
    void resultViewingEndIsTheClosedBoundary() {
        LocalDateTime viewingEnd = RoomPhase.resultViewingEndsAt(END_TIME);

        // 5분을 여기 적지 않는 것이 이 테스트의 핵심이다, 구간을 바꾸면 둘이 함께 움직여야 통과한다
        assertThat(RoomPhase.at(viewingEnd.minusSeconds(1), ROOM_OPEN_AT, START_TIME, END_TIME))
                .isEqualTo(RESULT);
        assertThat(RoomPhase.at(viewingEnd, ROOM_OPEN_AT, START_TIME, END_TIME))
                .isEqualTo(CLOSED);
    }

    @Test
    @DisplayName("소프트클로즈로 마감이 밀리면 원래 마감을 넘겨도 진행 상태다")
    void extendedDeadlineKeepsRoomLive() {
        RoomPhase phase = RoomPhase.at(
                END_TIME.plusSeconds(1), ROOM_OPEN_AT, START_TIME, END_TIME.plusMinutes(3));

        assertThat(phase).isEqualTo(LIVE);
    }

    // 입찰 판정과 단계 판정이 같은 구간을 봐야 한다, 갈라지면 화면이 "진행 중"인 방이 입찰을 거절한다
    @DisplayName("입찰을 받는 시각은 반드시 진행 단계다")
    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {
            "2026-07-27T16:00:00",  // 개장 정각, 아직 대기
            "2026-07-27T16:29:59",
            "2026-07-27T16:30:00",  // 시작 정각, 포함
            "2026-07-27T16:49:59",
            "2026-07-27T16:50:00"   // 마감 정각, 제외
    })
    void biddableExactlyWhenLive(LocalDateTime now) {
        Auction auction = Auction.schedule(AuctionPost.create(null, PUBLISHED_AT), 10_000_000L, START_TIME);

        RoomPhase phase = RoomPhase.at(
                now, auction.getRoomOpenAt(), auction.getStartTime(), auction.getCurrentEndTime());

        assertThat(auction.isBiddableAt(now)).isEqualTo(phase == LIVE);
    }
}
