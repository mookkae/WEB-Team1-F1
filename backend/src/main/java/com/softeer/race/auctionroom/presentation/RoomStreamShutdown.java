package com.softeer.race.auctionroom.presentation;

import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

// 안 끝내면 톰캣이 열린 응답을 제한 시간까지 기다림
@Component
public class RoomStreamShutdown implements SmartLifecycle {

    // 명부와 따로 둠, 방 닫기·만료로 빠져도 응답이 끝날 때까지 남김
    private final Set<NonBlockingRoomSubscription> openStreams = ConcurrentHashMap.newKeySet();

    private volatile boolean running;

    void opened(NonBlockingRoomSubscription subscription) {
        openStreams.add(subscription);
    }

    void closed(NonBlockingRoomSubscription subscription) {
        openStreams.remove(subscription);
    }

    // 더 낮은 단계인 우아한 종료보다 먼저 끊음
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
        openStreams.forEach(NonBlockingRoomSubscription::closeNow);
        running = false;
    }

    @Override
    public boolean isRunning() {
        return running;
    }
}
