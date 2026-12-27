package com.kpi;

import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.xssf.usermodel.XSSFCell;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * Shared backend helper for KPI Excel template profile separation (SHORT vs LONG):
 *  1. Resolves canonical templates from packages/shared/templates/{short,long}/ first,
 *     with graceful fallback to app public template directories.
 *  2. Reads and validates standard OOXML metadata in docProps/core.xml (<cp:keywords>)
 *     format: qa-ims-template;profile=SHORT|LONG;kpis=K6.03;file=mau_...xlsx;v=2
 *  3. Stamps missing <cp:keywords> metadata on dynamically generated fallback workbooks
 *     without altering any worksheet XML, formulas, or data validations.
 */
public final class KpiTemplateProfileHelper {

    public static final String PROFILE_SHORT = "SHORT";
    public static final String PROFILE_LONG = "LONG";
    private static final String TAG_PREFIX = "qa-ims-template";

    private static final Pattern KEYWORDS_TAG_PATTERN =
            Pattern.compile("<cp:keywords\\b[^>]*>([\\s\\S]*?)</cp:keywords>");
    private static final Pattern SELF_CLOSING_KEYWORDS_PATTERN =
            Pattern.compile("<cp:keywords\\b[^>]*/>");

    private static final String[] TEMPLATE_ROOT_CANDIDATES = {
            "e:/eclipse-workspace/qa-ims/packages/shared/templates",
            "e:/eclipse-workspace/qa-ims/apps/qa-dashboard/public/templates",
            "e:/eclipse-workspace/qa-ims/apps/qa-ims/public/templates",
            "public/templates"
    };

    private KpiTemplateProfileHelper() {
    }

    public static final class TemplateMetadata {
        public final String profile; // "SHORT" | "LONG"
        public final Set<String> kpiCodes;
        public final String file;
        public final String version;
        public final String raw;

        public TemplateMetadata(String profile, Set<String> kpiCodes, String file, String version, String raw) {
            this.profile = profile;
            this.kpiCodes = Collections.unmodifiableSet(kpiCodes);
            this.file = file;
            this.version = version;
            this.raw = raw;
        }
    }

    public static String normalizeProfile(String rawProfile) {
        if (rawProfile == null) return PROFILE_SHORT;
        String clean = rawProfile.trim().toUpperCase(Locale.ROOT);
        if ("LONG".equals(clean) || "DEPARTMENT_LONG".equals(clean) || "DEPT_LONG".equals(clean)) {
            return PROFILE_LONG;
        }
        return PROFILE_SHORT;
    }

    public static String profileSubdir(String rawProfile) {
        return PROFILE_LONG.equals(normalizeProfile(rawProfile)) ? "long" : "short";
    }

    /**
     * Parse metadata tag:
     * qa-ims-template;profile=SHORT|LONG;kpis=K6.03;file=mau_k603_...xlsx;v=2
     */
    public static TemplateMetadata parseMetadataTag(String rawTag) {
        if (rawTag == null) return null;
        String trimmed = rawTag.trim();
        if (!trimmed.startsWith(TAG_PREFIX)) return null;

        String profile = null;
        Set<String> codes = new LinkedHashSet<>();
        String file = null;
        String version = null;

        String[] parts = trimmed.split(";");
        for (int i = 1; i < parts.length; i++) {
            int eq = parts[i].indexOf('=');
            if (eq <= 0) continue;
            String key = parts[i].substring(0, eq).trim().toLowerCase(Locale.ROOT);
            String val = parts[i].substring(eq + 1).trim();
            if ("profile".equals(key)) {
                String upper = val.toUpperCase(Locale.ROOT);
                if (PROFILE_SHORT.equals(upper) || PROFILE_LONG.equals(upper)) {
                    profile = upper;
                }
            } else if ("kpis".equals(key)) {
                for (String token : val.split(",")) {
                    String code = token.trim().toUpperCase(Locale.ROOT);
                    if (!code.isEmpty() && !"UNKNOWN".equals(code)) {
                        codes.add(code);
                    }
                }
            } else if ("file".equals(key)) {
                file = val;
            } else if ("v".equals(key) || "version".equals(key)) {
                version = val;
            }
        }
        if (profile == null) return null;
        return new TemplateMetadata(profile, codes, file, version, trimmed);
    }

    /**
     * Read OOXML docProps/core.xml <cp:keywords> directly from the .xlsx zip bytes.
     * Returns null if not an xlsx zip or if no QA-IMS metadata tag is present.
     */
    public static TemplateMetadata readMetadata(byte[] xlsxBytes) {
        if (xlsxBytes == null || xlsxBytes.length < 4) return null;
        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(xlsxBytes))) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                if ("docProps/core.xml".equalsIgnoreCase(entry.getName())) {
                    ByteArrayOutputStream bos = new ByteArrayOutputStream();
                    byte[] buf = new byte[4096];
                    int len;
                    while ((len = zis.read(buf)) > 0) {
                        bos.write(buf, 0, len);
                    }
                    String xml = bos.toString(StandardCharsets.UTF_8);
                    Matcher m = KEYWORDS_TAG_PATTERN.matcher(xml);
                    if (m.find()) {
                        return parseMetadataTag(unescapeXml(m.group(1)));
                    }
                    return null;
                }
            }
        } catch (Exception ignored) {
            return null;
        }
        return null;
    }

    /**
     * Validate an uploaded workbook's embedded template metadata against expected KPI code and profile.
     *
     * @param xlsxBytes           raw bytes of the uploaded Excel file
     * @param expectedKpiCode     expected KPI code (e.g. "K6.03"), or null to skip KPI check
     * @param expectedProfile     "SHORT" or "LONG" (or null to skip profile check)
     * @param enforceProfileMatch true for dual-form / combined KPIs where SHORT vs LONG differs structurally
     * @return null if valid (including unstamped legacy workbooks), or a Vietnamese error message if invalid
     */
    public static String validateUploadedTemplate(
            byte[] xlsxBytes,
            String expectedKpiCode,
            String expectedProfile,
            boolean enforceProfileMatch) {

        TemplateMetadata meta = readMetadata(xlsxBytes);
        if (meta == null) {
            // Legacy / unstamped workbook: allow for backward compatibility
            return null;
        }

        if (expectedKpiCode != null && !expectedKpiCode.trim().isEmpty() && !meta.kpiCodes.isEmpty()) {
            String normalizedCode = expectedKpiCode.trim().toUpperCase(Locale.ROOT);
            if (!meta.kpiCodes.contains(normalizedCode)) {
                return "Tệp Excel này thuộc mẫu của chỉ số " + String.join(", ", meta.kpiCodes)
                        + ", không khớp với chỉ số " + normalizedCode
                        + " đang tải lên. Vui lòng tải đúng tệp mẫu.";
            }
        }

        if (enforceProfileMatch && expectedProfile != null && !expectedProfile.trim().isEmpty()) {
            String expected = normalizeProfile(expectedProfile);
            if (!expected.equals(meta.profile)) {
                String actualLabel = PROFILE_SHORT.equals(meta.profile)
                        ? "biểu mẫu trên QA-Dashboard"
                        : "biểu mẫu trên QA-IMS";
                String expectedLabel = PROFILE_SHORT.equals(expected)
                        ? "biểu mẫu trên QA-Dashboard"
                        : "biểu mẫu trên QA-IMS";
                return "Tệp tải lên là " + actualLabel
                        + ", không khớp với chế độ nhập liệu của API (" + expectedLabel
                        + "). Vui lòng tải lại đúng tệp mẫu trên màn hình tương ứng.";
            }
        }

        return null;
    }

    /**
     * Load a template from canonical profile-scoped directories first
     * (`.../templates/{short|long}/{canonicalFilename}`), falling back to legacy flat directories.
     */
    public static byte[] loadCanonicalTemplate(String canonicalFilename, String profile, String legacyFallbackFilename) {
        String subdir = profileSubdir(profile);
        List<String> candidates = new ArrayList<>();

        for (String root : TEMPLATE_ROOT_CANDIDATES) {
            candidates.add(root + "/" + subdir + "/" + canonicalFilename);
        }
        if (legacyFallbackFilename != null && !legacyFallbackFilename.isEmpty()) {
            for (String root : TEMPLATE_ROOT_CANDIDATES) {
                candidates.add(root + "/" + legacyFallbackFilename);
            }
        }
        for (String root : TEMPLATE_ROOT_CANDIDATES) {
            candidates.add(root + "/" + canonicalFilename);
        }

        for (String candidate : candidates) {
            try {
                File f = new File(candidate);
                if (f.exists() && f.isFile() && f.canRead()) {
                    return Files.readAllBytes(Paths.get(candidate));
                }
            } catch (Exception ignored) {
                // try next candidate
            }
        }
        return null;
    }

    /**
     * Ensure dynamically generated .xlsx bytes carry QA-IMS metadata in docProps/core.xml.
     */
    public static byte[] stampKeywordsIfMissing(byte[] xlsxBytes, String profile, String kpiCodesCsv, String filename) {
        if (xlsxBytes == null || xlsxBytes.length < 4) return xlsxBytes;
        if (readMetadata(xlsxBytes) != null) return xlsxBytes;

        String normalizedProfile = normalizeProfile(profile);
        String codes = (kpiCodesCsv != null && !kpiCodesCsv.trim().isEmpty())
                ? kpiCodesCsv.trim().toUpperCase(Locale.ROOT)
                : "UNKNOWN";
        String tag = TAG_PREFIX + ";profile=" + normalizedProfile
                + ";kpis=" + codes
                + ";file=" + (filename != null ? filename : "")
                + ";v=2";
        String escapedTag = escapeXml(tag);

        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(xlsxBytes));
             ByteArrayOutputStream out = new ByteArrayOutputStream();
             ZipOutputStream zos = new ZipOutputStream(out)) {

            ZipEntry entry;
            boolean foundCore = false;
            byte[] buf = new byte[4096];

            while ((entry = zis.getNextEntry()) != null) {
                ByteArrayOutputStream entryBuf = new ByteArrayOutputStream();
                int len;
                while ((len = zis.read(buf)) > 0) {
                    entryBuf.write(buf, 0, len);
                }

                ZipEntry newEntry = new ZipEntry(entry.getName());
                zos.putNextEntry(newEntry);

                if ("docProps/core.xml".equalsIgnoreCase(entry.getName())) {
                    foundCore = true;
                    String xml = entryBuf.toString(StandardCharsets.UTF_8);
                    String updated = injectKeywords(xml, escapedTag);
                    zos.write(updated.getBytes(StandardCharsets.UTF_8));
                } else {
                    zos.write(entryBuf.toByteArray());
                }
                zos.closeEntry();
            }

            if (!foundCore) {
                return xlsxBytes; // keep untouched if archive lacked core.xml
            }
            zos.finish();
            return out.toByteArray();
        } catch (Exception ignored) {
            return xlsxBytes;
        }
    }

    private static String injectKeywords(String xml, String escapedTag) {
        if (KEYWORDS_TAG_PATTERN.matcher(xml).find()) {
            return KEYWORDS_TAG_PATTERN.matcher(xml)
                    .replaceFirst("<cp:keywords>" + Matcher.quoteReplacement(escapedTag) + "</cp:keywords>");
        }
        if (SELF_CLOSING_KEYWORDS_PATTERN.matcher(xml).find()) {
            return SELF_CLOSING_KEYWORDS_PATTERN.matcher(xml)
                    .replaceFirst("<cp:keywords>" + Matcher.quoteReplacement(escapedTag) + "</cp:keywords>");
        }
        if (xml.contains("</cp:coreProperties>")) {
            return xml.replace("</cp:coreProperties>", "<cp:keywords>" + escapedTag + "</cp:keywords></cp:coreProperties>");
        }
        return xml;
    }

    /**
     * Clear OOXML cell content/type attributes before overwriting an Apache POI cell.
     * Prevents illegal XML (e.g. {@code <c t="s"><v>0</v><is>...</is></c>} or
     * {@code <c t="inlineStr"><v>...</v></c>}) when modifying openpyxl-generated inlineStr cells.
     */
    public static void clearCellXmlBeforeWrite(Cell cell) {
        if (cell instanceof XSSFCell xssfCell) {
            var ct = xssfCell.getCTCell();
            if (ct.isSetIs()) ct.unsetIs();
            if (ct.isSetV()) ct.unsetV();
            if (ct.isSetT()) ct.unsetT();
        }
    }

    public static void setCellStringSafely(Cell cell, String value) {
        if (cell == null) return;
        clearCellXmlBeforeWrite(cell);
        cell.setCellValue(value);
    }

    public static void setCellNumericSafely(Cell cell, double value) {
        if (cell == null) return;
        clearCellXmlBeforeWrite(cell);
        cell.setCellValue(value);
    }

    public static void setCellBlankSafely(Cell cell) {
        if (cell == null) return;
        clearCellXmlBeforeWrite(cell);
        cell.setBlank();
    }

    private static String escapeXml(String s) {
        return s.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&apos;");
    }

    private static String unescapeXml(String s) {
        return s.replace("&amp;", "&")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&apos;", "'");
    }
}
