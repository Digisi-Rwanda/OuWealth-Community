-- 1. Late-contribution fines are always charged per share (a member holding 2 shares pays twice).
--    Open automatic late fines still untouched (unpaid, nothing paid) in schemes that charged per member are re-priced
--    per share; fines already paid or partly paid stay as they were charged. Fines reach the ledger only when paid.
UPDATE fines f
SET base_amount = base_amount * (SELECT c.share_count FROM contributions c WHERE c.id = f.source_contribution_id),
    total_amount = total_amount * (SELECT c.share_count FROM contributions c WHERE c.id = f.source_contribution_id),
    outstanding_amount = outstanding_amount * (SELECT c.share_count FROM contributions c WHERE c.id = f.source_contribution_id)
WHERE f.fine_type = 'AUTOMATIC'
  AND f.status = 'UNPAID'
  AND f.paid_amount = 0
  AND f.source_contribution_id IS NOT NULL
  AND f.cooperative_id NOT IN (SELECT fs.cooperative_id FROM fine_settings fs WHERE fs.per_share = TRUE)
  AND EXISTS (SELECT 1 FROM contributions c WHERE c.id = f.source_contribution_id AND c.share_count > 1);

UPDATE fine_settings SET per_share = TRUE WHERE per_share = FALSE;
ALTER TABLE fine_settings ALTER COLUMN per_share SET DEFAULT TRUE;

-- 2. A contribution paid above what the month needs: the extra is held for the member as an advance (member credit,
--    never group income) and carried into the following month, which then needs that much less. A receipt of this
--    kind comes from the contribution row that was overpaid instead of from a member payment.
ALTER TABLE member_credit_entries ADD COLUMN source_contribution_id UUID;
ALTER TABLE member_credit_entries ADD CONSTRAINT fk_member_credit_source_contribution
    FOREIGN KEY (source_contribution_id, cooperative_id, member_user_id)
    REFERENCES contributions (id, cooperative_id, member_user_id);
CREATE INDEX idx_member_credit_source_contribution ON member_credit_entries (source_contribution_id);

ALTER TABLE member_credit_entries DROP CONSTRAINT chk_member_credit_shape;
ALTER TABLE member_credit_entries ADD CONSTRAINT chk_member_credit_shape CHECK (
    (entry_type = 'RECEIVED'
        AND applied_contribution_id IS NULL AND applied_loan_repayment_id IS NULL AND reverses_entry_id IS NULL
        AND ((source_payment_id IS NOT NULL AND source_allocation_id IS NOT NULL
              AND source_contribution_id IS NULL AND idempotency_key IS NULL)
             OR (source_contribution_id IS NOT NULL AND purpose = 'ADVANCE_CONTRIBUTION'
              AND source_payment_id IS NULL AND source_allocation_id IS NULL AND idempotency_key IS NOT NULL)))
    OR (entry_type = 'APPLIED'
        AND source_payment_id IS NULL AND source_allocation_id IS NULL AND source_contribution_id IS NULL
        AND reverses_entry_id IS NULL AND idempotency_key IS NOT NULL
        AND ((applied_contribution_id IS NOT NULL AND applied_loan_repayment_id IS NULL)
             OR (applied_contribution_id IS NULL AND applied_loan_repayment_id IS NOT NULL)))
    OR (entry_type = 'RECEIPT_REVERSED'
        AND source_allocation_id IS NULL
        AND applied_contribution_id IS NULL AND applied_loan_repayment_id IS NULL
        AND reverses_entry_id IS NOT NULL
        AND ((source_payment_id IS NOT NULL AND source_contribution_id IS NULL)
             OR (source_payment_id IS NULL AND source_contribution_id IS NOT NULL)))
    -- an advance that paid a later month taken back (the month it came from was corrected): names that month's row
    -- and the APPLIED entry it undoes
    OR (entry_type = 'APPLY_REVERSED'
        AND purpose = 'ADVANCE_CONTRIBUTION'
        AND source_payment_id IS NULL AND source_allocation_id IS NULL AND source_contribution_id IS NULL
        AND applied_contribution_id IS NOT NULL AND applied_loan_repayment_id IS NULL
        AND reverses_entry_id IS NOT NULL)
);

ALTER TABLE member_credit_entries DROP CONSTRAINT chk_member_credit_type;
ALTER TABLE member_credit_entries ADD CONSTRAINT chk_member_credit_type
    CHECK (entry_type IN ('RECEIVED', 'APPLIED', 'RECEIPT_REVERSED', 'APPLY_REVERSED'));
