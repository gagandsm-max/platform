# Sensor enrollment contract, first slice

POC / NOT_CERTIFIED. This document freezes the first-slice HTTPS contract. The Core route and certificate signer are implemented on the stacked enrollment branch. Sensor startup enrollment and install issuance are not implemented. `SPECIFIED != IMPLEMENTED != CERTIFIED`.

Lead decision on issue #391 comment `8278258273`, approving proposal `8278134302`:

- Path is `POST /api/v1/sensor/enrollment`. Existing Sensor routes already use `/api/v1/sensor/`, so the approved path was not renamed.
- The first slice has no Sensor pool. A non-empty `poolId` is refused. It is not ignored.
- Each Sensor receives one distinct single-use enrollment authority. Core stores only the digest. Maximum lifetime remains 24 hours.

## Authority

Platform_17 section 9 requires a short-lived single-use enrollment authority and a Sensor-local key with a certificate request. Core never receives the Sensor private key. The Core route `POST /api/v1/sensor/enrollment` and the deployment CA signer implement this first slice. Production Sensor startup enrollment, install issuance, and poll-assignment delivery remain unimplemented. The result is POC / NOT_CERTIFIED.

Machine schemas:

- `schemas/edge/sensor-enrollment-request.schema.json`
- `schemas/edge/sensor-enrollment-response.schema.json`
- Errors use `schemas/edge/standard-error.schema.json`

## Request

`POST /api/v1/sensor/enrollment`

HTTPS only, directly to Core's HTTPS listener (`https://<core>:8443/api/v1/sensor/enrollment`), never via the browser UI reverse proxy. The browser UI reverse proxy (`ui/nginx.conf`, `deploy/docker/nginx/nginx.conf`) refuses `/api/v1/sensor/` with HTTP `404` so browser-reachable traffic cannot share or exhaust one proxy IP rate bucket and Core does not trust `X-Forwarded-For` / `X-Real-IP` (`server.forward-headers-strategy: none`). The Sensor verifies the Core certificate and hostname against the install CA. The route is not authenticated by client certificate, because the Sensor has none yet. The single-use token is the bootstrap proof. After enrollment, control and telemetry stay on mTLS.

JSON body, additional properties rejected:

| Field | Rule |
|---|---|
| `token` | Required. 1 to 512 characters. Single-use. Not logged. |
| `role` | Required. `NETWORK` or `INFRASTRUCTURE`. Must match the stored authority. |
| `siteId` | Optional UUID. When the authority names a site, the value must match. |
| `poolId` | Absent or empty is accepted. Any non-empty value is refused. |
| `csrPem` | Required PEM certificate request, at most 8192 characters. Must not contain a private key. |

Tenant and deployment come from the consumed authority. The request does not carry a tenant id. Core assigns the Sensor id.

The request body is bounded at 16384 bytes. The route is rate-limited. The default implementation bound is 30 requests per minute per remote address. That number is not a capacity certification. Error bodies use the edge standard error shape: string `status` `ERROR`, plus `code` and `message`.

## Success response

HTTP 200. JSON body, additional properties rejected:

| Field | Rule |
|---|---|
| `sensorId` | Assigned Sensor id, 1 to 255 characters. |
| `certificatePem` | Issued certificate PEM, at most 16384 characters. |
| `caBundlePem` | CA bundle PEM, at most 65536 characters. |

The response must not contain `privateKeyPem` or any private-key PEM. The certificate is bound to the returned Sensor id. A second enrollment of the same Sensor id fails closed.

## Errors

Error bodies stay `{status, code, message}` and stay information-poor. They do not say whether a token existed, and they do not echo the token or a private key.

| HTTP | Code | When |
|---|---|---|
| 400 | `ERR_SENSOR_ENROLLMENT_REQUEST_INVALID` | Malformed body, unknown field, missing certificate request, private key in the request, or certificate-request proof failure |
| 400 | `ERR_SENSOR_ENROLLMENT_POOL_REFUSED` | Non-empty `poolId` |
| 401 | `ERR_SENSOR_ENROLLMENT_REJECTED` | Missing, reused, expired, revoked, or scope-mismatched authority, including role or site mismatch |
| 409 | `ERR_SENSOR_ALREADY_EXISTS` | Assigned Sensor id is already enrolled |
| 413 | `ERR_SENSOR_ENROLLMENT_REQUEST_TOO_LARGE` | Body above the request bound |
| 429 | `ERR_SENSOR_ENROLLMENT_RATE_LIMITED` | Enrollment rate bound exceeded |

Authority failures collapse to `ERR_SENSOR_ENROLLMENT_REJECTED`.

## First-slice implementation bounds

- The certificate request must be an ECDSA P-256 PKCS#10 request with an empty subject and a valid proof of possession. The request subject is not copied.
- Core assigns the Sensor id and places that id in the issued certificate subject. Sensor authority remains the certificate fingerprint, not the subject name.
- The issued certificate is valid for 90 days, or until the CA expires if that is sooner.
- The deployment CA certificate and private key are read from configured file paths. An empty path, a CA key that does not match the CA certificate, or a CA key readable by group or others fails enrollment closed.
- Enrollment stores the Sensor with `allowAllTenantEntities` false.
- A failed enrollment after the authority is consumed rolls back with the same database transaction, so the authority is not left consumed by that failure.
- If the signer is not configured, the public response is the same information-poor rejection used for an invalid authority.

## Out of this implementation

- Sensor startup enrollment
- Install issuance of the one-time authority
- Production poll-assignment delivery
- Pool membership
- Certificate rotation, revocation, and final principal-encoding certification

Development bootstrap stays a separate development-only path and is not this contract.
