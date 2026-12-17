package com.softeer.race.auctionroom.infrastructure;

import com.softeer.race.common.presentation.StreamAdmission;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

// 경매방 현황을 실제로 소켓에 쓰는 일꾼이다. SchedulingConfig 에 두지 않는 것은 그 파일을 네 트랙이 함께 고쳐서다
@Configuration
public class RoomBroadcastConfig {

    // 평소 일꾼 수, 막힌 구독이 없으면 이것으로 충분하다
    @Value("${race.room.broadcast-core-workers}")
    private int coreWorkers;

    // 안 읽는 구독이 일꾼을 붙잡아도 남이 밀리지 않게 동시 구독 상한만큼 늘린다
    @Value("${race.room.broadcast-workers}")
    private int maxWorkers;

    // 막힌 구독이 풀리면 늘어난 일꾼을 걷는다
    private static final int IDLE_WORKER_SECONDS = 60;

    @Bean
    public ThreadPoolTaskExecutor roomBroadcastExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();

        executor.setCorePoolSize(coreWorkers);
        executor.setMaxPoolSize(maxWorkers);
        executor.setKeepAliveSeconds(IDLE_WORKER_SECONDS);

        // 큐가 있으면 일꾼이 늘지 않아 정상 구독이 막힌 구독 뒤에 줄을 선다
        // 넘친 배달은 거절되므로 스트림 수를 roomStreamAdmission 으로 묶는다
        executor.setQueueCapacity(0);
        executor.setThreadNamePrefix("room-broadcast-");

        // 종료는 기본 동작에 맡긴다, 컨텍스트가 닫히면 새 작업을 거부하고 돌던 작업만 끝낸 뒤 내려간다
        // 거부된 뒤에 오는 끝내기는 NonBlockingRoomSubscription 이 부른 자리에서 마저 돌린다
        return executor;
    }

    // 일꾼 상한과 같은 값을 읽는다
    @Bean
    public StreamAdmission roomStreamAdmission() {
        return new StreamAdmission(maxWorkers);
    }
}
