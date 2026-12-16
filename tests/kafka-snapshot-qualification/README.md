# Kafka snapshot qualification — synthetic fixtures, independently reviewed product source

This is a separate qualification harness, not a change to the approved guard. Product binding:
`ea4f80353bf329fb0f817bf381dd8f8d62adc08e`, tree `696ef67a384194b117e87e49e6be64936e02090e`,
guard SHA256 `d825e51660b9ea2d6d766fae7e440de66bf9f64170e64375f293ac101d6b6932`.
The harness starts from canonical-main `c73f3fb38d30ad6fa4815ccd4bf4fc1658cc1a49`, retaining its
existing Platform CI unchanged. It does not publish or execute the deployed-base branch's older workflow.

## Preparation versus execution

Nine leaf cases under three parents (S05, G05, VENDOR_RECOVERY) are frozen in expected.json.
They are implemented for separately authorized hosted execution; source preparation is not a
runtime PASS. Java compilation, vendor generation/recovery, and these nine runtime cases are NOT_RUN
until an admitted job actually executes. Prior helper/stub evidence is not counted again.
Independent harness review and a Master-approved exact harness/workflow/product binding precede any
publication or workflow_dispatch. A dispatch input is a defensive identity check, not approval itself.
The original approved product commit must remain unchanged.

## Vendor-supported discriminator

Seed starts the real Kafka3.8.0 broker through the original guard main and all its gates, using explicit
test-only configure additions to request a snapshot after committed metadata changes. Those settings
are documented at pinned upstream KRaftConfigs: metadata.log.max.record.bytes.between.snapshots=1
and metadata.log.max.snapshot.interval.ms=1000. It creates21 synthetic topics and exactly2 acknowledged
synthetic data records; the native RecordsSnapshotReader with MetadataRecordSerde/CRC validation must
find the data topic in a nonzero broker-generated completed snapshot. No mock or empty raw snapshot
can satisfy the valid-image predicate.

A new disposable fork retains synthetic data files and immutable identity bytes, replaces only the
fixture metadata directory with a NEW empty log created by Kafka's FileRecords API, and installs the
sole valid completed snapshot from the seed. A snapshot newer than the log end is an explicit supported
KafkaMetadataLog.truncateToLatestSnapshot recovery branch (pinned commit below). This is controlled
fault construction, not a recommended cold-backup procedure or a deployed-volume repair.
Actual broker recovery must reconstruct the topic with the SAME topic ID and read the two exact records
with end offset2. Those metadata are unavailable from the empty log, making the snapshot necessary.

Snapshots.createTempFile supplies the actual JDK/provider token; the fixture explicitly models the
interruption after setReadOnly, not a claimed real crash. FileRawSnapshotWriter.freeze followed by
Snapshots.markForDelete creates the deletion-marked leftover. These raw leftovers are intentionally
not valid metadata images: vendor recovery must delete them without consuming their contents.
The selected completed snapshot IS a valid real metadata image and remains retained.

Full baseline main --check must reproduce KAFKA_STORAGE_INACCESSIBLE. Full candidate main --check
(READ_ONLY=0) must succeed on the REAL mount/seal and preserve full path/content/mode/uid/gid/mtime
inventory. There are no mount or vendor stubs. A separate pristine fork flips only the selected
snapshot's stored CRC, restoring its read-only mode. Candidate --check must still succeed (access and
payload validation have distinct owners). The real reader must emit typed CorruptRecordException/CRC
and exit42; the actual guarded broker must then fail nonzero with CRC evidence after STORAGE_VERIFIED.
Timeout, OOM/signal exit, missing compiler, unrelated configuration failure or unused corrupt file earns
no negative PASS. Mode000 and real storage-info configuration denial provide additional controls.

Pinned source: Apache Kafka commit `771b9576b00ecf5b64ab6e8bedf04156fbdb5cd6`:

- core/src/main/scala/kafka/raft/KafkaMetadataLog.scala: recovery, snapshot retention/cleanup and snapshot-ahead-of-log truncation.
- raft/src/main/java/org/apache/kafka/snapshot/{Snapshots,FileRawSnapshotWriter,RecordsSnapshotReader}.java.
- clients/src/main/java/org/apache/kafka/common/record/{FileRecords,DefaultRecordBatch}.java (public stored-CRC offset).
- metadata/src/main/java/org/apache/kafka/metadata/MetadataRecordSerde.java.
- server/src/main/java/org/apache/kafka/server/config/KRaftConfigs.java.

## Compiler/runtime and exact images

Kafka image: `apache/kafka@sha256:c89f315cff967322c5d2021434b32271393cb193aa7ec1d43e97341924e57069`.
Compile-only image: `maven@sha256:5a8b906c4faa11d33f6c74758f67db8eac25441e14b0729f6d50ff78992be58a`,
the existing approved maven3.9.9/Temurin21-alpine tooling image. No Maven resolution or dependency
download is invoked. The vendor container first exports its own exact jars; the separate JDK image
compiles against those jars with --release21. Compiled classes run inside the unchanged Kafka image.
This eliminates any dependence on jdk.compiler being present in that image. Compilation or binary
version mismatch blocks execution. Runtime asserts version3.8.0, commit771b9576b00ecf5b, Java21 and
records the actual provider/runtime version. Both image digests are immutable; no tag fallback.

## Hosted arrangement and safeguards

The manual-only workflow uses standard public ubuntu-24.04, pinned current checkout action and the
same checksum-verified job-local Compose5.5.0 as current Platform CI.50-minute ceiling includes44-minute
work and6-minute teardown reserve. Existing approved public-hosted scheduling permits any hour under
CONSULT-001; verify any newer narrower restriction before a separately authorized run. No self-hosted
runner activation, paid larger runner, new service or host installation. Standard public-hosted compute
is free; no actions/cache, Packages push or upload-artifact is used. Bounded evidence is serialized into
ordinary job logs, avoiding artifact/cache storage expenditure. DockerHub rate limits cause visible
failure; no paid registry or automatic replacement image is authorized.

One active Compose service at a time. Broker CPU2/memory1GiB/pids256; compiler CPU1/memory512MiB;
Java heaps bounded. Containers use uid/gid1000, network:none, no published ports, read-only root,
cap_drop ALL/no-new-privileges and bounded5m×2 logs. Only NEW runner-temp fixtures, reviewed public
guard/provisioner files, classes and jars are mounted. Kafka image-declared config/secrets volumes
are tmpfs, data is a fixture bind; compiler image declares no volumes. No protected runtime volume,
admission record, credential, issuer, audit report, owner test catalogue or live telemetry enters the job.
Docker socket stays outside containers; the ordinary hosted harness owns the daemon operations.
Synthetic cluster/storage IDs are fixed test values, never imported identities.

Each acquisition records intent, exact name/ID/owner/project/service; cleanup revalidates identity
before stop/removal and proves zero owned containers/networks/volumes. No global prune/down-v/volume
deletion/foreign process termination. Fixtures remain on the ephemeral runner until its disposal.
Unknown acquisition, cleanup failure, deadline/resource breach or missing expected IDs yields HOLD.
An orderly seed/positive stop requires Kafka3.8.0 BrokerServer's "shut down completed" diagnostic,
no OOM/fatal shutdown evidence and exit0 or the JVM SIGTERM exit143.143 alone is not accepted.
The always-step cancellation fallback uses only the recorded immutable ID. Environment markers are
defensive checks within an approved hosted job, not cryptographic runtime authority.

## Execution prerequisites and review material

1. Independently review exact harness commit/tree, all9 expected leaves and their discriminators;
   approve Master binding to exact unchanged product commit, images, workflow and source hashes.
2. Authorize publication/dispatch separately; none is implied by this preparation. Dispatch the branch
   at that exact reviewed harness SHA and use the same SHA as reviewed_harness_sha. The workflow
   rejects dispatch/default-branch mismatch. Do not dispatch the product correction branch.
   GitHub requires the workflow_dispatch file to exist on the default branch first. Register this
   independently reviewed qualification workflow through normal governed PR/CI/merge before dispatch;
   branch-only publication is insufficient. Registration does not merge or activate the product guard.
   Reconcile the registered workflow blob with the approved arrangement; no API/event workaround or
   stale deployed-base workflow is authorized. No registration/publication/merge is performed here.
3. Verify public/free standard-runner eligibility and current scheduling, source hygiene, no protected
   inputs, image availability/disk reserve, failure budget, distinct run/attempt and cleanup reserve.
4. Expect9 unique leaf records, no missing/unexpected/duplicate IDs, real nonroot command exits,
   compiled image/runtime/jar/source identities, all controls and successful owned cleanup. Independent
   acceptance is still required even when the runner returns PASS_CANDIDATE.
5. Download ordinary job logs read-only. Run recover-evidence.py LOG NEW_EMPTY_OUTPUT_DIRECTORY;
   it verifies envelope length/SHA, complete manifest inventory and hashes. Inspect result.json and
   the actual job conclusion together; partial/missing log envelopes cannot yield acceptance.

No new product feature, infrastructure refactor, live backup/restore, admission change or maintenance
is executed by preparing these files. Passing this lab cannot lift live cutover/cold-backup/custody gates.
