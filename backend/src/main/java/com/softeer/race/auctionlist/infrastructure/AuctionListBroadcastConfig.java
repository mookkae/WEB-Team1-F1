package com.softeer.race.auctionlist.infrastructure;

import com.softeer.race.common.presentation.StreamAdmission;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

// 목록 현황을 실제로 소켓에 쓰는 일꾼이다. 경매방 풀과 나눠 두어 느린 목록 구독자가 방 배달을 잡지 않게 한다
@Configuration
public class AuctionListBroadcastConfig {

    // 평소 일꾼 수, 막힌 구독이 없으면 이것으로 충분하다
    @Value("${race.list.broadcast-core-workers}")
    private int coreWorkers;

    // 경매방과 같은 이유
    @Value("${race.list.broadcast-workers}")
    private int maxWorkers;

    // 막힌 구독이 풀리면 늘어난 일꾼을 걷는다
    private static final int IDLE_WORKER_SECONDS = 60;

    @Bean
    public ThreadPoolTaskExecutor auctionListBroadcastExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();

        executor.setCorePoolSize(coreWorkers);
        executor.setMaxPoolSize(maxWorkers);
        executor.setKeepAliveSeconds(IDLE_WORKER_SECONDS);

        // RoomBroadcastConfig 와 같은 이유
        executor.setQueueCapacity(0);
        executor.setThreadNamePrefix("list-broadcast-");

        // 종료는 기본 동작에 맡긴다, 컨텍스트가 닫히면 새 작업을 거부하고 돌던 작업만 끝낸 뒤 내려간다
        // 거부된 뒤에 오는 끝내기는 SseAuctionListSubscriber 가 부른 자리에서 마저 돌린다
        return executor;
    }

    // 일꾼 상한과 같은 값을 읽는다
    @Bean
    public StreamAdmission auctionListStreamAdmission() {
        return new StreamAdmission(maxWorkers);
    }
}
