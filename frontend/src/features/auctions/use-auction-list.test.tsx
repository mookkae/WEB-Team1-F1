import type { ReactNode } from 'react'
import { act, renderHook, waitFor } from '@testing-library/react'
import { MemoryRouter } from 'react-router-dom'
import { describe, expect, it, vi } from 'vitest'

import { fetchAuctionList, subscribeAuctionListStream } from '@/features/auctions/api'
import type { AuctionListStreamHandlers } from '@/features/auctions/api'
import type { AuctionListCard, AuctionListPage } from '@/features/auctions/types'

import { useAuctionList } from './use-auction-list'

const SERVER_NOW = '2026-08-03T12:00:00.000Z'

function card(auctionId: number): AuctionListCard {
  return {
    auctionId,
    phase: 'LIVE',
    thumbnailUrl: null,
    manufacturer: 'HYUNDAI',
    model: `차 ${auctionId}`,
    modelYear: 2022,
    mileage: 30_000,
    keywords: [],
    startPrice: 10_000_000,
    currentPrice: 10_000_000,
    openAt: '2026-08-03T11:30:00.000Z',
    startAt: '2026-08-03T11:50:00.000Z',
    endAt: '2026-08-03T12:30:00.000Z',
    viewerCount: 0,
  }
}

function page(cards: AuctionListCard[], hasNext: boolean): AuctionListPage {
  return {
    content: cards,
    serverTime: SERVER_NOW,
    hasNext,
    nextCursor: hasNext
      ? {
          snapshotAt: SERVER_NOW,
          sortPriority: 0,
          sortAt: SERVER_NOW,
          auctionId: cards[cards.length - 1].auctionId,
        }
      : null,
  }
}

// HTTP 와 SSE 는 프로세스 밖으로 나가는 일이라 목으로 막는다, 검증 대상은 탭을 다시 볼 때 훅이 무엇을 하는지다
vi.mock('@/features/auctions/api', () => ({
  fetchAuctionList: vi.fn(async ({ cursor }: { cursor?: unknown }) =>
    cursor ? page([card(3), card(4)], false) : page([card(1), card(2)], true),
  ),
  subscribeAuctionListStream: vi.fn(() => () => {}),
}))

function switchTab(state: 'hidden' | 'visible') {
  vi.spyOn(document, 'visibilityState', 'get').mockReturnValue(state)
  document.dispatchEvent(new Event('visibilitychange'))
}

// 서버가 보낼 ready·busy 를 테스트가 대신 부르려고 마지막 구독의 처리기를 잡아 둔다
function captureStream() {
  let handlers: AuctionListStreamHandlers | null = null
  vi.mocked(subscribeAuctionListStream).mockImplementation((given) => {
    handlers = given
    return () => {}
  })
  return () => {
    if (!handlers) throw new Error('구독이 열리지 않았다')
    return handlers
  }
}

// 훅이 진입 방식을 주소에서 읽는다, 라우터 없이는 마운트되지 않는다
const wrapper = ({ children }: { children: ReactNode }) => <MemoryRouter>{children}</MemoryRouter>

describe('useAuctionList 의 탭 복귀 갱신', () => {
  it('탭에 다녀와 다시 붙으면 목록을 다시 읽고, 이어 읽은 목록과 스켈레톤 없는 화면을 유지한다', async () => {
    const stream = captureStream()
    const { result } = renderHook(() => useAuctionList({ scope: 'ALL', filter: null }), {
      wrapper,
    })

    await waitFor(() => expect(result.current.cards).toHaveLength(2))
    await act(() => result.current.loadMore())
    expect(result.current.cards).toHaveLength(4)

    act(() => switchTab('hidden'))
    await act(async () => {
      switchTab('visible')
    })
    const fetchedBefore = vi.mocked(fetchAuctionList).mock.calls.length
    act(() => stream().onReady())
    await waitFor(() => expect(vi.mocked(fetchAuctionList).mock.calls.length).toBe(fetchedBefore + 1))

    // 첫 페이지를 다시 읽어도 이어 읽어 둔 뒷 페이지는 남는다
    await waitFor(() => expect(result.current.cards).toHaveLength(4))
    // 목록이 이미 있는 갱신은 스켈레톤을 띄우지 않는다
    expect(result.current.isLoading).toBe(false)
  })
})

// 앞의 테스트와 캐시를 나눠 쓰지 않도록 다른 필터로 연다, 목록 캐시는 모듈에 남는다
describe('useAuctionList 의 되돌아온 진입 갱신', () => {
  it('경매방에 다녀온 사이 밀린 마감 시각을 스켈레톤 없이 맞춘다', async () => {
    const first = renderHook(() => useAuctionList({ scope: 'ALL', filter: 'LIVE' }), { wrapper })
    await waitFor(() => expect(first.result.current.cards).toHaveLength(2))
    expect(first.result.current.cards[0].endAt).toBe('2026-08-03T12:30:00.000Z')

    // 경매방으로 들어가며 목록이 내려간다, 이 사이의 입찰은 구독이 닫혀 있어 닿지 않는다
    first.unmount()

    // 그사이 마감 임박 입찰이 마감을 30초 밀었다
    const extended = { ...card(1), endAt: '2026-08-03T12:30:30.000Z' }
    vi.mocked(fetchAuctionList).mockResolvedValueOnce(page([extended, card(2)], false))

    const stream = captureStream()
    const again = renderHook(() => useAuctionList({ scope: 'ALL', filter: 'LIVE' }), { wrapper })

    // 캐시에서 이어 그리므로 첫 프레임부터 카드가 있고 스켈레톤은 없다
    expect(again.result.current.isLoading).toBe(false)
    expect(again.result.current.cards).toHaveLength(2)

    // 구독이 붙으면 다시 읽어 맞춘다
    act(() => stream().onReady())

    await waitFor(() => expect(again.result.current.cards[0].endAt).toBe(extended.endAt))
  })
})

// 앞의 테스트와 캐시를 나눠 쓰지 않도록 다른 필터로 연다
describe('useAuctionList 서버 자리가 다 찼을 때', () => {
  it('혼잡을 받을 때마다 실시간이 쉰다고 알리고 목록을 다시 읽는다, 자리를 얻으면 알림을 내리고 한 번 더 읽는다', async () => {
    const stream = captureStream()
    const { result } = renderHook(() => useAuctionList({ scope: 'ALL', filter: 'ENDED' }), { wrapper })
    await waitFor(() => expect(result.current.cards).toHaveLength(2))
    const fetched = () => vi.mocked(fetchAuctionList).mock.calls.length
    const before = fetched()

    act(() => stream().onBusy())
    expect(result.current.streamBusy).toBe(true)
    await waitFor(() => expect(fetched()).toBe(before + 1))

    act(() => stream().onBusy())
    await waitFor(() => expect(fetched()).toBe(before + 2))

    act(() => stream().onReady())
    expect(result.current.streamBusy).toBe(false)
    await waitFor(() => expect(fetched()).toBe(before + 3))
  })
})
