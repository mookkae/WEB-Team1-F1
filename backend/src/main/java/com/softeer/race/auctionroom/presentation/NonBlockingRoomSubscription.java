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
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;

// 소켓 버퍼가 차면 기다리지 않고 돌아간다, 자리가 나면 컨테이너가 onWritePossible 로 다시 부른다
// 한 구독에 쓰는 쪽은 사서함의 claimDrain 으로 하나만 둔다, 멈춘 동안에도 claim 을 쥐어 다른 일꾼이 끼지 않는다
@Slf4j
class NonBlockingRoomSubscription implements RoomSubscription, WriteListener {

    private static final String VIEWERS_EVENT = "viewers";

    private final long auctionId;
    private final long viewerId;
    private final Executor workers;
    private final JsonMapper jsonMapper;
    private final RoomMailbox mailbox = new RoomMailbox();
    private final Deque<SseFrame> backlog = new ArrayDeque<>();

    // isReady 를 묻기 전에 세운다, 거짓을 받은 직후 컨테이너가 onWritePossible 을 불러도 이것을 보고 이어 쓴다
    private final AtomicBoolean parked = new AtomicBoolean();

    private volatile ServletOutputStream out;
    private volatile Runnable completeResponse;

    // 붙기 전에는 버릴 응답이 없다
    private volatile Runnable abortResponse = () -> {
    };

    private volatile boolean attached;
    private volatile boolean alive = true;
    private volatile boolean closing;

    // 연결마다 한 번이면 브라우저가 기억한다, 쓰는 쪽이 하나라 동기화가 필요 없다
    private boolean retryAdvertised;

    // backlog 의 마지막 프레임 뒤에 끝내야 한다
    private boolean completeAfterBacklog;
    private final AtomicBoolean completed = new AtomicBoolean();

    private volatile Runnable onEnded = () -> {
    };

    NonBlockingRoomSubscription(long auctionId, long viewerId, Executor workers, JsonMapper jsonMapper) {
        this.auctionId = auctionId;
        this.viewerId = viewerId;
        this.workers = workers;
        this.jsonMapper = jsonMapper;
    }

    void attach(ServletOutputStream out, Runnable completeResponse, Runnable abortResponse) {
        if (completed.get()) {
            completeResponse.run();
            return;
        }

        this.out = out;
        this.completeResponse = completeResponse;
        this.abortResponse = abortResponse;
        out.setWriteListener(this);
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

        // 붙기 전이면 보낼 프레임이 없다, 기다리면 응답이 만료까지 열린 채 남는다
        if (out == null) {
            complete();
            return;
        }

        mailbox.requestClose();
        startDrain();
    }

    // 멈춘 구독만 고르면 판정 뒤에 멈추는 구독이 샌다
    @Override
    public void closeNow() {
        closing = true;
        alive = false;

        // 끝난 응답은 컨테이너가 다른 요청에 다시 쓴다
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
            // 쓰기가 기다리지 않으므로 부른 자리에서 해도 그 스레드가 묶이지 않는다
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
        } catch (IOException | RuntimeException e) {
            log.debug("경매방 논블로킹 쓰기 실패, 경매 {}", auctionId, e);
            alive = false;
            backlog.clear();
            // claim 은 놓지 않는다, 끝난 구독이라 더 쓸 일이 없다
            complete();
        }
    }

    // 자리가 없어 멈췄으면 참, claim 을 쥔 채 onWritePossible 을 기다린다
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
            // 마지막 프레임이 아직 버퍼에 있으면 자리가 난 뒤에 끝낸다, 표시는 쥔 채로 멈춘다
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

        if (!completed.compareAndSet(false, true)) {
            return;
        }

        Runnable response = completeResponse;

        if (response != null) {
            try {
                response.run();
            } catch (RuntimeException e) {
                // 컨테이너가 이미 회수한 응답이다, 원하던 상태는 되어 있다
                log.debug("경매방 연결을 끝내는 중 이미 닫혀 있었다, 경매 {}", auctionId, e);
            }
        }

        onEnded.run();
    }

    // 현황에 이름을 붙이면 기본 이벤트로 받던 화면이 멈춘다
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
