# Stage 1b flow receiver: drop traffic from unconfigured sources

POC / NOT_CERTIFIED. Design note recording the Lead decision in [#391 comment 8177613605](https://github.com/gagandsm-max/platform/issues/391#issuecomment-8177613605). This behavior is not implemented. Code references are to main `f750d80d`.

## Problem

When a flow datagram comes from an exporter with no configured binding, the Sensor writes a `FLOW_QUARANTINE_UNBOUND` record (`sensor/internal/integration/flow/sink.go:186-191`) into the durable spool that also carries polled metrics (`sensor/cmd/sensor/runtime_bootstrap.go:252`). The production bootstrap currently starts with no bindings (`:231`), so every decoded datagram takes this path.

Core rejects that record type with `ERR_UNSUPPORTED_RECORD_TYPE` (`IngestionValidator.java:373-389`). The uploader keeps the rejected batch and retries it without logging (`sensor/internal/uploader/uploader.go:233-235`). One datagram from an unconfigured source can therefore stop all metric delivery from that Sensor, and the blockage survives a restart. This was the leading suspected cause of missing metrics in SMOKE 2 ([trace](https://github.com/gagandsm-max/platform/issues/391#issuecomment-8176984510)).

## Rule

In Stage 1b, the flow receiver must not write datagrams from unconfigured sources into the shared upload queue. It counts them and drops them.

- An unconfigured source is one for which binding resolution returns `FLOW_INTEGRATION_EXPORTER_UNBOUND`. This covers an empty registry, a missing transport address, and no matching binding.
- The rule applies to NetFlow v5, NetFlow v9, IPFIX and sFlow v5 at the binding check in `acceptResolved` (`sink.go:141-147`). Count one drop per decoded datagram that reaches this check. Datagrams discarded earlier during decoding stay in the receiver's existing counters.
- Keep the typed reason `FLOW_INTEGRATION_EXPORTER_UNBOUND` with the count. Use a fixed number of counters and no per-source state, so that arbitrary or spoofed sources cannot grow memory.
- Make the count visible to operators through existing Sensor self-monitoring. Today the in-memory `Quarantined` count in `SinkSnapshot` has no consumer in the production Sensor. If the count is also logged, rate-limit that log.
- A drop assigns no tenant and stores no flow data. It must neither mark the flow sink degraded nor clear an earlier storage failure, and it never indicates that a device is down.
- Traffic that resolves to exactly one binding keeps its existing path.

These constraints keep the existing contracts. `Platform_17` §13.9 requires no tenant guess, no customer flow persistence, a typed quarantine or quality outcome, and observable counters; `Platform_05` §5.4 and §14.1 and the `Platform_10` flow notes keep such traffic out of flow analytics. Those references do not require storing each datagram. When implementing, check whether the BUILD-051 wording "quarantine unbound/ambiguous" in the Master Build Sequence Register needs a clarification through change control.

Outside this decision, and still open for the Lead before Stage 1b: ambiguous bindings, which take the same spool path today as `FLOW_QUARANTINE_AMBIGUOUS`; quarantine records already in existing spools, which this rule does not remove; and the matching syslog and SNMP trap behavior.

## Test to add

Add one regression test that shares a disk spool between flow and metrics and runs the real uploader against a test Core. That Core must reject `FLOW_QUARANTINE_UNBOUND` the way `IngestionValidator` does.

1. Send an unbound NetFlow v5 datagram. Assert that the unbound drop count is 1 and that the spool has no new record or sequence number.
2. Append a metric record to the same spool. Assert that the uploader delivers it and the spool acknowledges it.
3. Repeat step 1 for v9, IPFIX and sFlow, with an empty registry and with a registry that binds a different source. Assert that many distinct sources add no per-source entries and that the count is visible through the chosen self-monitoring output.
4. Assert that a bound datagram is still spooled as before. `TestProductionBootstrapFlowReceivesV5WhenBound` should keep passing.

The same change must update `TestDurableSinkQuarantinesUnboundWithoutTenantAttribution` and `TestProductionBootstrapFlowReceivesV5`, which currently expect a spooled quarantine record. Core's rejection of leftover quarantine records should remain.
