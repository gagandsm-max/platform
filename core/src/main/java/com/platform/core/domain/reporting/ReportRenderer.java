package com.platform.core.domain.reporting;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Deterministic PDF 1.4 and RFC-4180 CSV renderer for operational intelligence reports.
 * <p>
 * Per AGENTS.md:
 * <ul>
 *   <li>Generated report artifacts are strictly PDF or CSV.</li>
 *   <li>CSV outputs contain tabular data only (no decorative branding banners).</li>
 *   <li>PDF outputs embed the effective commercial branding header (defaulting to AmrudAi vector logo + title,
 *       or licensed tenant/MSP brandingRef when provided).</li>
 * </ul>
 */
public final class ReportRenderer {

    private ReportRenderer() {
    }

    private static final java.util.regex.Pattern LICENSED_BRAND_PATTERN =
            java.util.regex.Pattern.compile("^(?:tenant|msp|licensed):([A-Za-z0-9][A-Za-z0-9 ._-]{0,47})$");

    /**
     * Validates and resolves commercial PDF branding without allowing arbitrary free-text white-labeling.
     * Allowed inputs: null/blank/"amrudai"/"default"/"commercial-default" (resolves to "AmrudAi"),
     * or licensed refs matching {@code (tenant|msp|licensed):<name>}.
     */
    public static String validateAndResolveBrandName(String brandingRef) {
        if (brandingRef == null || brandingRef.isBlank()) {
            return "AmrudAi";
        }
        String trimmed = brandingRef.trim();
        if ("amrudai".equalsIgnoreCase(trimmed)
                || "default".equalsIgnoreCase(trimmed)
                || "commercial-default".equalsIgnoreCase(trimmed)) {
            return "AmrudAi";
        }
        java.util.regex.Matcher matcher = LICENSED_BRAND_PATTERN.matcher(trimmed);
        if (matcher.matches()) {
            return matcher.group(1).trim();
        }
        throw new IllegalArgumentException(
                "Unsupported brandingRef '" + trimmed + "'; use default AmrudAi or governed tenant:/msp:/licensed: prefix");
    }

    public static RenderedReport render(
            String format,
            String reportTitle,
            String reportType,
            String tenantId,
            String brandingRef,
            String generatedAtIso,
            String qualityBanner,
            List<ReportRow> rows
    ) {
        String norm = format == null ? "" : format.trim().toUpperCase(Locale.ROOT);
        byte[] payload = switch (norm) {
            case "CSV" -> renderCsv(rows);
            case "PDF" -> renderPdf(reportTitle, reportType, tenantId, brandingRef, generatedAtIso, qualityBanner, rows);
            default -> throw new IllegalArgumentException("Unsupported report format: " + format);
        };
        String contentType = "CSV".equals(norm) ? "text/csv; charset=utf-8" : "application/pdf";
        return new RenderedReport(payload, sha256(payload), contentType);
    }

    private static byte[] renderCsv(List<ReportRow> rows) {
        StringBuilder sb = new StringBuilder();
        sb.append("section,item,scope,value,status,quality_or_coverage,detail\r\n");
        if (rows != null) {
            for (ReportRow row : rows) {
                sb.append(csvCell(row.section())).append(',')
                        .append(csvCell(row.item())).append(',')
                        .append(csvCell(row.scope())).append(',')
                        .append(csvCell(row.value())).append(',')
                        .append(csvCell(row.status())).append(',')
                        .append(csvCell(row.qualityOrCoverage())).append(',')
                        .append(csvCell(row.detail())).append("\r\n");
            }
        }
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static String csvCell(String raw) {
        if (raw == null) {
            return "";
        }
        String neutralized = neutralizeCsvFormula(raw);
        boolean needsQuotes = neutralized.indexOf(',') >= 0
                || neutralized.indexOf('"') >= 0
                || neutralized.indexOf('\n') >= 0
                || neutralized.indexOf('\r') >= 0;
        if (!needsQuotes) {
            return neutralized;
        }
        return "\"" + neutralized.replace("\"", "\"\"") + "\"";
    }

    private static String neutralizeCsvFormula(String raw) {
        if (raw.isEmpty()) {
            return raw;
        }
        char first = raw.charAt(0);
        if (first == '=' || first == '+' || first == '@' || first == '\t' || first == '\r') {
            return "'" + raw;
        }
        if (first == '-' && !raw.matches("^-\\d+(?:\\.\\d+)?%?$")) {
            return "'" + raw;
        }
        return raw;
    }

    /**
     * Generates a standards-compliant PDF 1.4 binary document with vector commercial branding,
     * metadata, quality banner, and paginated operational rows.
     */
    private static byte[] renderPdf(
            String reportTitle,
            String reportType,
            String tenantId,
            String brandingRef,
            String generatedAtIso,
            String qualityBanner,
            List<ReportRow> rows
    ) {
        String brandName = validateAndResolveBrandName(brandingRef);
        List<ReportRow> safeRows = rows == null ? List.of() : rows;
        int rowsPerPage = 28;
        int totalPages = Math.max(1, (int) Math.ceil(safeRows.size() / (double) rowsPerPage));

        List<String> pageStreams = new ArrayList<>(totalPages);
        for (int p = 0; p < totalPages; p++) {
            int start = p * rowsPerPage;
            int end = Math.min(safeRows.size(), start + rowsPerPage);
            pageStreams.add(buildPageContent(
                    brandName, reportTitle, reportType, tenantId, generatedAtIso,
                    qualityBanner, safeRows.subList(start, end), p + 1, totalPages));
        }

        // Object layout:
        // 1: Catalog
        // 2: Pages
        // 3: Font Helvetica
        // 4: Font Helvetica-Bold
        // For each page i (0..N-1): Page obj = 5 + 2*i, Content obj = 6 + 2*i
        int objCount = 4 + totalPages * 2;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        List<Integer> offsets = new ArrayList<>(objCount + 1);
        offsets.add(0);

        writeAscii(out, "%PDF-1.4\n%\u00e2\u00e3\u00cf\u00d3\n");

        // 1: Catalog
        offsets.add(out.size());
        writeAscii(out, "1 0 obj\n<< /Type /Catalog /Pages 2 0 R >>\nendobj\n");

        // 2: Pages
        offsets.add(out.size());
        StringBuilder kids = new StringBuilder();
        for (int p = 0; p < totalPages; p++) {
            if (p > 0) {
                kids.append(' ');
            }
            kids.append(5 + 2 * p).append(" 0 R");
        }
        writeAscii(out, "2 0 obj\n<< /Type /Pages /Kids [" + kids + "] /Count " + totalPages + " >>\nendobj\n");

        // 3 & 4: Fonts
        offsets.add(out.size());
        writeAscii(out, "3 0 obj\n<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>\nendobj\n");
        offsets.add(out.size());
        writeAscii(out, "4 0 obj\n<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica-Bold >>\nendobj\n");

        for (int p = 0; p < totalPages; p++) {
            int pageObj = 5 + 2 * p;
            int contentObj = pageObj + 1;
            byte[] streamBytes = pageStreams.get(p).getBytes(StandardCharsets.US_ASCII);

            offsets.add(out.size());
            writeAscii(out, pageObj + " 0 obj\n<< /Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] "
                    + "/Resources << /Font << /F1 3 0 R /F2 4 0 R >> >> /Contents " + contentObj + " 0 R >>\nendobj\n");

            offsets.add(out.size());
            writeAscii(out, contentObj + " 0 obj\n<< /Length " + streamBytes.length + " >>\nstream\n");
            out.writeBytes(streamBytes);
            writeAscii(out, "\nendstream\nendobj\n");
        }

        int xrefStart = out.size();
        writeAscii(out, "xref\n0 " + (objCount + 1) + "\n");
        writeAscii(out, "0000000000 65535 f \n");
        for (int i = 1; i <= objCount; i++) {
            writeAscii(out, String.format(Locale.ROOT, "%010d 00000 n \n", offsets.get(i)));
        }
        writeAscii(out, "trailer\n<< /Size " + (objCount + 1) + " /Root 1 0 R >>\nstartxref\n" + xrefStart + "\n%%EOF\n");
        return out.toByteArray();
    }

    private static String buildPageContent(
            String brandName,
            String title,
            String reportType,
            String tenantId,
            String generatedAtIso,
            String qualityBanner,
            List<ReportRow> pageRows,
            int pageNo,
            int totalPages
    ) {
        StringBuilder sb = new StringBuilder();
        // Vector commercial logo badge (navy rounded mark + emerald signal arc)
        sb.append("q\n");
        sb.append("0.07 0.16 0.30 rg 36 732 28 28 re f\n");
        sb.append("0.14 0.72 0.56 RG 2 w 42 740 m 47 752 l 53 744 l 59 755 l S\n");
        sb.append("Q\n");

        // Brand & title text
        drawText(sb, "F2", 14, 72, 748, brandName + " | Operational Intelligence Report");
        drawText(sb, "F1", 10, 72, 734, safeAscii(title) + "  [" + safeAscii(reportType) + "]");
        drawText(sb, "F1", 8, 36, 714,
                "Tenant: " + safeAscii(tenantId) + "   Generated: " + safeAscii(generatedAtIso)
                        + "   Page " + pageNo + "/" + totalPages);
        drawText(sb, "F1", 8, 36, 700, "Data Quality: " + truncate(safeAscii(qualityBanner), 96));

        // Divider rule
        sb.append("0.75 0.78 0.82 RG 0.8 w 36 692 m 576 692 l S\n");

        // Table header
        drawText(sb, "F2", 8, 36, 676, "SECTION");
        drawText(sb, "F2", 8, 130, 676, "ITEM");
        drawText(sb, "F2", 8, 250, 676, "VALUE");
        drawText(sb, "F2", 8, 340, 676, "STATUS");
        drawText(sb, "F2", 8, 430, 676, "COVERAGE / DETAIL");
        sb.append("0.85 0.87 0.90 RG 0.5 w 36 671 m 576 671 l S\n");

        int y = 656;
        for (ReportRow row : pageRows) {
            drawText(sb, "F1", 8, 36, y, truncate(safeAscii(row.section()), 18));
            drawText(sb, "F1", 8, 130, y, truncate(safeAscii(row.item()), 23));
            drawText(sb, "F1", 8, 250, y, truncate(safeAscii(row.value()), 16));
            drawText(sb, "F1", 8, 340, y, truncate(safeAscii(row.status()), 16));
            String covDetail = (row.qualityOrCoverage() == null ? "" : row.qualityOrCoverage())
                    + (row.detail() == null || row.detail().isBlank() ? "" : " - " + row.detail());
            drawText(sb, "F1", 8, 430, y, truncate(safeAscii(covDetail), 34));
            y -= 20;
        }

        drawText(sb, "F1", 7, 36, 28,
                brandName + " | Format=PDF | Governed Commercial Operational Report");
        return sb.toString();
    }

    private static void drawText(StringBuilder sb, String font, int size, int x, int y, String text) {
        sb.append("BT /").append(font).append(' ').append(size).append(" Tf ")
                .append(x).append(' ').append(y).append(" Td (")
                .append(escapePdf(text)).append(") Tj ET\n");
    }

    private static String escapePdf(String raw) {
        return raw.replace("\\", "\\\\").replace("(", "\\(").replace(")", "\\)");
    }

    private static String safeAscii(String raw) {
        if (raw == null) {
            return "";
        }
        StringBuilder out = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            out.append((c >= 32 && c <= 126) ? c : ' ');
        }
        return out.toString();
    }

    private static String truncate(String s, int max) {
        if (s.length() <= max) {
            return s;
        }
        return s.substring(0, Math.max(0, max - 3)) + "...";
    }

    private static void writeAscii(ByteArrayOutputStream out, String text) {
        out.writeBytes(text.getBytes(StandardCharsets.US_ASCII));
    }

    private static byte[] sha256(byte[] payload) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(payload);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    public record ReportRow(
            String section,
            String item,
            String scope,
            String value,
            String status,
            String qualityOrCoverage,
            String detail
    ) {
    }

    public record RenderedReport(
            byte[] payload,
            byte[] sha256,
            String contentType
    ) {
    }
}
