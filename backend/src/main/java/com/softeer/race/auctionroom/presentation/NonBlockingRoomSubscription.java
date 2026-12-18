package com.softeer.race.auctionroom.presentation;

import com.softeer.race.auctionroom.application.RoomMessage;
import com.softeer.race.auctionroom.application.RoomState;
import com.softeer.race.auctionroom.application.RoomSubscription;
import com.softeer.race.auctionroom.application.ViewerCount;
import com.softeer.race.auctionroom.presentation.response.RoomStateResponse;
import com.softeer.race.auctionroom.presentation.response.ViewerCountResponse;
import com.softeer.race.common.presentation.SseFrame;
import com.softeer.race.common.presentation.StreamAdmission;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;
import lombok.extern.slf4j.Slf4j;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;

// 버퍼가 차면 안 기다리고 돌아감, 자리가 나면 onWritePossible
// 쓰는 쪽은 claimDrain으로 하나, 멈춘 동안도 claim을 쥠
@Slf4j
class NonBlockingRoomSubscription implements RoomSubscription, WriteListener {

    private static final String VIEWERS_EVENT = "viewers";

    private final long auctionId;
    private final long viewerId;
    private final Executor workers;
    private final JsonMapper jsonMapper;
    private final RoomMailbox mailbox = new RoomMailbox();
    private final Deque<SseFrame> backlog = new ArrayDeque<>();

    // isReady 전에 세움, 곧바로 온 onWritePossible도 이어 쓰게
    private final AtomicBoolean parked = new AtomicBoolean();

    private volatile ServletOutputStream out;
    private volatile Runnable completeResponse;

    // 붙기 전에는 버릴 응답이 없다
    private volatile Runnable abortResponse = () -> {
    };

    private volatile boolean attached;
    private volatile boolean alive = true;
    private volatile boolean closing;

    // 연결마다 한 번이면 브라우저가 기억, 쓰는 쪽이 하나라 동기화 불필요
    private boolean retryAdvertised;

    // backlog 마지막 프레임 뒤에 끝냄
    private boolean completeAfterBacklog;
    private final AtomicBoolean completed = new AtomicBoolean();

    private volatile Runnable onEnded = () -> {
    };

    // 끝남 확인 직후 끼어들기를 테스트가 만든다
    private final Runnable afterAttachCheck;

    // 끝남 확인과 손잡이 적기 사이에 끝내기가 끼면 끊을 응답이 없다
    private final Object lifecycle = new Object();

    NonBlockingRoomSubscription(long auctionId, long viewerId, Executor workers, JsonMapper jsonMapper) {
        this(auctionId, viewerId, workers, jsonMapper, () -> {
        });
    }

    NonBlockingRoomSubscription(long auctionId, long viewerId, Executor workers, JsonMapper jsonMapper,
                                Runnable afterAttachCheck) {
        this.auctionId = auctionId;
        this.viewerId = viewerId;
        this.workers = workers;
        this.jsonMapper = jsonMapper;
        this.afterAttachCheck = afterAttachCheck;
    }

    void attach(ServletOutputStream out, Runnable completeResponse, Runnable abortResponse) {
        synchronized (lifecycle) {
            if (completed.get()) {
                completeResponse.run();
                return;
            }

            afterAttachCheck.run();

            this.out = out;
            this.completeResponse = completeResponse;
            this.abortResponse = abortResponse;
            out.setWriteListener(this);
        }
    }

    void onEnded(Runnable onEnded) {
        this.onEnded = onEnded;
    }

    @Override
    public void send(RoomMessage message) {
        if (!isOpen()) {
            return;
        }

        mailbox.offer(message);
        startDrain();
    }

    @Override
    public void ping() {
        if (!isOpen()) {
            return;
        }

        mailbox.requestPing();
        startDrain();
    }

    @Override
    public void close() {
        closing = true;

        // 붙기 전이면 보낼 것 없음, 기다리면 만료까지 열림
        if (out == null) {
            complete();
            return;
        }

        mailbox.requestClose();
        startDrain();
    }

    // 기다리면 안 읽는 손님이 종료를 붙잡음, 버린 것은 다시 붙을 때 첫 카드가 채움
    // 멈춘 것만 고르면 판정 뒤 멈춘 구독이 샘
    void closeNow() {
        closing = true;
        alive = false;

        // 끝난 응답은 컨테이너가 다른 요청에 재사용
        if (completed.get()) {
            return;
        }

        abortResponse.run();
        complete();
    }

    @Override
    public boolean isOpen() {
        return alive && !closing;
    }

    @Override
    public long viewerId() {
        return viewerId;
    }

    @Override
    public void onWritePossible() {
        attached = true;

        if (parked.compareAndSet(true, false)) {
            dispatch();
            return;
        }

        startDrain();
    }

    @Override
    public void onError(Throwable t) {
        log.debug("경매방 논블로킹 쓰기 오류, 경매 {}", auctionId, t);
        complete();
    }

    private void startDrain() {
        if (!attached || !mailbox.claimDrain()) {
            return;
        }

        dispatch();
    }

    private void dispatch() {
        try {
            workers.execute(this::drain);
        } catch (RejectedExecutionException e) {
            // 쓰기가 안 기다려 부른 자리에서 해도 안 묶임
            drain();
        }
    }

    private void drain() {
        try {
            if (parkedOnBacklog()) {
                return;
            }

            boolean more = true;

            while (more) {
                for (RoomMessage message : mailbox.drainMessages()) {
                    if (alive) {
                        backlog.add(frame(message));
                    }
                }

                if (mailbox.drainPing() && alive) {
                    backlog.add(SseFrame.comment("keep-alive"));
                }

                if (mailbox.drainClose()) {
                    completeAfterBacklog = true;
                }

                if (parkedOnBacklog()) {
                    return;
                }

                more = mailbox.renewDrain();
            }
        } catch (JacksonException e) {
            // 방 전원이 같은 현황에서 끊긴다, 끊김과 섞이면 서버 결함이 안 보인다
            log.warn("경매방 현황을 JSON으로 바꾸지 못했다, 경매 {}", auctionId, e);
            endOnFailure();
        } catch (IOException | RuntimeException e) {
            log.debug("경매방 논블로킹 쓰기 실패, 경매 {}", auctionId, e);
            endOnFailure();
        }
    }

    // 끝난 구독이라 claim을 안 놓음
    private void endOnFailure() {
        alive = false;
        backlog.clear();
        complete();
    }

    // 자리 없어 멈췄으면 참, claim을 쥔 채 onWritePossible 대기
    private boolean parkedOnBacklog() throws IOException {
        while (!backlog.isEmpty()) {
            if (parkIfFull()) {
                return true;
            }

            out.write(backlog.removeFirst().bytes());
        }

        if (!alive && !completeAfterBacklog) {
            return false;
        }

        if (parkIfFull()) {
            return true;
        }

        out.flush();

        if (completeAfterBacklog) {
            // 마지막 프레임이 버퍼에 있으면 자리가 난 뒤 끝냄
            if (parkIfFull()) {
                return true;
            }

            completeAfterBacklog = false;
            complete();
        }

        return false;
    }

    private boolean parkIfFull() {
        parked.set(true);

        if (!out.isReady()) {
            return true;
        }

        parked.set(false);

        return false;
    }

    private void complete() {
        alive = false;

        synchronized (lifecycle) {
            if (!completed.compareAndSet(false, true)) {
                return;
            }

            Runnable response = completeResponse;

            if (response != null) {
                try {
                    response.run();
                } catch (RuntimeException e) {
                    // 이미 회수된 응답, 원하던 상태
                    log.debug("경매방 연결을 끝내는 중 이미 닫혀 있었다, 경매 {}", auctionId, e);
                }
            }
        }

        onEnded.run();
    }

    // 현황에 이름을 붙이면 기본 이벤트로 받던 화면이 멈춤
    private SseFrame frame(RoomMessage message) {
        SseFrame frame = switch (message) {
            case RoomState state -> SseFrame.data(jsonMapper.writeValueAsString(RoomStateResponse.from(state)));
            case ViewerCount viewers -> SseFrame.named(VIEWERS_EVENT,
                    jsonMapper.writeValueAsString(ViewerCountResponse.from(viewers)));
        };

        if (retryAdvertised) {
            return frame;
        }

        retryAdvertised = true;

        return frame.withRetry(StreamAdmission.RECONNECT_MILLIS);
    }
}
