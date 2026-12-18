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

    // 롬복 생성자를 안 쓰는 것은 한정자 때문이다, 주기 작업 스케줄러 다섯도 Executor 라 타입만으로는 후보가 여섯이다
    // 목록 자리와 타입이 같아 한정자로 고른다
    public RoomStreamController(RoomStreamService roomStreamService,
                                @Qualifier("roomBroadcastExecutor") Executor roomBroadcastExecutor,
                                @Qualifier("roomStreamAdmission") StreamAdmission roomStreamAdmission,
                                JsonMapper jsonMapper,
                                @Value("${race.room.stream-timeout}") Duration streamTimeout) {
        this.roomStreamService = roomStreamService;
        this.roomBroadcastExecutor = roomBroadcastExecutor;
        this.roomStreamAdmission = roomStreamAdmission;
        this.jsonMapper = jsonMapper;
        this.streamTimeoutMillis = streamTimeout.toMillis();
    }

    @Override
    @GetMapping(path = "/{auctionId}/room/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public void stream(
            @PathVariable("auctionId") long auctionId,

            // AuthInterceptor 가 인증 요구를 이 파라미터의 유무로만 판정하므로 로그인을 요구하는
            // 유일한 선언 수단이다, 값을 안 쓰게 바뀌더라도 지우면 구독이 조용히 비로그인에 열린다
            @LoginUser AuthenticatedUser authenticatedUser,
            HttpServletRequest request,
            HttpServletResponse response) throws IOException {
        response.setContentType(MediaType.TEXT_EVENT_STREAM_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-cache");

        if (!roomStreamAdmission.tryEnter()) {
            log.debug("경매방 스트림 자리가 다 차 혼잡을 보낸다, 경매 {}", auctionId);
            // 응답 전 한 번 쓰는 짧은 프레임이라 블로킹으로 써도 묶이지 않는다
            response.getOutputStream().write(SseFrame.busy(StreamAdmission.RECONNECT_MILLIS).bytes());
            response.flushBuffer();
            return;
        }

        NonBlockingRoomSubscription subscription = new NonBlockingRoomSubscription(
                auctionId, authenticatedUser.id(), roomBroadcastExecutor, jsonMapper);

        // 끝남 알림과 컨테이너 콜백이 잇달아 와서 해제가 두 번 불린다
        AtomicBoolean unsubscribed = new AtomicBoolean();
        Runnable unsubscribe = () -> {
            if (unsubscribed.compareAndSet(false, true)) {
                // 콜백은 요청 스레드가 아니다, 주입받은 빈으로 불러야 트랜잭션 프록시를 탄다
                try {
                    roomStreamService.unsubscribe(auctionId, subscription);
                } finally {
                    roomStreamAdmission.leave();
                }
            }
        };
        subscription.onEnded(unsubscribe);

        // 구독이 거절되면 비동기를 열기 전이라 평소 오류 응답으로 나간다
        try {
            roomStreamService.subscribe(auctionId, subscription);
        } catch (RuntimeException e) {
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
                unsubscribe.run();
            }

            @Override
            public void onTimeout(AsyncEvent event) {
                subscription.close();
                unsubscribe.run();
                event.getAsyncContext().complete();
            }

            @Override
            public void onError(AsyncEvent event) {
                // 클라이언트 정상 종료도 여기로 오므로 경고면 소음이 된다
                log.debug("경매방 현황 연결 오류, 경매 {}", auctionId, event.getThrowable());
                unsubscribe.run();

                // 끝내지 않으면 컨테이너가 오류 페이지를 블로킹으로 써 요청 스레드가 묶인다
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
