package com.softeer.race.auctionroom.infrastructure;

import com.softeer.race.common.presentation.StreamAdmission;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

// 경매방 현황을 실제로 소켓에 쓰는 일꾼이다. SchedulingConfig 에 두지 않는 것은 그 파일을 네 트랙이 함께 고쳐서다
@Configuration
public class RoomBroadcastConfig {

    @Value("${race.room.broadcast-workers}")
    private int workers;

    @Value("${race.room.stream-seats}")
    private int streamSeats;

    @Bean
    public ThreadPoolTaskExecutor roomBroadcastExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();

        // 쓰기가 기다리지 않아 막힌 연결이 일꾼을 붙잡지 않는다, 늘릴 까닭이 없다
        executor.setCorePoolSize(workers);
        executor.setMaxPoolSize(workers);

        // 구독마다 일이 하나라 줄 길이는 구독 수를 넘지 않는다
        executor.setQueueCapacity(Integer.MAX_VALUE);
        executor.setThreadNamePrefix("room-broadcast-");

        // 종료는 기본 동작에 맡긴다, 컨텍스트가 닫히면 새 작업을 거부하고 돌던 작업만 끝낸 뒤 내려간다
        // 거부된 뒤에 오는 끝내기는 NonBlockingRoomSubscription 이 부른 자리에서 마저 돌린다
        return executor;
    }

    @Bean
    public StreamAdmission roomStreamAdmission() {
        return new StreamAdmission(streamSeats);
    }
}
