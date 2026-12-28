-- A fine payment above what the fine still owes: the fine takes what it needs and the extra is held for the member as an
-- advance (member credit, never group income), carried into their next contribution months. Such a receipt comes from
-- the fine payment instead of a member payment or a contribution row.
ALTER TABLE member_credit_entries ADD COLUMN source_fine_payment_id UUID;
ALTER TABLE member_credit_entries ADD CONSTRAINT fk_member_credit_source_fine_payment
    FOREIGN KEY (source_fine_payment_id) REFERENCES fine_payments (id);
CREATE INDEX idx_member_credit_source_fine_payment ON member_credit_entries (source_fine_payment_id);

ALTER TABLE member_credit_entries DROP CONSTRAINT chk_member_credit_shape;
ALTER TABLE member_credit_entries ADD CONSTRAINT chk_member_credit_shape CHECK (
    (entry_type = 'RECEIVED'
        AND applied_contribution_id IS NULL AND applied_loan_repayment_id IS NULL AND reverses_entry_id IS NULL
        AND ((source_payment_id IS NOT NULL AND source_allocation_id IS NOT NULL
              AND source_contribution_id IS NULL AND source_fine_payment_id IS NULL AND idempotency_key IS NULL)
             OR (source_contribution_id IS NOT NULL AND source_fine_payment_id IS NULL AND purpose = 'ADVANCE_CONTRIBUTION'
              AND source_payment_id IS NULL AND source_allocation_id IS NULL AND idempotency_key IS NOT NULL)
             OR (source_fine_payment_id IS NOT NULL AND source_contribution_id IS NULL AND purpose = 'ADVANCE_CONTRIBUTION'
              AND source_payment_id IS NULL AND source_allocation_id IS NULL AND idempotency_key IS NOT NULL)))
    OR (entry_type = 'APPLIED'
        AND source_payment_id IS NULL AND source_allocation_id IS NULL AND source_contribution_id IS NULL
        AND source_fine_payment_id IS NULL
        AND reverses_entry_id IS NULL AND idempotency_key IS NOT NULL
        AND ((applied_contribution_id IS NOT NULL AND applied_loan_repayment_id IS NULL)
             OR (applied_contribution_id IS NULL AND applied_loan_repayment_id IS NOT NULL)))
    OR (entry_type = 'RECEIPT_REVERSED'
        AND source_allocation_id IS NULL AND source_fine_payment_id IS NULL
        AND applied_contribution_id IS NULL AND applied_loan_repayment_id IS NULL
        AND reverses_entry_id IS NOT NULL
        AND ((source_payment_id IS NOT NULL AND source_contribution_id IS NULL)
             OR (source_payment_id IS NULL AND source_contribution_id IS NOT NULL)))
    OR (entry_type = 'APPLY_REVERSED'
        AND purpose = 'ADVANCE_CONTRIBUTION'
        AND source_payment_id IS NULL AND source_allocation_id IS NULL AND source_contribution_id IS NULL
        AND source_fine_payment_id IS NULL
        AND applied_contribution_id IS NOT NULL AND applied_loan_repayment_id IS NULL
        AND reverses_entry_id IS NOT NULL)
);
