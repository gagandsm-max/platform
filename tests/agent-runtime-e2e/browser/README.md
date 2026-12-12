# Agent E2E browser dependency declaration

Pinned Playwright **1.55.0**, matching the already-approved runtime image
`mcr.microsoft.com/playwright:v1.55.0-jammy`.

Resolution order (fail closed; never host laptop evidence paths):

1. `PLATFORM_E2E_PLAYWRIGHT_NODE_MODULES` if it contains `playwright@1.55.0`
2. `tests/agent-runtime-e2e/browser/node_modules` if provisioned to the same pin
3. Runtime provisioning into the evidence dir via the approved Playwright image using this `package.json` and `package-lock.json` (`npm ci` when lock present)

## AUD-CUR-019 reproducibility

- `package-lock.json` pins the transitive tree for `playwright@1.55.0`.
- Browser image admission uses the verified RepoDigest for
  `mcr.microsoft.com/playwright:v1.55.0-jammy@sha256:55db7b712a981e9cc1ec757a4511cd01c5ed4e20bd7c84b2dee4e1d320102b9d`.
- Do not invent alternate Playwright versions in this lane.
