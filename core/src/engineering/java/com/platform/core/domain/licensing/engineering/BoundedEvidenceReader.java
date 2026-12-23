package com.platform.core.domain.licensing.engineering;

import com.platform.core.domain.DomainException;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Bounded single-read file capture for engineering approval artifacts.
 * Rejects symlinks (O_NOFOLLOW + attributes), path traversal, oversize files,
 * digest mismatches, and file changes occurring during the read window.
 */
public final class BoundedEvidenceReader {
    public static final long DEFAULT_MAX_BYTES = 262_144L;
    public static final long HARD_MAX_BYTES = 1_048_576L;
    private static final String SAFE_FILENAME_RE = "^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$";

    private BoundedEvidenceReader() {}

    public static final class CapturedEvidence {
        private final LabApprovalContext.EvidenceRef ref;
        private final byte[] bytes;

        public CapturedEvidence(LabApprovalContext.EvidenceRef ref, byte[] bytes) {
            this.ref = Objects.requireNonNull(ref, "ref required");
            Objects.requireNonNull(bytes, "bytes required");
            this.bytes = bytes.clone();
        }

        public LabApprovalContext.EvidenceRef ref() {
            return ref;
        }

        public byte[] bytesCopy() {
            return bytes.clone();
        }

        public ByteBuffer asReadOnlyByteBuffer() {
            return ByteBuffer.wrap(bytes).asReadOnlyBuffer();
        }
    }

    public static Map<String, CapturedEvidence> capturePinnedSet(
            Path baseDir,
            List<LabApprovalContext.EvidenceRef> refs,
            Set<String> requiredKinds,
            long maxBytes
    ) {
        Objects.requireNonNull(refs, "refs required");
        Objects.requireNonNull(requiredKinds, "requiredKinds required");
        Map<String, CapturedEvidence> captured = new LinkedHashMap<>();
        for (var ref : refs) {
            if (requiredKinds.contains(ref.artifactKind())) {
                CapturedEvidence item = captureOnce(baseDir, ref, maxBytes);
                if (captured.put(ref.artifactKind(), item) != null) {
                    throw LabApprovalContext.denied("LICENCE_APPROVAL_INVALID",
                            "Duplicate required artifact kind during capture: " + ref.artifactKind());
                }
            }
        }
        if (!captured.keySet().containsAll(requiredKinds)) {
            throw LabApprovalContext.denied("LICENCE_APPROVAL_INVALID",
                    "Missing required artifact capture for kinds " + requiredKinds);
        }
        return Map.copyOf(captured);
    }

    public static CapturedEvidence captureOnce(Path baseDir, LabApprovalContext.EvidenceRef ref, long maxBytes) {
        if (baseDir == null || ref == null) {
            throw LabApprovalContext.denied("LICENCE_APPROVAL_INVALID", "Evidence baseDir and ref required");
        }
        if (maxBytes <= 0 || maxBytes > HARD_MAX_BYTES) {
            throw LabApprovalContext.denied("LICENCE_APPROVAL_INVALID", "Illegal bounded capture limit");
        }
        String fname = ref.filename();
        if (fname == null || !fname.matches(SAFE_FILENAME_RE)) {
            throw LabApprovalContext.denied("LICENCE_APPROVAL_INVALID", "Unsafe evidence filename: " + fname);
        }
        if (ref.byteSize() <= 0 || ref.byteSize() > maxBytes) {
            throw LabApprovalContext.denied("LICENCE_APPROVAL_INVALID",
                    "Evidence byte_size outside bounded range 1.." + maxBytes + ": " + fname);
        }
        try {
            if (Files.isSymbolicLink(baseDir) || !Files.isDirectory(baseDir, LinkOption.NOFOLLOW_LINKS)) {
                throw LabApprovalContext.denied("LICENCE_APPROVAL_INVALID", "Evidence directory must be a non-symlink directory");
            }
            Path normalizedBase = baseDir.toAbsolutePath().normalize();
            Path target = normalizedBase.resolve(fname).normalize();
            if (!normalizedBase.equals(target.getParent()) || Files.isSymbolicLink(target)) {
                throw LabApprovalContext.denied("LICENCE_APPROVAL_INVALID", "Symlink or path traversal refused: " + fname);
            }

            BasicFileAttributes before = Files.readAttributes(target, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!before.isRegularFile()) {
                throw LabApprovalContext.denied("LICENCE_APPROVAL_INVALID", "Evidence target is not a regular file: " + fname);
            }
            if (before.size() != ref.byteSize() || before.size() > maxBytes) {
                throw LabApprovalContext.denied("LICENCE_APPROVAL_INVALID",
                        "Evidence file size mismatch or oversize before read: " + fname);
            }

            byte[] data;
            try (SeekableByteChannel ch = Files.newByteChannel(target, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
                long openSize = ch.size();
                if (openSize != ref.byteSize() || openSize > maxBytes) {
                    throw LabApprovalContext.denied("LICENCE_APPROVAL_INVALID",
                            "Evidence size changed or exceeded limit on open: " + fname);
                }
                int expectedLen = Math.toIntExact(ref.byteSize());
                ByteArrayOutputStream out = new ByteArrayOutputStream(expectedLen);
                ByteBuffer buf = ByteBuffer.allocate((int) Math.min(8192L, maxBytes + 1L));
                long total = 0L;
                while (ch.read(buf) != -1) {
                    buf.flip();
                    total += buf.remaining();
                    if (total > ref.byteSize() || total > maxBytes) {
                        throw LabApprovalContext.denied("LICENCE_APPROVAL_INVALID",
                                "Evidence file grew during single read: " + fname);
                    }
                    out.write(buf.array(), 0, buf.limit());
                    buf.clear();
                }
                if (total != ref.byteSize() || ch.size() != ref.byteSize()) {
                    throw LabApprovalContext.denied("LICENCE_APPROVAL_INVALID",
                            "Evidence file truncated or modified during read: " + fname);
                }
                BasicFileAttributes after = Files.readAttributes(target, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (!after.isRegularFile()
                        || !Objects.equals(before.fileKey(), after.fileKey())
                        || !before.lastModifiedTime().equals(after.lastModifiedTime())
                        || after.size() != ref.byteSize()) {
                    throw LabApprovalContext.denied("LICENCE_APPROVAL_INVALID",
                            "Evidence file changed during capture read: " + fname);
                }
                data = out.toByteArray();
            }

            if (data.length != ref.byteSize()) {
                throw LabApprovalContext.denied("LICENCE_APPROVAL_INVALID", "Captured byte count mismatch: " + fname);
            }
            String actualSha = LabApprovalContext.sha256Hex(data);
            if (!actualSha.equals(ref.sha256())) {
                throw LabApprovalContext.denied("LICENCE_APPROVAL_INVALID",
                        "Captured evidence SHA-256 mismatch for " + fname);
            }
            return new CapturedEvidence(ref, data);
        } catch (DomainException ex) {
            throw ex;
        } catch (IOException | UnsupportedOperationException | SecurityException ex) {
            throw LabApprovalContext.denied("LICENCE_APPROVAL_INVALID",
                    "Failed bounded single-read evidence capture for " + fname);
        }
    }
}
