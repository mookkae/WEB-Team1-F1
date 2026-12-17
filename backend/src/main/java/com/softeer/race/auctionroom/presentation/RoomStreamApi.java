package com.softeer.race.auctionroom.presentation;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import com.softeer.race.auctionroom.presentation.response.RoomStateResponse;
import com.softeer.race.auth.domain.AuthenticatedUser;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.MediaType;

import java.io.IOException;

@Tag(name = "AuctionRoom", description = "경매방 현황 조회 API")
public interface RoomStreamApi {

    @Operation(summary = "경매방 현황 실시간 구독",
            description = "연결을 열어 둔 채로 방 현황이 바뀔 때마다 현재 상태 전체를 내려줍니다. "
                    + "자리를 얻은 연결마다(처음이든 끊겼다 다시 붙었든) 그 순간의 현황을 먼저 한 번 받고, "
                    + "그 뒤의 변화는 최신 값이 반드시 옵니다(느리면 중간 값은 건너뜁니다). 방 조회와 구독 사이에 바뀐 값도 이 첫 현황에 담깁니다. "
                    + "이후에는 사람이 드나들거나 입찰이 성립할 때마다 옵니다. "
                    + "변경분이 아니라 매번 전체라 한 건을 놓쳐도 다음 전송이 덮습니다. "
                    + "보는 사람을 가리지 않아 내 입찰 표시도 낙찰자 본인 여부도 없습니다. 마스킹된 이름을 "
                    + "직접 비교하면 동명이인에서 틀리므로 그 둘은 조회 API로 받습니다. "
                    + "연결은 방이 열린 뒤 마감까지 열립니다. 입찰 시작 전 대기 구간에도 열려 사람이 모이는 것이 보입니다. "
                    + "마감되면 마지막 현황을 한 번 보내고 서버가 끊으므로, 다시 구독하지 말고 결과 요약 API로 갑니다. "
                    + "현황 조회는 마감 뒤에도 열려 있습니다. 모든 시각은 KST입니다. "
                    + "자리가 다 찼으면 busy 를 보내고 응답을 끝냅니다. 브라우저는 실려 온 간격 뒤에 다시 붙고, "
                    + "그동안 화면은 busy 를 받을 때마다 현황 조회로 값을 맞춥니다. 그 조회 응답이 그사이 받은 현황보다 "
                    + "가격이 낮거나, 같은 가격에서 단계가 앞이면 낡은 것이라 버립니다. "
                    + "EventSource는 다른 출처에 자격 증명을 기본으로 보내지 않으므로 withCredentials를 켜야 "
                    + "세션 쿠키가 실립니다.")
    @ApiResponse(responseCode = "200", description = "현황 스트림을 엽니다.",
            content = @Content(mediaType = MediaType.TEXT_EVENT_STREAM_VALUE,
                    schema = @Schema(implementation = RoomStateResponse.class)))
    @ApiResponse(responseCode = "401", description = "세션 쿠키가 없거나 만료된 경우입니다.")
    @ApiResponse(responseCode = "404", description = "없는 경매이거나 경매글이 삭제된 경우입니다.")
    @ApiResponse(responseCode = "409",
            description = "아직 열리지 않았거나(ROOM_NOT_OPEN_YET), 마감돼 현황 전송이 끝났거나"
                    + "(ROOM_STREAM_ENDED), 이미 종료된(ROOM_ALREADY_CLOSED) 방입니다. "
                    + "첫째는 기다렸다 다시 열면 되고 나머지 둘은 결과 요약 API로 가야 합니다.")
    void stream(
            @Parameter(description = "경매 식별자", example = "1") long auctionId,

            // 값을 쓰지 않고 로그인 요구를 선언하는 파라미터다, 요청에 실리지 않으므로 문서에서 감춘다
            @Parameter(hidden = true) AuthenticatedUser authenticatedUser,
            @Parameter(hidden = true) HttpServletRequest request,
            @Parameter(hidden = true) HttpServletResponse response) throws IOException;
}
