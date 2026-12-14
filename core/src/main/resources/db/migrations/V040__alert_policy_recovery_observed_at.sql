-- Add dedicated recovery-owned observation watermark to alert_policy_eval_state
-- so independent firing/counter state and recovery proof timestamps remain decoupled (R450-02a-R3/R450-02c-R3).
ALTER TABLE platform.alert_policy_eval_state
    ADD COLUMN IF NOT EXISTS recovery_last_observed_at TIMESTAMPTZ NULL;
