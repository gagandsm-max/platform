# Identity-profile readiness successor — Stage A

Depends on #467 at7d634bbba28dd4ab49703b0763f32e818bef1e11, whose
Antigravity APPROVE7703501501 covered the disabled first-session launcher,
dev-profile readiness, source/lease custody and contained TLS callback. This
successor changes only fixed Compose profile selection in lifecycle and metadata
observation. Both use dev plus identity when the prepared config contains any
of the existing Keycloak/identity-seed services. Dev-only configs remain dev;
arbitrary ha/scale/security profiles are never selected by service input.

The current identity renderer assigns these services to dev, so this is an
explicit profile-consistency correction, not evidence that its current output
omitted those containers. Identity-labelled configs are now supported without
depending on that rewriting. Observation still requires every configured
healthchecked service and completed-zero identity-seed; the minimum service,
timeout, guard, source binding and cleanup contracts are unchanged.

Live remains hard OFF. This creates no new session/launcher and performs no
actual Compose operation in tests. Three new mocked profile controls accompany
the inherited124 controls. A clean-source manifest/PLAN_ONLY check must bind
the successor bytes before handoff. Identity login, readiness on actual Docker,
API/mTLS collection and all parent test outcomes remain NOT_RUN. Antigravity
must independently review this exact head before collectors rely on it.
