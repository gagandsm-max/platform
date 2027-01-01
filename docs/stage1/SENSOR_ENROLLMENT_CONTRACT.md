# Sensor enrollment contract, first slice

POC / NOT_CERTIFIED. This document freezes the first-slice HTTPS contract. It does not implement the route, the signer, Sensor startup enrollment, or install issuance. `SPECIFIED != IMPLEMENTED`.

Lead decision on issue #391 comment `8278258273`, approving proposal `8278134302`:

- Path is `POST /api/v1/sensor/enrollment`. Existing Sensor routes already use `/api/v1/sensor/`, so the approved path was not renamed.
- The first slice has no Sensor pool. A non-empty `poolId` is refused. It is not ignored.
- Each Sensor receives one distinct single-use enrollment authority. Core stores only the digest. Maximum lifetime remains 24 hours.

## Authority

Platform_17 section 9 requires a short-lived single-use enrollment authority and a Sensor-local key with a certificate request. Core never receives the Sensor private key. Platform_12 records that the public enrollment API is not implemented. This contract names the path that later implementation must use. It does not change that implementation-truth statement.

Machine schemas:

- `schemas/edge/sensor-enrollment-request.schema.json`
- `schemas/edge/sensor-enrollment-response.schema.json`
- Errors use `schemas/edge/standard-error.schema.json`

## Request

`POST /api/v1/sensor/enrollment`

HTTPS only. The Sensor verifies the Core certificate and hostname against the install CA. The route is not authenticated by client certificate, because the Sensor has none yet. The single-use token is the bootstrap proof. After enrollment, control and telemetry stay on mTLS.

JSON body, additional properties rejected:

| Field | Rule |
|---|---|
| `token` | Required. 1 to 512 characters. Single-use. Not logged. |
| `role` | Required. `NETWORK` or `INFRASTRUCTURE`. Must match the stored authority. |
| `siteId` | Optional UUID. When the authority names a site, the value must match. |
| `poolId` | Absent or empty is accepted. Any non-empty value is refused. |
| `csrPem` | Required PEM certificate request, at most 8192 characters. Must not contain a private key. |

Tenant and deployment come from the consumed authority. The request does not carry a tenant id. Core assigns the Sensor id.

The request body is bounded at 16384 bytes. The route is rate-limited. The numeric rate is an implementation bound for the later Core PR, not a capacity certification.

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

## Out of this contract

- Core signer and the enrollment route implementation
- Sensor startup enrollment
- Install issuance of the one-time authority
- Production poll-assignment delivery
- Pool membership

Development bootstrap stays a separate development-only path and is not this contract.
