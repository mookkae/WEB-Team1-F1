package com.softeer.race.auctionroom.infrastructure;

import com.softeer.race.auctionroom.application.RoomChannel;
import lombok.RequiredArgsConstructor;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

// 내려갈 때 열린 구독을 서버가 끝내 준다, 안 그러면 톰캣이 진행 중인 응답을 제한 시간까지 기다린다
@Component
@RequiredArgsConstructor
public class RoomStreamShutdown implements SmartLifecycle {

    private final RoomChannel roomChannel;

    private volatile boolean running;

    // 정지는 단계가 큰 것부터 돈다. 톰캣의 우아한 종료가 이보다 낮은 단계라 그 대기가 시작되기 전에 끊는다
    @Override
    public int getPhase() {
        return SmartLifecycle.DEFAULT_PHASE;
    }

    @Override
    public void start() {
        running = true;
    }

    @Override
    public void stop() {
        roomChannel.closeAll();
        running = false;
    }

    @Override
    public boolean isRunning() {
        return running;
    }
}
