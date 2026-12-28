import { render, screen } from '@testing-library/react'
import { describe, expect, it } from 'vitest'
import { AdvanceNote } from './AdvanceNote'
import { totalPaidOf } from './advanceHelpers'

describe('AdvanceNote', () => {
  it('says what is carried to next month when the payment is above the month', () => {
    render(<AdvanceNote expectedAmount="70000" paidInput="100000" />)
    expect(screen.getByTestId('advance-carried-forward')).toHaveTextContent('30,000')
  })

  it('shows what came from last month and nothing when the payment fits the month', () => {
    const { rerender } = render(<AdvanceNote expectedAmount="70000" paidInput="70000" broughtForward="20000" />)
    expect(screen.getByTestId('advance-brought-forward')).toHaveTextContent('20,000')
    expect(screen.queryByTestId('advance-carried-forward')).toBeNull()
    rerender(<AdvanceNote expectedAmount="70000" paidInput="50000" />)
    expect(screen.queryByTestId('advance-brought-forward')).toBeNull()
    expect(screen.queryByTestId('advance-carried-forward')).toBeNull()
  })

  it('totals this month and the extra so the grid shows the whole payment', () => {
    expect(totalPaidOf({ paidAmount: '70000.0000', advanceCarriedForward: '30000.00' })).toBe(100000)
    expect(totalPaidOf({ paidAmount: 5000 })).toBe(5000)
  })
})
