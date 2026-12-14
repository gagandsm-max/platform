# POC-18 - Status tracker (Lead; 14 Dec 2026 ~14:10 IST) - POC / NOT_CERTIFIED

**Headline (the only number the contract counts): required P0 tests with a valid PASS at VERIFY on one frozen candidate = 0 of 91 = 0%.**
Basis: POC-01 section 2. No POC test ID has run on a lab; the lab does not exist yet. The Lead holds no recorded PASS row for any test ID (the v2.2 workbook with its Result_Log is not in the Project; POC-00 of 11 Dec records that no test had been run). CI unit tests on the baseline (Java 1,558, PostgreSQL 444, UI 440 per the #385 PR body; 1,786 Core unit tests on the F1 branches) are product regression evidence, NOT POC test results.

Progress measures from now on (updated by the Lead after every builder status):
1. Tests PASS at DEV_TEST (builder, own branch) / 91
2. Tests PASS at INTEG_TEST (candidate SHA) / 91
3. Tests PASS at VERIFY (independent) / 91 = the headline

| Area | P0 tests | Owner | DEV_TEST | INTEG_TEST | VERIFY | State |
|---|---|---|---|---|---|---|
| Deploy (DEP) | 3 | Codex | 0 | 0 | 0 | NOT_RUN: lab not built |
| Enrollment (ENR) | 4 | Codex | 0 | 0 | 0 | NOT_RUN |
| Security (SEC) | 6 | Codex | 0 | 0 | 0 | NOT_RUN |
| Provisioning (PRV) | 5 | Codex | 0 | 0 | 0 | NOT_RUN |
| Discovery (DSC) | 5 | Codex | 0 | 0 | 0 | NOT_RUN |
| SNMP (SNM) | 14 | Codex | 0 | 0 | 0 | NOT_RUN |
| Availability (AVL) | 27 | Antigravity | 0 | 0 | 0 | NOT_RUN; DOWN-qualification defect and #218 to verify first |
| Alerts (ALT) | 6 | Antigravity | 0 | 0 | 0 | NOT_RUN |
| UI | 8 | Antigravity | 0 | 0 | 0 | NOT_RUN |
| Recovery (REC) | 6 | Antigravity | 0 | 0 | 0 | NOT_RUN |
| Stability / soak (SOK) | 2 | both | 0 | 0 | 0 | NOT_RUN; soak by 27 Dec |
| OSS and guards | 5 | both | 0 | 0 | 0 | NOT_RUN |
| **Total P0** | **91** | | **0** | **0** | **0** | |
(6 P1 tests are out of the acceptance count.)

Dates: 19 Dec checkpoint (Founder decides scope), 26 Dec freeze, 27 Dec soak start, 31 Dec Founder decision.
Critical path: (1) Founder names the lab host and gives the Stage B decision; (2) builders bring the lab up; (3) run the 91; (4) fix what fails.
Parked (not needed by any POC test unless a test shows otherwise): the alert-recovery hardening stack #436 to #445 (F1).
Builders from 14 Dec 13:42 IST: Codex and Antigravity. ChatGPT and Duet stood down.
