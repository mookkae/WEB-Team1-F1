package com.softeer.race.common.presentation;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

// 브라우저 EventSource 가 읽는 모양을 지킨다, 모양이 틀리면 화면이 조용히 멈춘다
class SseFrameTest {

    @Test
    @DisplayName("현황 프레임은 data 한 줄과 빈 줄로 끝난다")
    void dataFrameEndsWithBlankLine() {
        // given & when
        SseFrame frame = SseFrame.data("{\"currentPrice\":1}");

        // then : 빈 줄이 없으면 브라우저가 다음 프레임과 한 건으로 붙여 읽는다
        assertThat(text(frame)).isEqualTo("data:{\"currentPrice\":1}\n\n");
    }

    @Test
    @DisplayName("재연결 간격을 실으면 맨 앞에 retry 줄이 온다")
    void retryLineComesFirst() {
        // given & when
        SseFrame frame = SseFrame.data("{}").withRetry(1_500L);

        // then : 간격은 연결마다 한 번이면 브라우저가 기억한다, 앞에 두어 첫 이벤트와 함께 읽히게 한다
        assertThat(text(frame)).isEqualTo("retry:1500\ndata:{}\n\n");
    }

    @Test
    @DisplayName("이름 있는 프레임은 event 줄을 단다")
    void namedFrameCarriesEventLine() {
        // given & when
        SseFrame frame = SseFrame.named("viewers", "{\"viewerCount\":3}");

        // then : 화면은 이 이름으로 리스너를 나눠 단다
        assertThat(text(frame)).isEqualTo("event:viewers\ndata:{\"viewerCount\":3}\n\n");
    }

    @Test
    @DisplayName("확인 신호는 주석 한 줄이다")
    void commentFrameIsIgnoredByBrowser() {
        // given & when
        SseFrame frame = SseFrame.comment("keep-alive");

        // then : 콜론으로 시작하는 줄은 브라우저가 이벤트로 넘기지 않는다, 연결이 살았는지만 찔러 본다
        assertThat(text(frame)).isEqualTo(":keep-alive\n\n");
    }

    @Test
    @DisplayName("혼잡 프레임은 이름과 재연결 간격과 간격 본문을 싣는다")
    void busyFrameTellsWhenToRetry() {
        // given & when
        SseFrame frame = SseFrame.busy(1_500L);

        // then : 데이터가 비면 EventSource 가 이벤트를 넘기지 않는다, 그래서 간격을 본문에도 싣는다
        assertThat(text(frame)).isEqualTo("retry:1500\nevent:busy\ndata:{\"retryMillis\":1500}\n\n");
    }

    @Test
    @DisplayName("data 에 줄바꿈이 있으면 프레임을 만들 수 없다")
    void rejectsLineBreakInData() {
        // when & then : 줄바꿈이 들어가면 브라우저가 한 건을 두 건으로 가르고 뒤쪽은 버린다
        assertThatThrownBy(() -> SseFrame.data("{\"a\":\n1}"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static String text(SseFrame frame) {
        return new String(frame.bytes(), StandardCharsets.UTF_8);
    }
}
