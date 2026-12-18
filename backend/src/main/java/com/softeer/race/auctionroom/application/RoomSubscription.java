package com.softeer.race.auctionroom.application;

/**
 * 경매방 현황을 받아가는 열린 구독
 */
public interface RoomSubscription {

    /**
     * 한 건 맡김, 안 기다리고 낡은 것·밀린 것은 버림
     */
    // 기다리면 느린 한 사람이 전원과 입찰 응답을 세움
    // 현황이 전부를 실어 종류마다 최신 한 건이면 충분
    void send(RoomMessage message);

    /**
     * 살아 있는지만 찔러 봄, 맡기고 바로 돌아옴
     */
    void ping();

    /**
     * 서버가 끝냄, 맡긴 것을 다 내보낸 뒤 끝나고 호출은 안 기다림
     */
    // 먼저 끝내면 결과 화면 근거인 마감 현황이 사라짐
    // 던지지 않음, 채널이 방을 통째로 끊게
    void close();

    /**
     * 살아 있는지, 끝내기를 맡긴 순간부터 거짓
     */
    boolean isOpen();

    /**
     * 연 사람, 창을 한 사람으로 묶는 데만 씀
     */
    // 방송에 싣지 않음(RoomStreamIntegrationTest 누출 단정이 지킴)
    long viewerId();
}
