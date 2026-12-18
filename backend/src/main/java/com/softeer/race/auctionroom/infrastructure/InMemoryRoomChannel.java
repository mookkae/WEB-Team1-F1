package com.softeer.race.auctionroom.infrastructure;

import com.softeer.race.auctionroom.application.RoomChannel;
import com.softeer.race.auctionroom.application.RoomMessage;
import com.softeer.race.auctionroom.application.RoomSubscription;
import com.softeer.race.auctionroom.application.ViewerCount;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

@Component
public class InMemoryRoomChannel implements RoomChannel {

    // 등록·해제·전송이 서로 다른 스레드
    private final Map<Long, Set<RoomSubscription>> subscriptionsByRoom = new ConcurrentHashMap<>();

    // 전체 하나로 충분, 방 안에서도 단조 증가
    private final AtomicLong sequence = new AtomicLong();

    // 방송이 구독을 걷어낸 방, 줄어든 수는 청소가 보냄
    private final Set<Long> discardedByBroadcast = ConcurrentHashMap.newKeySet();

    // 방 닫기 뒤 아직 안 끝난 구독, 내려갈 때 함께 끝냄
    private final Set<RoomSubscription> closingSubscriptions = ConcurrentHashMap.newKeySet();

    @Override
    public void subscribe(long auctionId, RoomSubscription subscription) {
        // 얻기와 더하기를 한 번에, 나누면 지워진 집합에 더함
        subscriptionsByRoom.compute(auctionId, (id, subscriptions) -> {
            Set<RoomSubscription> room = subscriptions != null ? subscriptions : ConcurrentHashMap.newKeySet();
            room.add(subscription);

            return room;
        });
    }

    @Override
    public boolean unsubscribe(long auctionId, RoomSubscription subscription) {
        // 답은 명부 기준, 닫는 중까지 세면 사람 수 방송 중복
        closingSubscriptions.remove(subscription);

        return remove(auctionId, Set.of(subscription));
    }

    @Override
    public int viewerCount(long auctionId) {
        Set<RoomSubscription> subscriptions = subscriptionsByRoom.get(auctionId);

        return subscriptions == null ? 0 : viewerCount(subscriptions);
    }

    // compute로 같은 방 읽기를 직렬화, 수와 번호 어긋남 방지
    @Override
    public ViewerCount readViewerCount(long auctionId) {
        AtomicReference<ViewerCount> read = new AtomicReference<>();

        subscriptionsByRoom.computeIfPresent(auctionId, (id, subscriptions) -> {
            read.set(new ViewerCount(auctionId, viewerCount(subscriptions), sequence.incrementAndGet()));
            return subscriptions;
        });

        // 빠진 방은 보낼 곳이 없어 번호 안 씀
        return read.get() != null ? read.get() : new ViewerCount(auctionId, 0, 0);
    }

    @Override
    public Map<Long, Integer> viewerCountByRoom() {
        Map<Long, Integer> counts = new HashMap<>();

        subscriptionsByRoom.forEach((auctionId, subscriptions) -> counts.put(auctionId, viewerCount(subscriptions)));

        return counts;
    }

    // 사람 수는 구독에서 셈, 따로 명부 없음
    private static int viewerCount(Set<RoomSubscription> subscriptions) {
        Set<Long> viewers = new HashSet<>();

        for (RoomSubscription subscription : subscriptions) {
            viewers.add(subscription.viewerId());
        }

        return viewers.size();
    }

    @Override
    public void broadcast(long auctionId, RoomMessage message) {
        Set<RoomSubscription> subscriptions = subscriptionsByRoom.get(auctionId);

        if (subscriptions == null) {
            return;
        }

        // 순회 중 수정 금지, 닫힌 구독은 끝나고 걷어냄
        Set<RoomSubscription> closed = new HashSet<>();

        for (RoomSubscription subscription : subscriptions) {
            subscription.send(message);

            if (!subscription.isOpen()) {
                closed.add(subscription);
            }
        }

        // 걷어내기는 재전송 안 함(재귀 방지)
        // 걷어낸 방은 청소가 줄어든 수를 보냄
        if (!closed.isEmpty()) {
            discard(auctionId, closed);
            discardedByBroadcast.add(auctionId);
        }
    }

    // 쓰기 전엔 끊김을 모름, 조용한 방은 찔러서 드러냄
    @Override
    public Set<Long> sweepClosed() {
        Set<Long> sweptRooms = new HashSet<>();

        // 꺼내며 지움, 그사이 걷어낸 방 유실 방지
        for (Long auctionId : discardedByBroadcast) {
            if (discardedByBroadcast.remove(auctionId)) {
                sweptRooms.add(auctionId);
            }
        }

        subscriptionsByRoom.forEach((auctionId, subscriptions) -> {
            Set<RoomSubscription> closed = new HashSet<>();

            for (RoomSubscription subscription : subscriptions) {
                subscription.ping();

                if (!subscription.isOpen()) {
                    closed.add(subscription);
                }
            }

            if (!closed.isEmpty()) {
                discard(auctionId, closed);
                sweptRooms.add(auctionId);
            }
        });

        return sweptRooms;
    }

    // 호출자가 도는 사이 맵이 바뀜, 사본을 줌
    @Override
    public Set<Long> subscribedRooms() {
        return Set.copyOf(subscriptionsByRoom.keySet());
    }

    // 밖에서 돌면 새로 생긴 방을 놓침
    @Override
    public void closeAll() {
        subscribedRooms().forEach(auctionId -> endRoom(auctionId, RoomSubscription::closeNow));
        closingSubscriptions.forEach(RoomSubscription::closeNow);
    }

    @Override
    public void closeRoom(long auctionId) {
        endRoom(auctionId, this::closeAndRemember);
    }

    // 먼저 기억, 해제가 먼저 와도 빠지게
    private void closeAndRemember(RoomSubscription subscription) {
        closingSubscriptions.add(subscription);
        subscription.close();
    }

    // 명부 먼저 비움, 해제 콜백이 갱신을 돌리지 않게
    private void endRoom(long auctionId, Consumer<RoomSubscription> end) {
        Set<RoomSubscription> subscriptions = subscriptionsByRoom.remove(auctionId);

        if (subscriptions == null) {
            return;
        }

        subscriptions.forEach(end);
    }

    // 명부에서만 빼면 응답이 만료까지 삶
    private void discard(long auctionId, Set<RoomSubscription> closed) {
        remove(auctionId, closed);
        closed.forEach(RoomSubscription::close);
    }

    // 빠짐과 들어옴이 겹쳐도 새 구독 유실 없게 한 번에
    // 실제로 뺐을 때만 참
    private boolean remove(long auctionId, Set<RoomSubscription> targets) {
        if (targets.isEmpty()) {
            return false;
        }

        // 판정은 잠금 안에서, 뺀 것과 답이 어긋나지 않게
        AtomicBoolean removed = new AtomicBoolean();

        subscriptionsByRoom.computeIfPresent(auctionId, (id, subscriptions) -> {
            removed.set(subscriptions.removeAll(targets));

            if (subscriptions.isEmpty()) {
                return null;
            }

            return subscriptions;
        });

        return removed.get();
    }
}
