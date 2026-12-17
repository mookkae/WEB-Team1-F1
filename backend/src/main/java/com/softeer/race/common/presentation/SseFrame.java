package com.softeer.race.common.presentation;

import java.nio.charset.StandardCharsets;
import java.util.Objects;

// 소켓에 한 번에 쓰는 SSE 한 덩어리, 모양 규칙은 여기에만 둔다
public record SseFrame(String text) {

    public SseFrame {
        Objects.requireNonNull(text);

        if (!text.endsWith("\n\n")) {
            throw new IllegalArgumentException("SSE 프레임은 빈 줄로 끝나야 한다");
        }
    }

    public static SseFrame data(String json) {
        return new SseFrame(dataLine(json));
    }

    public static SseFrame named(String event, String json) {
        return new SseFrame("event:" + event + "\n" + dataLine(json));
    }

    public static SseFrame comment(String text) {
        return new SseFrame(":" + text + "\n\n");
    }

    public static SseFrame busy(long retryMillis) {
        return named(StreamAdmission.BUSY_EVENT, "{\"retryMillis\":" + retryMillis + "}").withRetry(retryMillis);
    }

    public SseFrame withRetry(long retryMillis) {
        return new SseFrame("retry:" + retryMillis + "\n" + text);
    }

    public byte[] bytes() {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static String dataLine(String json) {
        if (json.indexOf('\n') >= 0) {
            throw new IllegalArgumentException("data 한 줄에 줄바꿈을 실을 수 없다");
        }

        return "data:" + json + "\n\n";
    }
}
