# WO-L3 Route-Independent Harness & Governed Installer Interface (Spec v2, POC / NOT_CERTIFIED)

Stage A only. Live OFF (`LIVE_ENABLED = False`). Parent workbook outcomes remain `NOT_RUN`.

## Scope & Spec v2 Bindings (`LEAD NOTE 14` §4)
- **L3-1 (Digest-bound, not GitHub-authenticated):** All tools and the Lead post under one GitHub account (`gagandsm-max`), so a GitHub comment ID or author name proves nothing. `ApprovalContext` integrity relies strictly on `source_manifest_sha256` matching the manifest digest quoted by the Founder in chat and repeated by the Lead in `STAGE B GO`, plus canonical `approval_digest_sha256`. `recorded_by` is purely informational.
- **L3-2 (`proof_key_sha256` at `a86e6693`):** Only `core/src/main/resources/db/migrations/V035__licence_admission.sql:2,4`, `EffectiveGrantVerifier.java:24,55,58`, and `EntitlementAdmissionService.java:116,228` define/read `licence_deployment.proof_key_sha256`. Zero non-test writer or generator exists in `a86e6693` (only tests insert `"a".repeat(64)`). Never fabricate or zero `proof_key_sha256` or `spki_sha256`.
- **L3-3 (Bounded <=14-day window):** Maximum 14 days from `issued_utc`; the Lead sets `issued_utc` at Stage B so the context spans freeze, `VERIFY`, and `DEMO` through `31 Dec` (no 15-day grace on lab context expiry).
- **Route-independent harness (`tests/poc_lab_b/wo_l3_evidence.py`, `tests/poc_lab_b/test_wo_l3_evidence.py`):**
  - `EvidenceBundleIndex` registering manifests, PNG screenshots, PDF/CSV exports, and audit JSONs by exact relative filename + byte size + SHA-256 digest (`ENGINEERING_TRUST`, `PROVISIONAL_CALIBRATION`, `AL-LIC-01`, `AL-CAL-01`).
  - Exact Core profile set (`{"dev", "identity", "poc-engineering"}`), `CatalogueBinding`, `ClockEvidence`, `ResourceSnapshot` (`<80%` storage protection), `AuthenticSensorBinding` (`allow_all_tenant_entities=False`), and bounded deadline computation preserving replay/ACK/history on denial.
- Zero writes to `core/`, `pom.xml`, or `Dockerfile` (reserved for post-C1 dispatch per `LEAD NOTE 13`/`14`).
- Zero signers, keys, grants, trust rows, or product edits.
