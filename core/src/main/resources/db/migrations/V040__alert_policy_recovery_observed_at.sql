-- Add dedicated recovery-owned observation watermark to alert_policy_eval_state
-- and backfill legacy consecutive_clear_count streaks to 0 (fail-safe/fail-closed upgrade past NULL watermark, R450-UPGRADE-01).
ALTER TABLE platform.alert_policy_eval_state
    ADD COLUMN IF NOT EXISTS recovery_last_observed_at TIMESTAMPTZ NULL;

UPDATE platform.alert_policy_eval_state
   SET consecutive_clear_count = 0
 WHERE recovery_last_observed_at IS NULL
   AND consecutive_clear_count > 0;
