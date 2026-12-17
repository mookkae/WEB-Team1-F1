package com.softeer.race.auctionroom.presentation;

import com.softeer.race.auctionroom.application.RoomState;
import com.softeer.race.auctionroom.domain.BidCounts;
import com.softeer.race.auctionroom.domain.RoomPhase;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;
import org.jspecify.annotations.NullMarked;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

// 기다리지 않는 쓰기의 규약만 본다, 낡음 판정은 RoomMailboxTest 가, 프레임과 첫 현황은 RoomStreamIntegrationTest 가 본다
class NonBlockingRoomSubscriptionTest {

    private static final long AUCTION = 1L;
    private static final long VIEWER = 7L;

    // 부른 자리에서 그대로 돌린다, 일꾼 수가 아니라 쓰는 규약을 보는 테스트다
    private static final Executor DIRECT = Runnable::run;

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static final Pattern CURRENT_PRICE = Pattern.compile("\"currentPrice\":(\\d+)");

    @Test
    @DisplayName("소켓 자리가 없으면 쓰지 않고, 자리가 나면 이어 쓴다")
    void waitsForRoomWithoutBlocking() {
        // given
        FakeOutput output = new FakeOutput();
        NonBlockingRoomSubscription subscription = attached(output);
        output.fill();

        // when : 부른 스레드가 여기서 돌아와야 한다, 기다리면 일꾼이나 요청 스레드가 이 연결 앞에 묶인다
        subscription.send(stateAt(20_000_000L));

        // then 1
        assertThat(output.currentPrices()).isEmpty();

        // when : 상대가 읽어 자리가 났다
        output.becomeWritable();

        // then 2
        assertThat(output.currentPrices()).containsExactly(20_000_000L);
    }

    @Test
    @DisplayName("멈춘 동안 들어온 현황은 최신 하나만 나간다")
    void keepsOnlyNewestWhileParked() {
        // given : 100 은 나갔고, 자리가 찬 뒤 200 이 들어왔다
        FakeOutput output = new FakeOutput();
        NonBlockingRoomSubscription subscription = attached(output);
        subscription.send(stateAt(100L));
        output.fill();
        subscription.send(stateAt(200L));

        // when : 멈춘 동안 둘이 더 들어온다
        subscription.send(stateAt(300L));
        subscription.send(stateAt(400L));
        output.becomeWritable();

        // then : 자리가 없으면 사서함에서 꺼내지 않는다, 밀린 것은 버리고 최신만 나간다
        assertThat(output.currentPrices()).containsExactly(100L, 400L);
    }

    @Test
    @DisplayName("끝내기는 마지막 프레임이 다 나간 뒤에만 일어난다")
    void completesOnlyAfterLastFrameLeaves() {
        // given
        FakeOutput output = new FakeOutput();
        NonBlockingRoomSubscription subscription = attached(output);
        List<String> ended = new ArrayList<>();
        subscription.onEnded(() -> ended.add("ended"));
        output.fill();

        // when : 마감 현황을 맡긴 직후 방을 끊는다
        subscription.send(stateAt(20_000_000L));
        subscription.close();

        // then 1 : 먼저 끝내면 마감 현황이 사라진다, 그 한 건이 결과 화면의 근거다
        assertThat(output.completedCount()).isZero();
        assertThat(ended).isEmpty();

        // when
        output.becomeWritable();

        // then 2
        assertThat(output.currentPrices()).containsExactly(20_000_000L);
        assertThat(output.completedCount()).isOne();
        assertThat(ended).containsExactly("ended");
    }

    @Test
    @DisplayName("쓰기 오류면 끝내고 끝남을 알린다")
    void writeErrorEndsSubscription() {
        // given
        FakeOutput output = new FakeOutput();
        NonBlockingRoomSubscription subscription = attached(output);
        List<String> ended = new ArrayList<>();
        subscription.onEnded(() -> ended.add("ended"));

        // when : 시한에 걸리거나 상대가 끊으면 컨테이너가 onError 를 부른다
        output.fail(new IOException("끊김"));

        // then : 안 알리면 명부와 입장 자리가 그 연결을 계속 센다
        assertThat(ended).containsExactly("ended");
        assertThat(subscription.isOpen()).isFalse();
    }

    @Test
    @DisplayName("응답 전에 서버가 끝내도 끝남을 알린다")
    void closeBeforeAttachStillReportsEnd() {
        // given : 등록과 방 닫기가 겹쳐 비동기를 열기 전에 끝내기가 온다
        FakeOutput output = new FakeOutput();
        NonBlockingRoomSubscription subscription = new NonBlockingRoomSubscription(AUCTION, VIEWER, DIRECT, JSON);
        List<String> ended = new ArrayList<>();
        subscription.onEnded(() -> ended.add("ended"));

        // when
        subscription.close();
        subscription.attach(output, output::complete);

        // then : 붙자마자 끝낸다, 안 그러면 응답이 만료(90분)까지 열린 채 남는다
        assertThat(ended).containsExactly("ended");
        assertThat(output.completedCount()).isOne();
    }

    private static NonBlockingRoomSubscription attached(FakeOutput output) {
        NonBlockingRoomSubscription subscription = new NonBlockingRoomSubscription(AUCTION, VIEWER, DIRECT, JSON);
        subscription.attach(output, output::complete);
        // 컨테이너는 리스너를 건 뒤 한 번 onWritePossible 을 부른다
        output.becomeWritable();

        return subscription;
    }

    private static RoomState stateAt(long currentPrice) {
        LocalDateTime now = LocalDateTime.of(2026, 8, 16, 12, 0);

        return new RoomState(AUCTION, RoomPhase.LIVE, currentPrice, now.plusMinutes(19), now,
                new BidCounts(1, 1), null, List.of());
    }

    // 소켓처럼 굴되 자리가 찼는지를 테스트가 정한다, 자리가 없는데 쓰면 Tomcat 처럼 던진다
    @NullMarked
    private static final class FakeOutput extends ServletOutputStream {

        private final ByteArrayOutputStream written = new ByteArrayOutputStream();
        private boolean ready = true;
        private WriteListener listener;
        private int completed;

        @Override
        public boolean isReady() {
            return ready;
        }

        @Override
        public void setWriteListener(WriteListener writeListener) {
            listener = writeListener;
        }

        @Override
        public void write(int b) {
            requireReady();
            written.write(b);
        }

        @Override
        public void write(byte[] b, int off, int len) {
            requireReady();
            written.write(b, off, len);
        }

        private void requireReady() {
            if (!ready) {
                throw new IllegalStateException("자리가 없는데 썼다");
            }
        }

        // 상대가 읽지 않아 소켓 버퍼가 찼다
        void fill() {
            ready = false;
        }

        // 상대가 읽어 자리가 났다, 컨테이너가 리스너를 부른다
        void becomeWritable() {
            ready = true;

            try {
                listener.onWritePossible();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        void fail(Throwable cause) {
            listener.onError(cause);
        }

        void complete() {
            completed++;
        }

        int completedCount() {
            return completed;
        }

        String text() {
            return written.toString(StandardCharsets.UTF_8);
        }

        List<Long> currentPrices() {
            List<Long> found = new ArrayList<>();
            Matcher matcher = CURRENT_PRICE.matcher(text());

            while (matcher.find()) {
                found.add(Long.valueOf(matcher.group(1)));
            }

            return found;
        }
    }
}
