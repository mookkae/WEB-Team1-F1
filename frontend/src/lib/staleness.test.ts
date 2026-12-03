import { describe, expect, it } from 'vitest'

import { isStalerThan } from './staleness'

describe('isStalerThan', () => {
  it('가격이 더 낮으면 낡았다', () => {
    expect(isStalerThan({ currentPrice: 10_000_000, phase: 'LIVE' }, { currentPrice: 10_050_000, phase: 'LIVE' })).toBe(true)
  })

  it('가격이 더 높으면 단계와 상관없이 새것이다', () => {
    expect(isStalerThan({ currentPrice: 10_100_000, phase: 'LIVE' }, { currentPrice: 10_050_000, phase: 'RESULT' })).toBe(false)
  })

  // 마감 직전 입찰의 값이 결과 현황 뒤에 오면 가격이 같아 값으로는 못 가린다
  it('같은 가격에서 단계가 앞이면 낡았다', () => {
    expect(isStalerThan({ currentPrice: 10_050_000, phase: 'LIVE' }, { currentPrice: 10_050_000, phase: 'RESULT' })).toBe(true)
  })

  it('같은 가격 같은 단계는 낡지 않았다', () => {
    expect(isStalerThan({ currentPrice: 10_050_000, phase: 'LIVE' }, { currentPrice: 10_050_000, phase: 'LIVE' })).toBe(false)
  })
})
