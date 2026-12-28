import { Typography } from '@mui/material'
import { useTranslation } from 'react-i18next'
import { formatMoney } from '@/shared/utils/formatMoney'
import { advanceNumber as toNumber } from './advanceHelpers'

/**
 * Under a row's paid amount: what will be (or was) carried into the following month when the member paid more than
 * the month needs, and what of this month was already paid from an earlier month's advance.
 */
export function AdvanceNote({
  expectedAmount,
  paidInput,
  broughtForward,
}: {
  expectedAmount: string | number
  paidInput: string
  broughtForward?: string | number | null
}) {
  const { t } = useTranslation()
  const extra = toNumber(paidInput) - toNumber(expectedAmount)
  const brought = toNumber(broughtForward)
  if (extra <= 0 && brought <= 0) return null
  return (
    <>
      {brought > 0 ? (
        <Typography variant="caption" component="div" color="text.secondary" data-testid="advance-brought-forward">
          {t('contributions.advance.broughtForward', { amount: formatMoney(brought) })}
        </Typography>
      ) : null}
      {extra > 0 ? (
        <Typography variant="caption" component="div" color="info.main" data-testid="advance-carried-forward">
          {t('contributions.advance.carriedForward', { amount: formatMoney(extra) })}
        </Typography>
      ) : null}
    </>
  )
}
