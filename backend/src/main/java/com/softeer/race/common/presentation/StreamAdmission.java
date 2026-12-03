package com.softeer.race.common.presentation;

import org.springframework.http.MediaType;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Map;
import java.util.concurrent.Semaphore;

// 열린 스트림 수를 배달 일꾼 상한 아래로 묶는다, 넘치면 입찰 스레드가 배달을 떠맡아 멈춘다
public class StreamAdmission {

    private static final String BUSY_EVENT = "busy";

    // 넘친 화면이 다시 맞기까지의 간격, 2초를 넘기면 안 된다
    public static final long RECONNECT_MILLIS = 1_500L;

    private final Semaphore seats;

    public StreamAdmission(int seats) {
        this.seats = new Semaphore(seats);
    }

    public boolean tryEnter() {
        return seats.tryAcquire();
    }

    // 들어온 것 하나에 한 번만 부른다
    public void leave() {
        seats.release();
    }

    // 200 이 아니면 EventSource 가 다시 걸지 않는다(HTML 표준)
    // 응답 전에 보낸 것은 스프링이 쌓아 두었다 보낸다
    public static SseEmitter busy() {
        SseEmitter emitter = new SseEmitter();

        try {
            // 데이터가 비면 EventSource 가 이벤트를 넘기지 않는다
            emitter.send(SseEmitter.event()
                    .name(BUSY_EVENT)
                    .reconnectTime(RECONNECT_MILLIS)
                    .data(Map.of("retryMillis", RECONNECT_MILLIS), MediaType.APPLICATION_JSON));
        } catch (IOException e) {
            // 응답 전이라 소켓에 쓰지 않는다, 여기로 오면 스프링 동작이 바뀐 것
            throw new UncheckedIOException(e);
        }

        emitter.complete();

        return emitter;
    }
}
