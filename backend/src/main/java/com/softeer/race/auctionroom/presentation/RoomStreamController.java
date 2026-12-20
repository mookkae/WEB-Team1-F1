package com.softeer.race.auctionroom.presentation;

import com.softeer.race.auctionroom.application.RoomStreamService;
import com.softeer.race.auth.domain.AuthenticatedUser;
import com.softeer.race.auth.presentation.annotation.LoginUser;
import com.softeer.race.common.presentation.SseFrame;
import com.softeer.race.common.presentation.StreamAdmission;
import jakarta.servlet.AsyncContext;
import jakarta.servlet.AsyncEvent;
import jakarta.servlet.AsyncListener;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;

@Slf4j
@RestController
@RequestMapping("/api/auctions")
public class RoomStreamController implements RoomStreamApi {

    private final RoomStreamService roomStreamService;

    private final Executor roomBroadcastExecutor;

    private final StreamAdmission roomStreamAdmission;

    private final JsonMapper jsonMapper;

    private final long streamTimeoutMillis;

    private final RoomStreamShutdown roomStreamShutdown;

    // 같은 타입 빈이 여럿이라 한정자 때문에 롬복 생성자 안 씀
    public RoomStreamController(RoomStreamService roomStreamService,
                                @Qualifier("roomBroadcastExecutor") Executor roomBroadcastExecutor,
                                @Qualifier("roomStreamAdmission") StreamAdmission roomStreamAdmission,
                                JsonMapper jsonMapper,
                                @Value("${race.room.stream-timeout}") Duration streamTimeout,
                                RoomStreamShutdown roomStreamShutdown) {
        this.roomStreamService = roomStreamService;
        this.roomBroadcastExecutor = roomBroadcastExecutor;
        this.roomStreamAdmission = roomStreamAdmission;
        this.jsonMapper = jsonMapper;
        this.streamTimeoutMillis = streamTimeout.toMillis();
        this.roomStreamShutdown = roomStreamShutdown;
    }

    @Override
    @GetMapping(path = "/{auctionId}/room/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public void stream(
            @PathVariable("auctionId") long auctionId,

            // AuthInterceptor는 이 파라미터로 로그인 판정, 지우면 비로그인에 열림
            @LoginUser AuthenticatedUser authenticatedUser,
            HttpServletRequest request,
            HttpServletResponse response) throws IOException {
        response.setContentType(MediaType.TEXT_EVENT_STREAM_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-cache");

        if (!roomStreamAdmission.tryEnter()) {
            log.debug("경매방 스트림 자리가 다 차 혼잡을 보낸다, 경매 {}", auctionId);
            // 응답 전 짧은 한 번이라 블로킹이어도 안 묶임
            response.getOutputStream().write(SseFrame.busy(StreamAdmission.RECONNECT_MILLIS).bytes());
            response.flushBuffer();
            return;
        }

        NonBlockingRoomSubscription subscription = new NonBlockingRoomSubscription(
                auctionId, authenticatedUser.id(), roomBroadcastExecutor, jsonMapper);

        // 끝남 알림과 컨테이너 콜백이 둘 다 해제를 부름
        AtomicBoolean unsubscribed = new AtomicBoolean();
        Runnable unsubscribe = () -> {
            if (unsubscribed.compareAndSet(false, true)) {
                // 콜백 스레드라 주입 빈으로 불러야 트랜잭션 프록시를 탐
                try {
                    roomStreamService.unsubscribe(auctionId, subscription);
                } finally {
                    roomStreamAdmission.leave();
                }
            }
        };
        subscription.onEnded(unsubscribe);

        // 붙기 전 정지도 덮게 만들 때 적음
        roomStreamShutdown.opened(subscription);

        // 거절은 비동기 전이라 평소 오류 응답
        try {
            roomStreamService.subscribe(auctionId, subscription);
        } catch (RuntimeException e) {
            roomStreamShutdown.closed(subscription);
            unsubscribe.run();
            throw e;
        }

        AsyncContext async = openAsync(request, auctionId, subscription, unsubscribe);
        subscription.attach(response.getOutputStream(), async::complete, () -> TomcatResponses.closeNow(async));
    }

    private AsyncContext openAsync(HttpServletRequest request, long auctionId,
                                   NonBlockingRoomSubscription subscription, Runnable unsubscribe) {
        AsyncContext async = request.startAsync();
        async.setTimeout(streamTimeoutMillis);
        async.addListener(new AsyncListener() {
            @Override
            public void onComplete(AsyncEvent event) {
                // 실제 끝남에만 지움, 만료 해제 뒤에도 응답은 남음
                roomStreamShutdown.closed(subscription);
                unsubscribe.run();
            }

            @Override
            public void onTimeout(AsyncEvent event) {
                subscription.close();
                unsubscribe.run();

                // 배달원이 먼저 끝낸 응답이면 거절됨, 원하던 상태
                try {
                    event.getAsyncContext().complete();
                } catch (RuntimeException e) {
                    log.debug("경매방 만료 뒤 끝내기 실패, 경매 {}", auctionId, e);
                }
            }

            @Override
            public void onError(AsyncEvent event) {
                // 클라이언트 정상 종료도 여기로 옴, 경고면 소음
                log.debug("경매방 현황 연결 오류, 경매 {}", auctionId, event.getThrowable());
                unsubscribe.run();

                // 안 끝내면 컨테이너가 오류 페이지를 블로킹으로 써 요청 스레드가 묶임
                try {
                    event.getAsyncContext().complete();
                } catch (RuntimeException e) {
                    log.debug("경매방 오류 뒤 끝내기 실패, 경매 {}", auctionId, e);
                }
            }

            @Override
            public void onStartAsync(AsyncEvent event) {
            }
        });

        return async;
    }
}
