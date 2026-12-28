export const advanceNumber = (value: string | number | null | undefined) => {
  const n = Number(String(value ?? '0').replace(/[,\s]/g, ''))
  return Number.isFinite(n) ? n : 0
}

/** Total the grid shows as paid for a row: this month's part plus any extra carried to the following month. */
export function totalPaidOf(line: { paidAmount?: string | number | null; advanceCarriedForward?: string | number | null }) {
  return advanceNumber(line.paidAmount) + advanceNumber(line.advanceCarriedForward)
}
