package com.softeer.race.auctionroom.presentation;

import com.softeer.race.auctionroom.application.RoomState;
import com.softeer.race.auctionroom.domain.BidCounts;
import com.softeer.race.auctionroom.domain.RoomPhase;
import com.softeer.race.auctionroom.presentation.response.RoomStateResponse;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import tools.jackson.core.JsonGenerator;
import tools.jackson.databind.DatabindException;
import tools.jackson.databind.SerializationContext;
import tools.jackson.databind.ValueSerializer;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.module.SimpleModule;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicReference;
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
    @ExtendWith(OutputCaptureExtension.class)
    @DisplayName("현황을 JSON으로 못 바꾸면 경고를 남기고 끝낸다")
    void serializationFailureIsWarned(CapturedOutput log) {
        // given : 현황을 JSON으로 못 바꾸는 매퍼
        JsonMapper broken = JsonMapper.builder()
                .addModule(new SimpleModule().addSerializer(RoomStateResponse.class, new ValueSerializer<>() {
                    @Override
                    public void serialize(RoomStateResponse value, JsonGenerator generator, SerializationContext context) {
                        throw DatabindException.from(generator, "JSON으로 못 바꿈");
                    }
                }))
                .build();
        FakeOutput output = new FakeOutput();
        NonBlockingRoomSubscription subscription = new NonBlockingRoomSubscription(AUCTION, VIEWER, DIRECT, broken);
        subscription.attach(output, output::complete, output::abort);
        output.becomeWritable();
        List<String> ended = new ArrayList<>();
        subscription.onEnded(() -> ended.add("ended"));

        // when
        subscription.send(stateAt(100));

        // then : 방 전원이 같은 현황에서 끊기는데 조용하면 운영자가 서버 결함을 모른다
        assertThat(log).contains("WARN").contains("경매방 현황을 JSON으로 바꾸지 못했다");
        assertThat(ended).containsExactly("ended");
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
        subscription.attach(output, output::complete, output::abort);

        // then : 붙자마자 끝낸다, 안 그러면 응답이 만료까지 열린 채 남는다
        assertThat(ended).containsExactly("ended");
        assertThat(output.completedCount()).isOne();
    }

    @Test
    @DisplayName("붙는 도중에 방이 닫혀도 응답을 끝내고 끝남을 알린다")
    void closeDuringAttachStillEndsResponse() throws InterruptedException {
        // given : 끝남 확인 직후 다른 스레드가 방을 닫는다
        FakeOutput output = new FakeOutput();
        AtomicReference<NonBlockingRoomSubscription> self = new AtomicReference<>();
        AtomicReference<Thread> closer = new AtomicReference<>();
        NonBlockingRoomSubscription subscription = new NonBlockingRoomSubscription(AUCTION, VIEWER, DIRECT, JSON, () -> {
            Thread thread = new Thread(() -> self.get().close());
            closer.set(thread);
            thread.start();
            awaitBlockedOrDone(thread);
        });
        self.set(subscription);
        List<String> ended = new ArrayList<>();
        subscription.onEnded(() -> ended.add("ended"));

        // when
        subscription.attach(output, output::complete, output::abort);
        closer.get().join(1_000L);

        // then : 안 끝내면 응답이 만료까지 빈 채 열려 남고 내려갈 때 우아한 종료가 기다린다
        assertThat(output.completedCount()).isOne();
        assertThat(ended).containsExactly("ended");
    }

    // 닫는 스레드가 잠금에서 기다리거나 끝날 때까지, 그 전에 붙기를 이으면 겹침이 안 생긴다
    private static void awaitBlockedOrDone(Thread thread) {
        long deadline = System.nanoTime() + 1_000_000_000L;

        while (thread.isAlive() && thread.getState() != Thread.State.BLOCKED && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
    }

    @Test
    @DisplayName("멈춤 표시가 없던 구독도 내려갈 때 바로 끝난다")
    void closeNowEndsSubscriptionThatWasNotParked() {
        // given : 마지막 쓰기는 자리가 있을 때 끝났고, 그 flush 가 남긴 바이트로 통이 찼다, 아직 다시 묻지 않아 멈춤 표시가 없다
        FakeOutput output = new FakeOutput();
        NonBlockingRoomSubscription subscription = attached(output);
        List<String> ended = new ArrayList<>();
        subscription.onEnded(() -> ended.add("ended"));
        subscription.send(stateAt(100L));
        output.fill();

        // when
        subscription.closeNow();

        // then : 평소 끝내기로 보내면 마지막 쓰기에서 멈춘 채 아무도 끝내지 않는다
        assertThat(output.completedCount()).isOne();
        assertThat(ended).containsExactly("ended");
    }

    @Test
    @DisplayName("일꾼이 차례를 쥔 채 줄에 서 있어도 내려갈 때 바로 끝난다")
    void closeNowEndsSubscriptionWhoseDrainIsQueued() {
        // given : 현황을 맡겨 drain 이 일꾼 줄에 섰다, 그사이 통이 찼다
        ManualExecutor workers = new ManualExecutor();
        FakeOutput output = new FakeOutput();
        NonBlockingRoomSubscription subscription = attached(output, workers);
        workers.runAll();
        List<String> ended = new ArrayList<>();
        subscription.onEnded(() -> ended.add("ended"));
        subscription.send(stateAt(100L));
        output.fill();

        // when : 내려간다, 닫힘 이벤트에 일꾼 풀은 shutdown() 이라 줄에 선 일은 그 뒤에도 돈다
        subscription.closeNow();
        workers.runAll();

        // then : 평소 끝내기로 보내면 줄에 선 drain 이 끝내기 요청까지 집어 든 채 멈춘다
        assertThat(output.completedCount()).isOne();
        assertThat(ended).containsExactly("ended");
    }

    @Test
    @DisplayName("이미 끝난 구독은 내려갈 때 응답을 건드리지 않는다")
    void closeNowLeavesEndedResponseAlone() {
        // given : 쓰기 오류로 이미 끝났다
        FakeOutput output = new FakeOutput();
        NonBlockingRoomSubscription subscription = attached(output);
        List<String> ended = new ArrayList<>();
        subscription.onEnded(() -> ended.add("ended"));
        output.fail(new IOException("끊김"));

        // when
        subscription.closeNow();

        // then : 끝난 응답에 버리기를 보내면 그 자리를 다시 쓴 다른 요청이 끊긴다
        assertThat(output.abortedCount()).isZero();
        assertThat(output.completedCount()).isOne();
        assertThat(ended).containsExactly("ended");
    }

    private static NonBlockingRoomSubscription attached(FakeOutput output) {
        return attached(output, DIRECT);
    }

    private static NonBlockingRoomSubscription attached(FakeOutput output, Executor workers) {
        NonBlockingRoomSubscription subscription = new NonBlockingRoomSubscription(AUCTION, VIEWER, workers, JSON);
        subscription.attach(output, output::complete, output::abort);
        // 컨테이너는 리스너를 건 뒤 한 번 onWritePossible 을 부른다
        output.becomeWritable();

        return subscription;
    }

    private static RoomState stateAt(long currentPrice) {
        LocalDateTime now = LocalDateTime.of(2026, 8, 16, 12, 0);

        return new RoomState(AUCTION, RoomPhase.LIVE, currentPrice, now.plusMinutes(19), now,
                new BidCounts(1, 1), null, List.of());
    }

    // 맡긴 일을 테스트가 부를 때까지 줄에 세워 둔다, 일꾼이 차례를 쥔 채 아직 안 돈 순간을 만든다
    @NullMarked
    private static final class ManualExecutor implements Executor {

        private final Deque<Runnable> queue = new ArrayDeque<>();

        @Override
        public void execute(Runnable command) {
            queue.add(command);
        }

        void runAll() {
            while (!queue.isEmpty()) {
                queue.poll().run();
            }
        }
    }

    // 소켓처럼 굴되 자리가 찼는지를 테스트가 정한다, 자리가 없는데 쓰면 Tomcat 처럼 던진다
    @NullMarked
    private static final class FakeOutput extends ServletOutputStream {

        private final ByteArrayOutputStream written = new ByteArrayOutputStream();
        private boolean ready = true;
        private @Nullable WriteListener listener;
        private int completed;
        private int aborted;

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
                Objects.requireNonNull(listener).onWritePossible();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        void fail(Throwable cause) {
            Objects.requireNonNull(listener).onError(cause);
        }

        void complete() {
            completed++;
        }

        int completedCount() {
            return completed;
        }

        // 컨테이너가 남은 바이트를 버리고 연결을 닫았다
        void abort() {
            aborted++;
        }

        int abortedCount() {
            return aborted;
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
