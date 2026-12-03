import type { RoomPhase } from '@/features/auction-room/types'

// 서버 RoomPhase 선언 순서와 같다
const PHASE_ORDER: readonly RoomPhase[] = ['NOT_OPEN', 'WAITING', 'LIVE', 'RESULT', 'CLOSED']

interface PricedPhase {
  currentPrice: number
  phase: RoomPhase
}

/**
 * 받은 값이 지금 화면보다 낡았는지, 서버 RoomState.isStalerThan 과 같은 규칙
 * 가격은 오르기만 하고 단계는 앞으로만 가서, 가격이 낮거나 같은 가격에서 단계가 앞이면 낡았다
 */
// HTTP 와 스트림은 다른 길이라 도착 순서가 뒤집힐 수 있다
export function isStalerThan(arrived: PricedPhase, shown: PricedPhase): boolean {
  if (arrived.currentPrice !== shown.currentPrice) {
    return arrived.currentPrice < shown.currentPrice
  }

  return PHASE_ORDER.indexOf(arrived.phase) < PHASE_ORDER.indexOf(shown.phase)
}
