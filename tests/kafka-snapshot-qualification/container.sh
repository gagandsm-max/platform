#!/usr/bin/env bash
set -euo pipefail
umask 077
[[ $(id -u) == 1000 && $(id -g) == 1000 ]] || exit 78
[[ ! -e /var/run/docker.sock && ${READ_ONLY:-0} == 0 ]] || exit 78
ROOT=/var/lib/kafka/data
LOGS=$ROOT/logs
JAVA=(java -XX:ActiveProcessorCount=2 -Xmx256m -cp '/opt/kafka/libs/*:/handoff/classes' SnapshotTools)
case ${1:-} in
    export-libs)
        cp /opt/kafka/libs/*.jar /handoff/libs/
        chmod 0444 /handoff/libs/*.jar;;
    format) exec /bin/bash /platform-kafka/provision-fresh.sh --new-empty-volume;;
    seed-broker)
        source /platform-kafka/guarded-start.sh
        # Explicit test-only snapshot-generation tuning. All original main gates still execute.
        # Recovery/check cases below use the unmodified guard's original configure function.
        eval "$(declare -f configure | sed '1s/configure/seed_original_configure/')"
        configure() {
            seed_original_configure
            printf '%s\n' metadata.log.max.record.bytes.between.snapshots=1 metadata.log.max.snapshot.interval.ms=1000 \
                log.segment.bytes=1048576 log.index.size.max.bytes=4096 >> "$CONFIG"
        }
        main;;
    broker) exec /bin/bash /platform-kafka/guarded-start.sh;;
    check) exec /bin/bash /platform-kafka/guarded-start.sh --check;;
    baseline-check) exec /bin/bash /baseline/guarded-start.sh --check;;
    storage-info-denial)
        export KAFKA_CONTROLLER_QUORUM_VOTERS=deliberately-invalid-fixture
        exec /bin/bash /platform-kafka/guarded-start.sh --check;;
    unreadable)
        found=0
        for p in "$LOGS"/__cluster_metadata-0/*.checkpoint; do
            [[ -f $p ]] || continue
            chmod 000 "$p"; found=$((found+1))
        done
        [[ $found == 1 ]];;
    artifacts-cleaned)
        [[ -z $(find "$LOGS/__cluster_metadata-0" -maxdepth 1 \( -name '*.checkpoint.part' -o -name '*.checkpoint.deleted' \) -print) ]]
        [[ -n $(find "$LOGS/__cluster_metadata-0" -maxdepth 1 -name '*.checkpoint' -type f -print) ]];;
    immutable-identities) sha256sum "$ROOT/.platform-storage" "$LOGS/meta.properties" "$LOGS/bootstrap.checkpoint";;
    version|seed|verify|ping|prepare|prepare-corrupt|read|inventory) exec "${JAVA[@]}" "$1";;
    *) echo 'Unknown qualification operation' >&2; exit 78;;
esac
