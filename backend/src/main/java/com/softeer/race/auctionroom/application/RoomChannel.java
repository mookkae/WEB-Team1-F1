package com.softeer.race.auctionroom.application;

import java.util.Map;
import java.util.Set;

/**
 * 경매방별로 열려 있는 구독을 모아 두고 현황을 흘려보내는 채널
 */
public interface RoomChannel {

    /**
     * 방에 등록, 같은 구독은 두 번 해도 하나
     */
    void subscribe(long auctionId, RoomSubscription subscription);

    /**
     * 방에서 뺌, 실제로 뺀 호출만 참
     */
    // 걷어내기가 먼저 뺄 수 있어 답으로 갱신 중복을 막음
    boolean unsubscribe(long auctionId, RoomSubscription subscription);

    /**
     * 방의 사람 수, 창 여럿은 한 사람
     */
    int viewerCount(long auctionId);

    /**
     * 사람 수를 순번과 한 번에 읽음
     */
    // 나누면 순서가 뒤집혀 낡은 수가 화면에 남음
    ViewerCount readViewerCount(long auctionId);

    /**
     * 방마다 사람 수, 빈 방은 빠짐
     */
    // 목록이 subscribedRooms로 세면 정리용 순회를 밖에서 쓰게 됨
    Map<Long, Integer> viewerCountByRoom();

    /**
     * 방 전원에 한 건, 닫힌 구독은 순회 뒤 걷어냄
     */
    void broadcast(long auctionId, RoomMessage message);

    /**
     * 닫힌 구독을 걷어내고 사람 수가 준 방을 돌려줌(방송이 걷어낸 방 포함)
     */
    Set<Long> sweepClosed();

    /**
     * 구독이 있는 방, 안 걷힌 죽은 구독도 남김
     */
    Set<Long> subscribedRooms();

    /**
     * 방 전원을 서버가 끝냄, 명부를 먼저 비워 갱신이 안 돎
     */
    // 돌아와도 연결은 맡긴 것을 내보낸 뒤에 끝남
    void closeRoom(long auctionId);
}
