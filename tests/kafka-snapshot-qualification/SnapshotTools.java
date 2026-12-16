import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.nio.file.attribute.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.security.MessageDigest;
import java.util.HexFormat;
import org.apache.kafka.clients.admin.*;
import org.apache.kafka.clients.consumer.*;
import org.apache.kafka.clients.producer.*;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.errors.CorruptRecordException;
import org.apache.kafka.common.metadata.TopicRecord;
import org.apache.kafka.common.record.DefaultRecordBatch;
import org.apache.kafka.common.record.FileRecords;
import org.apache.kafka.common.utils.BufferSupplier;
import org.apache.kafka.metadata.MetadataRecordSerde;
import org.apache.kafka.raft.OffsetAndEpoch;
import org.apache.kafka.server.common.ApiMessageAndVersion;
import org.apache.kafka.snapshot.*;

/** Disposable fixtures only. Compile with existing JDK21 image against exact Kafka3.8.0 jars. */
public final class SnapshotTools {
    static final Path ROOT = Path.of("/var/lib/kafka/data");
    static final Path META = ROOT.resolve("logs/__cluster_metadata-0");
    static final String TOPIC = "qualification-data";
    static final List<String> VALUES = List.of("synthetic-one", "synthetic-two");
    static void require(boolean condition, String message) {
        if (!condition) throw new IllegalStateException(message);
    }
    static Properties client() {
        Properties p = new Properties();
        p.setProperty("bootstrap.servers", "127.0.0.1:9092");
        p.setProperty("request.timeout.ms", "5000");
        p.setProperty("default.api.timeout.ms", "10000");
        return p;
    }
    static OffsetAndEpoch id(Path p) {
        String n = p.getFileName().toString();
        return new OffsetAndEpoch(Long.parseLong(n.substring(0, 20)), Integer.parseInt(n.substring(21, 31)));
    }
    static Path latest(Path directory) throws Exception {
        try (var files = Files.list(directory)) {
            return files.filter(p -> p.getFileName().toString().matches("[0-9]{20}-[0-9]{10}\\.checkpoint"))
                .filter(p -> Files.isRegularFile(p) && !Files.isSymbolicLink(p))
                .filter(p -> id(p).offset() > 0)
                .max(Comparator.comparingLong((Path p) -> id(p).offset()).thenComparingInt(p -> id(p).epoch()))
                .orElseThrow(() -> new IllegalStateException("no nonzero vendor snapshot"));
        }
    }
    static int read(Path path) throws Exception {
        int records = 0;
        boolean hasTopic = false;
        try (var raw = FileRawSnapshotReader.open(path.getParent(), id(path));
             RecordsSnapshotReader<ApiMessageAndVersion> reader = RecordsSnapshotReader.of(
                 raw, MetadataRecordSerde.INSTANCE, BufferSupplier.NO_CACHING, 8 * 1024 * 1024, true)) {
            while (reader.hasNext()) {
                for (ApiMessageAndVersion record : reader.next().records()) {
                    records++;
                    if (record.message() instanceof TopicRecord topic && topic.name().equals(TOPIC)) hasTopic = true;
                }
            }
        }
        require(records > 0 && hasTopic, "snapshot does not contain required synthetic topic metadata");
        return records;
    }
    static void seed() throws Exception {
        try (AdminClient admin = AdminClient.create(client())) {
            List<NewTopic> topics = new ArrayList<>();
            topics.add(new NewTopic(TOPIC, 1, (short) 1));
            for (int i = 0; i < 20; i++) topics.add(new NewTopic("qualification-padding-" + i, 1, (short) 1));
            admin.createTopics(topics).all().get(60, TimeUnit.SECONDS);
        }
        Properties p = client();
        p.setProperty("acks", "all");
        p.setProperty("key.serializer", "org.apache.kafka.common.serialization.StringSerializer");
        p.setProperty("value.serializer", "org.apache.kafka.common.serialization.StringSerializer");
        p.setProperty("delivery.timeout.ms", "30000");
        try (KafkaProducer<String, String> producer = new KafkaProducer<>(p)) {
            for (String value : VALUES) producer.send(new ProducerRecord<>(TOPIC, "fixture", value)).get(30, TimeUnit.SECONDS);
        }
        verify();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(90);
        Exception last = null;
        while (System.nanoTime() < deadline) {
            try {
                Path snapshot = latest(META);
                int count = read(snapshot);
                System.out.println("VALID_SNAPSHOT=" + snapshot.getFileName());
                System.out.println("METADATA_RECORDS=" + count);
                return;
            } catch (Exception e) { last = e; Thread.sleep(500); }
        }
        throw new IllegalStateException("vendor did not produce a valid topic-bearing snapshot before deadline", last);
    }
    static void verify() throws Exception {
        try (AdminClient admin = AdminClient.create(client())) {
            TopicDescription topic = admin.describeTopics(List.of(TOPIC)).allTopicNames().get(15, TimeUnit.SECONDS).get(TOPIC);
            require(topic.partitions().size() == 1, "partition inventory changed");
            System.out.println("TOPIC_ID=" + topic.topicId());
        }
        Properties p = client();
        p.setProperty("key.deserializer", "org.apache.kafka.common.serialization.StringDeserializer");
        p.setProperty("value.deserializer", "org.apache.kafka.common.serialization.StringDeserializer");
        p.setProperty("enable.auto.commit", "false");
        List<String> values = new ArrayList<>();
        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(p)) {
            TopicPartition partition = new TopicPartition(TOPIC, 0);
            consumer.assign(List.of(partition)); consumer.seekToBeginning(List.of(partition));
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
            while (values.size() < 2 && System.nanoTime() < end)
                for (ConsumerRecord<String, String> r : consumer.poll(Duration.ofMillis(250))) values.add(r.value());
            require(values.equals(VALUES), "exact synthetic record readback mismatch: " + values);
            require(consumer.endOffsets(List.of(partition)).get(partition) == 2L, "unexpected log end offset");
        }
        System.out.println("READBACK=synthetic-one,synthetic-two;endOffset=2");
    }
    static void prepare(boolean corrupt) throws Exception {
        Path source = Path.of("/seed");
        try (var current = Files.list(ROOT)) { require(current.findAny().isEmpty(), "target fixture not empty"); }
        Path oldMetadata = source.resolve("logs/__cluster_metadata-0");
        Path snapshot = latest(oldMetadata);
        read(snapshot); // Must be a real vendor-produced, CRC-valid metadata image, not empty raw bytes.
        try (var paths = Files.walk(source)) {
            for (Path from : paths.collect(Collectors.toList())) {
                if (from.equals(source) || from.startsWith(oldMetadata)) continue;
                require(!Files.isSymbolicLink(from), "seed has a symbolic link");
                Path to = ROOT.resolve(source.relativize(from));
                if (Files.isDirectory(from)) Files.createDirectories(to);
                else {
                    require(Files.isRegularFile(from), "seed has a special file");
                    Files.copy(from, to, StandardCopyOption.COPY_ATTRIBUTES);
                }
            }
        }
        require(!Files.exists(ROOT.resolve(".fresh")), "seed never consumed fresh authorization");
        Files.createDirectories(META);
        // Supported vendor recovery branch: a newer snapshot downloaded before log truncation.
        // Construct a NEW empty log using Kafka's FileRecords, never truncate a deployed log.
        try (FileRecords log = FileRecords.open(META.resolve("00000000000000000000.log").toFile())) { log.flush(); }
        require(Files.size(META.resolve("00000000000000000000.log")) == 0, "log is not empty");
        Path selected = META.resolve(snapshot.getFileName());
        Files.copy(snapshot, selected, StandardCopyOption.COPY_ATTRIBUTES);
        require(Files.isReadable(selected) && !Files.isWritable(selected), "snapshot is not immutable/readable");
        require(id(selected).offset() > 0, "snapshot does not exceed empty log end");
        Path partial = Snapshots.createTempFile(META, new OffsetAndEpoch(0, 1));
        require(partial.toFile().setReadOnly(), "cannot model interruption after vendor setReadOnly");
        System.out.println("VENDOR_GENERATED_PART=" + partial.getFileName());
        try (FileRawSnapshotWriter writer = FileRawSnapshotWriter.create(META, new OffsetAndEpoch(0, 2))) { writer.freeze(); }
        Path deleted = Snapshots.markForDelete(META, new OffsetAndEpoch(0, 2));
        require(!Files.isWritable(partial) && !Files.isWritable(deleted), "lifecycle artifact write bits changed");
        System.out.println("VENDOR_DELETED=" + deleted.getFileName());
        System.out.println("REQUIRED_SNAPSHOT=" + selected.getFileName());
        System.out.println("EMPTY_VENDOR_LOG_END=0");
        if (corrupt) {
            Files.setPosixFilePermissions(selected, PosixFilePermissions.fromString("rw-------"));
            // Flip exactly the stored CRC field in the first batch. Payload/parser fields remain intact.
            try (FileChannel channel = FileChannel.open(selected, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
                ByteBuffer b = ByteBuffer.allocate(1); channel.read(b, DefaultRecordBatch.CRC_OFFSET); b.flip();
                b.put(0, (byte) (b.get(0) ^ 1)); channel.write(b, DefaultRecordBatch.CRC_OFFSET); channel.force(true);
            }
            Files.setPosixFilePermissions(selected, PosixFilePermissions.fromString("r--------"));
            System.out.println("CORRUPTED_STORED_CRC=" + DefaultRecordBatch.CRC_OFFSET);
        }
    }
    public static void main(String[] args) throws Exception {
        require(System.getProperty("java.specification.version").equals("21"), "JDK/JRE21 required");
        switch (args[0]) {
            case "version" -> {
                require(org.apache.kafka.common.utils.AppInfoParser.getVersion().equals("3.8.0"), "Kafka version mismatch");
                require(org.apache.kafka.common.utils.AppInfoParser.getCommitId().equals("771b9576b00ecf5b"), "Kafka commit mismatch");
                System.out.println("KAFKA=3.8.0;commit=771b9576b00ecf5b");
                System.out.println("JAVA_RUNTIME=" + System.getProperty("java.runtime.version"));
                System.out.println("FILESYSTEM_PROVIDER=" + ROOT.getFileSystem().provider().getClass().getName());
            }
            case "inventory" -> {
                try (var paths = Files.walk(ROOT)) {
                    for (Path file : paths.sorted().collect(Collectors.toList())) {
                        require(!Files.isSymbolicLink(file), "fixture link found");
                        String hash = "DIRECTORY";
                        if (Files.isRegularFile(file)) {
                            MessageDigest md = MessageDigest.getInstance("SHA-256");
                            try (var input = Files.newInputStream(file)) {
                                byte[] buffer = new byte[65536]; int n;
                                while ((n = input.read(buffer)) != -1) md.update(buffer, 0, n);
                            }
                            hash = HexFormat.of().formatHex(md.digest());
                        } else require(Files.isDirectory(file), "fixture special file found");
                        System.out.println(ROOT.relativize(file) + "\t" + hash + "\t" +
                            (Files.isRegularFile(file) ? Files.size(file) : 0) + "\t" +
                            PosixFilePermissions.toString(Files.getPosixFilePermissions(file)) + "\t" +
                            Files.getAttribute(file, "unix:uid") + ":" + Files.getAttribute(file, "unix:gid") + "\t" +
                            Files.getLastModifiedTime(file));
                    }
                }
            }
            case "ping" -> { try (AdminClient a = AdminClient.create(client())) { a.describeCluster().clusterId().get(5, TimeUnit.SECONDS); } }
            case "seed" -> seed();
            case "verify" -> verify();
            case "prepare" -> prepare(false);
            case "prepare-corrupt" -> prepare(true);
            case "read" -> {
                try { System.out.println("METADATA_RECORDS=" + read(latest(META))); }
                catch (Exception e) {
                    for (Throwable t = e; t != null; t = t.getCause()) {
                        if (t instanceof CorruptRecordException && t.getMessage().toLowerCase(Locale.ROOT).contains("crc")) {
                            System.out.println("EXPECTED_CORRUPT_RECORD_CRC=" + t.getMessage()); System.exit(42);
                        }
                    }
                    throw e;
                }
            }
            default -> throw new IllegalArgumentException("unknown fixture operation");
        }
    }
}
