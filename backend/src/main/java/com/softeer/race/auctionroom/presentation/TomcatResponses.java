package com.softeer.race.auctionroom.presentation;

import jakarta.servlet.AsyncContext;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.ServletResponseWrapper;
import lombok.extern.slf4j.Slf4j;
import org.apache.catalina.connector.Response;
import org.apache.catalina.connector.ResponseFacade;
import org.apache.coyote.ActionCode;

import java.lang.reflect.Field;

// Servlet 표준에는 남은 바이트를 버리고 끊는 길이 없어 Tomcat 내부에 닿는다, 그 접근을 이 파일에만 둔다
// 겉포장이 안쪽 응답을 공개하지 않아 필드를 연다, 이름이 바뀌면 RoomStreamShutdownIntegrationTest 가 잡는다
@Slf4j
final class TomcatResponses {

    private static final Field FACADE_RESPONSE = facadeResponse();

    private TomcatResponses() {
    }

    /**
     * 남은 바이트를 버리고 연결을 닫게 한다, 뒤이은 끝내기가 flush 를 건너뛴다
     */
    // 던지지 않는다, 하나가 던지면 뒤 구독들이 안 끝난다
    static void closeNow(AsyncContext async) {
        try {
            Response response = connectorResponse(async.getResponse());

            if (response != null) {
                response.getCoyoteResponse().action(ActionCode.CLOSE_NOW, null);
            }
        } catch (RuntimeException | IllegalAccessException e) {
            // 회수된 응답이면 getResponse 가 던진다
            log.debug("경매방 연결의 남은 바이트를 버리지 못했다", e);
        }
    }

    // 회수된 겉포장은 안쪽을 비운다, 그때는 널이다
    private static Response connectorResponse(ServletResponse servletResponse) throws IllegalAccessException {
        ServletResponse unwrapped = servletResponse;

        while (unwrapped instanceof ServletResponseWrapper wrapper) {
            unwrapped = wrapper.getResponse();
        }

        if (FACADE_RESPONSE == null || !(unwrapped instanceof ResponseFacade facade)) {
            return null;
        }

        return (Response) FACADE_RESPONSE.get(facade);
    }

    private static Field facadeResponse() {
        try {
            Field field = ResponseFacade.class.getDeclaredField("response");
            field.setAccessible(true);

            return field;
        } catch (NoSuchFieldException | RuntimeException e) {
            // 내려갈 때 늦어질 뿐이라 앱은 뜨게 둔다
            log.warn("Tomcat 응답 겉포장에서 안쪽 응답을 찾지 못했다, 앱이 내려갈 때 남은 바이트를 버리지 못한다", e);

            return null;
        }
    }
}
