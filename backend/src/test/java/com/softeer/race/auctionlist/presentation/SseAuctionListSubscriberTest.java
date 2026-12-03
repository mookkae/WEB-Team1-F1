package com.softeer.race.auctionlist.presentation;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executor;

import static org.assertj.core.api.Assertions.assertThat;

class SseAuctionListSubscriberTest {

    // 부른 자리에서 그대로 돌린다, 끝내기가 한 번 도는지만 본다
    private static final Executor DIRECT = Runnable::run;

    @Test
    @DisplayName("응답을 돌려주기 전에 서버가 끝내도 끝남을 알린다")
    void closeBeforeResponseStillReportsEnd() {
        // 스프링에 넘기기 전의 응답이다, 이때 끝내면 스프링은 종료 콜백을 등록하지 않는다
        SseAuctionListSubscriber subscriber = new SseAuctionListSubscriber(new SseEmitter(), DIRECT);
        List<String> ended = new ArrayList<>();
        subscriber.onEnded(() -> ended.add("ended"));

        subscriber.close();

        assertThat(ended).containsExactly("ended");
    }
}
