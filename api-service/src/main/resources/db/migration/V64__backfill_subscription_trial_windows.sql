-- V64__backfill_subscription_trial_windows.sql
-- Closes the "FREE plan lives forever" hole: every ACTIVE FREE-plan subscription that
-- has never had a lifecycle window assigned (endDate IS NULL) gets one now, 30 days
-- from its startDate (or from right now, if it never even had a startDate -- see
-- AuthService/OAuth2Service.createFreeSubscription, which drifted on this). This
-- applies uniformly regardless of user_profiles.card_setup_required: the legacy
-- grandfathering exemption (V60) is retired as of this migration -- see
-- docs/superpowers/plans/2027-01-01-subscription-lifecycle-hole-fix.md. The
-- SubscriptionExpirationJob (now running at 1am) picks up any of these that land in
-- the past on its very next run and blocks access, exactly like a normal EXPIRED
-- paid plan.
UPDATE user_subscriptions
SET start_date = COALESCE(start_date, created_at, now()),
    end_date = COALESCE(start_date, created_at, now()) + INTERVAL '30 days',
    next_renewal_at = COALESCE(start_date, created_at, now()) + INTERVAL '30 days'
WHERE status = 'ACTIVE'
  AND end_date IS NULL
  AND plan_id IN (SELECT id FROM subscription_plans WHERE name = 'FREE');

-- contentWatchesLimit/contentWatchesUsed are dead: CapabilityServiceImpl.canWatch() is
-- the only consumer and never gated playback (PlaybackServiceImpl doesn't call it) --
-- confirmed via full call-site search, see the Nov 11 card-gate-and-payment-hold spec.
-- Replaced entirely by the 30-day trial window above.
ALTER TABLE subscription_plans DROP COLUMN IF EXISTS content_limit;
ALTER TABLE user_subscriptions DROP COLUMN IF EXISTS content_watches_used;