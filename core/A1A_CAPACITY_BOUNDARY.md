# WO-A1a capacity boundary (POC / NOT_CERTIFIED)

Source dependency and review base: #480 de25af591b50813aff31f8fd2465034cf59d570c.
Authority: Lead20 and BuilderA dispatch15Dec17:24. Lead23 adds AdmissionScope(tenant,entity,sensor,profileId,profileVersion,profileDigest,planSha256) at the pre-reservation current-binding call. The measured adapter delegates using tenant/Sensor and ignores the extra fields; A1b must actually enforce them. The caller reuses immutable profile content for the existing plan hash, with no new database lookup. No formula/calibration values,
engineering adapter, context loader, new persistence or runtime admission is added.

Common callers receive WorkloadCapacityAuthority and an immutable explicit-origin
WorkloadCapacitySnapshot: model/artifact/approval/control pins, checked plan demand,
execution capacity and authority deadline. No Qualified/Calibration is returned by
that public interface. The measured adapter binds the original strict-service
Qualified object privately to its own instance and delegates its existing checks;
foreign/provisional snapshots fail. No synthetic row or replacement Qualified object
is constructed. QualifiedWorkloadModelService loses only the obsolete implements
clause; its strict import/SQL/validation/math method bodies remain unchanged. All
V036 and other migrations are byte-identical.

Only the release source root registers the measured authority bean. Its implementation
is common, strict-only and has no startup/engineering trust selection; engineering
has NO authority bean/adapter yet and retains the unconditional startup denial.
Legacy manually constructed Java services still wrap the strict measured adapter;
production Spring constructors require the explicit authority. Legacy scheduler Java
callers delegate through an identical-field boundary record; HTTP JSON remains the
same shape. QualifiedWorkloadConfiguration remains unchanged and imports genuine
measured artifacts only. A1b must independently resolve context/current-revision and
admission/claim/renew expiry clamps; this snapshot is not a permanent capability.

TEST_CHANGE (fixture wiring only): ProvisioningResourceBudgetIntegrationTest wraps
its existing strict service mock in the measured adapter when reflectively installing
it; ProvisioningResourceObservationControllerTest imports the new scheduler record.
No prior assertions, expected outcomes, synthetic/ordinary fixture flags, tags or
skip controls change. New tests cover parent structural failures and strict delegation,
original object preservation, every snapshot field/plan, immutable lists, foreign
adapter/provisional-origin rejection, synthetic refusal and unchanged domain failures.

No schema/OSS/transport/protocol alteration; no new dependency. Roll back by restoring
the prior source, not data migration. Release JAR intentionally changes due to boundary
classes/wiring/callers; artifact hashes/delta inventory and full release/PG CI must be
reviewed independently by Cursor/Antigravity at the exact new head. No writer self-
verification, frozen candidate credit, merge or production acceptance follows.
