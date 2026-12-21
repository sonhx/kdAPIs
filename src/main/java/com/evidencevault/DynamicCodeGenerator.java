package com.evidencevault;

import java.util.Collection;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class DynamicCodeGenerator {

    private DynamicCodeGenerator() {}

    public static String detectPattern(String standardAbbr, String standardName) {
        String combined = ((standardAbbr != null ? standardAbbr : "") + " " + (standardName != null ? standardName : ""))
                .toUpperCase(Locale.ROOT);
        if (combined.contains("AUN")) return "AUN_QA";
        if (combined.contains("ASIIN")) return "ASIIN";
        if (combined.contains("QAA")) return "QAA";
        return "MOET";
    }

    private static final Pattern VALID_CODE_PATTERN =
            Pattern.compile("^[A-Za-z0-9](?:[A-Za-z0-9._-]*[A-Za-z0-9])?$");
    private static final Pattern WHITESPACE_PATTERN = Pattern.compile("\\s");

    /**
     * Validates a cycle display code without trimming it first.
     * Returns null when valid, or a Vietnamese error message when invalid.
     */
    public static String validateDisplayCode(String rawCode) {
        if (rawCode == null || rawCode.isEmpty()) {
            return "Vui lòng nhập mã minh chứng hiển thị cho đợt kiểm định";
        }
        if (WHITESPACE_PATTERN.matcher(rawCode).find()) {
            return "Mã minh chứng không được chứa khoảng trắng (bao gồm khoảng trắng đầu, cuối hoặc ở giữa)";
        }
        if (rawCode.length() > 50) {
            return "Mã minh chứng hiển thị tối đa 50 ký tự để tương thích với MOET";
        }
        if (rawCode.contains("..") || !VALID_CODE_PATTERN.matcher(rawCode).matches()) {
            return "Mã minh chứng chỉ được gồm chữ cái không dấu (A-Z, a-z), chữ số (0-9) và các ký tự '.', '-', '_'; không bắt đầu/kết thúc bằng ký tự đặc biệt và không chứa '..'";
        }
        return null;
    }

    public static String suggestNextCode(String pattern, String fIndex, String fFIndex, Collection<String> existingCodes) {
        String normPattern = pattern != null ? pattern.trim().toUpperCase(Locale.ROOT) : "MOET";
        Set<String> used = new HashSet<>();
        if (existingCodes != null) {
            for (String code : existingCodes) {
                if (code != null && !code.isBlank()) {
                    used.add(code.trim().toUpperCase(Locale.ROOT));
                }
            }
        }

        switch (normPattern) {
            case "AUN_QA": {
                String base = normalizeIndexForAun(fIndex, fFIndex);
                String prefix = "Exhibit-" + base + ".";
                int next = findMaxTrailingInt(existingCodes, "^EXHIBIT[\\s_-]+" + Pattern.quote(base) + "\\.(\\d+)$") + 1;
                String candidate = prefix + next;
                while (used.contains(candidate.toUpperCase(Locale.ROOT))) {
                    next++;
                    candidate = prefix + next;
                }
                return candidate;
            }
            case "ASIIN": {
                int next = findMaxTrailingInt(existingCodes, "^APPENDIX[\\s_-]+(\\d+)$") + 1;
                String candidate = "Appendix-" + next;
                while (used.contains(candidate.toUpperCase(Locale.ROOT))) {
                    next++;
                    candidate = "Appendix-" + next;
                }
                return candidate;
            }
            case "QAA": {
                int next = findMaxTrailingInt(existingCodes, "^EV(\\d+)$") + 1;
                String candidate = String.format("EV%02d", next);
                while (used.contains(candidate.toUpperCase(Locale.ROOT))) {
                    next++;
                    candidate = String.format("EV%02d", next);
                }
                return candidate;
            }
            case "MOET":
            default: {
                String baseMoet = normalizeMoetPrefix(fIndex, fFIndex);
                String prefix = baseMoet + ".";
                int next = findMaxTrailingInt(existingCodes, "^" + Pattern.quote(baseMoet) + "\\.(\\d+)$") + 1;
                String candidate = prefix + String.format("%02d", next);
                while (used.contains(candidate.toUpperCase(Locale.ROOT))) {
                    next++;
                    candidate = prefix + String.format("%02d", next);
                }
                return candidate;
            }
        }
    }

    public static String extractTieuChuan(String displayCode, String fIndex) {
        if (displayCode != null) {
            String trimmed = displayCode.trim();
            if (trimmed.matches("^H\\d+\\..*")) {
                return trimmed.substring(0, trimmed.indexOf('.'));
            }
        }
        if (fIndex != null && !fIndex.isBlank()) {
            String first = fIndex.contains(".") ? fIndex.substring(0, fIndex.indexOf('.')) : fIndex;
            first = first.trim();
            if (first.matches("^\\d+$")) {
                return "H" + first;
            }
        }
        return "";
    }

    public static String extractTieuChi(String displayCode, String fIndex, String fFIndex) {
        if (fFIndex != null && fFIndex.matches("^\\d{2}\\.\\d{2}.*")) {
            String[] parts = fFIndex.split("\\.");
            return parts[0] + "." + parts[1];
        }
        if (fIndex != null && fIndex.matches("^\\d+\\.\\d+.*")) {
            String[] parts = fIndex.split("\\.");
            return pad2(parts[0]) + "." + pad2(parts[1]);
        }
        if (displayCode != null) {
            String trimmed = displayCode.trim();
            if (trimmed.matches("^H\\d+\\.\\d{2}\\.\\d{2}.*")) {
                String[] parts = trimmed.split("\\.");
                return parts[1] + "." + parts[2];
            }
        }
        return "";
    }

    private static String normalizeIndexForAun(String fIndex, String fFIndex) {
        if (fIndex != null && !fIndex.isBlank()) {
            return fIndex.trim();
        }
        if (fFIndex != null && !fFIndex.isBlank()) {
            String[] parts = fFIndex.trim().split("\\.");
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < parts.length; i++) {
                if (i > 0) sb.append('.');
                try {
                    sb.append(Integer.parseInt(parts[i]));
                } catch (NumberFormatException e) {
                    sb.append(parts[i]);
                }
            }
            return sb.toString();
        }
        return "1.1";
    }

    private static String normalizeMoetPrefix(String fIndex, String fFIndex) {
        if (fFIndex != null && !fFIndex.isBlank()) {
            String clean = fFIndex.trim();
            String[] parts = clean.split("\\.");
            String tcNum = "1";
            try {
                tcNum = String.valueOf(Integer.parseInt(parts[0]));
            } catch (NumberFormatException ignored) {}
            if (parts.length >= 2) {
                return "H" + tcNum + "." + pad2(parts[0]) + "." + pad2(parts[1]);
            }
            return "H" + tcNum + "." + pad2(parts[0]) + ".01";
        }
        if (fIndex != null && !fIndex.isBlank()) {
            String[] parts = fIndex.trim().split("\\.");
            String tcNum = parts[0].replaceAll("\\D+", "");
            if (tcNum.isEmpty()) tcNum = "1";
            if (parts.length >= 2) {
                return "H" + tcNum + "." + pad2(parts[0]) + "." + pad2(parts[1]);
            }
            return "H" + tcNum + "." + pad2(parts[0]) + ".01";
        }
        return "H1.01.01";
    }

    private static String pad2(String raw) {
        String digits = raw != null ? raw.replaceAll("\\D+", "") : "";
        if (digits.isEmpty()) return "01";
        try {
            return String.format("%02d", Integer.parseInt(digits));
        } catch (NumberFormatException e) {
            return digits;
        }
    }

    private static int findMaxTrailingInt(Collection<String> codes, String regex) {
        if (codes == null || codes.isEmpty()) return 0;
        Pattern p = Pattern.compile(regex, Pattern.CASE_INSENSITIVE);
        int max = 0;
        for (String c : codes) {
            if (c == null) continue;
            Matcher m = p.matcher(c.trim());
            if (m.matches()) {
                try {
                    int n = Integer.parseInt(m.group(1));
                    if (n > max) max = n;
                } catch (NumberFormatException ignored) {}
            }
        }
        return max;
    }
}
