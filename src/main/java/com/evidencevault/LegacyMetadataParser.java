package com.evidencevault;

import java.text.Normalizer;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure, stateless parser and heuristic mapper for legacy accreditation proofs
 * in kiemdinh.dbo.TBL_MINHCHUNG.
 *
 * All Vietnamese string comparisons normalize to NFC because dbo.orgs.ten
 * contains decomposed NFD strings (e.g. "Trung tâm Dịch vụ").
 */
public final class LegacyMetadataParser {

    public static final String POLICY_SMART_DEFAULT = "SMART_DEFAULT";
    public static final String POLICY_ALL_DEPT_ONLY = "ALL_DEPT_ONLY";
    public static final String POLICY_ALL_INTERNAL_TTKT = "ALL_INTERNAL_TTKT";
    public static final String POLICY_ALL_INSTITUTE_PUBLIC = "ALL_INSTITUTE_PUBLIC";

    private static final LocalDate EXCEL_EPOCH = LocalDate.of(1899, 12, 30);

    private static final Pattern EXCEL_SERIAL_PATTERN = Pattern.compile("^(\\d{5})$");

    private static final Pattern DOC_AND_DATE_PATTERN = Pattern.compile(
        "(?:[Ss]ố\\s*:?\\s*)?([0-9A-Za-zÀ-ỹ._-]+/[0-9A-Za-zÀ-ỹ._-]+)\\s*,?\\s*(?:[Nn]gày\\s*)?(\\d{1,2})[/.-](\\d{1,2})[/.-](\\d{4})"
    );

    private static final Pattern STANDALONE_DMY_PATTERN = Pattern.compile(
        "^\\D*(\\d{1,2})/(\\d{1,2})/(\\d{4})\\D*$"
    );

    private static final Pattern STANDALONE_ISO_PATTERN = Pattern.compile(
        "^(\\d{4})-(\\d{2})-(\\d{2})$"
    );

    private static final Pattern STANDALONE_DOC_NUM_PATTERN = Pattern.compile(
        "^(?:[Ss]ố\\s*:?\\s*)?([0-9]{1,5}/[A-Za-zÀ-ỹ0-9_-]{2,30})$"
    );

    private static final Pattern FILENAME_CODE_PATTERN = Pattern.compile(
        "^([A-Za-z0-9][A-Za-z0-9._-]{2,49})(?:_|\\s+-\\s+|\\s+)"
    );

    private static final Pattern WHITESPACE_PATTERN = Pattern.compile("\\s+");

    private LegacyMetadataParser() {}

    public static final class ParsedDocMeta {
        public final String docNumber;
        public final String issueDateIso;
        public final String note;

        public ParsedDocMeta(String docNumber, String issueDateIso, String note) {
            this.docNumber = docNumber;
            this.issueDateIso = issueDateIso;
            this.note = note;
        }
    }

    public static final class OrgRecord {
        public final String id;
        public final String name;
        public final String code;
        public final String shortName;

        public OrgRecord(String id, String name, String code, String shortName) {
            this.id = id != null ? id.trim() : "";
            this.name = normalizeNfc(name);
            this.code = normalizeNfc(code);
            this.shortName = normalizeNfc(shortName);
        }
    }

    public static final class OrgMatch {
        public final String orgId;
        public final String orgName;
        public final boolean matched;

        public OrgMatch(String orgId, String orgName, boolean matched) {
            this.orgId = orgId;
            this.orgName = orgName;
            this.matched = matched;
        }
    }

    public static String normalizeNfc(String input) {
        if (input == null) return "";
        String cleaned = input.replace('\u00A0', ' ');
        return Normalizer.normalize(cleaned, Normalizer.Form.NFC).trim();
    }

    private static String normalizeLower(String input) {
        if (input == null) return "";
        return WHITESPACE_PATTERN.matcher(normalizeNfc(input).toLowerCase(Locale.ROOT)).replaceAll(" ");
    }

    public static ParsedDocMeta parseSoNgayThang(String raw) {
        String s = normalizeNfc(raw);
        if (s.isEmpty()) {
            return new ParsedDocMeta(null, null, null);
        }

        // 1. Excel serial date (e.g. 42583 -> 2016-08-01)
        Matcher excelMatcher = EXCEL_SERIAL_PATTERN.matcher(s);
        if (excelMatcher.matches()) {
            int serial = Integer.parseInt(excelMatcher.group(1));
            if (serial >= 35000 && serial <= 60000) {
                LocalDate date = EXCEL_EPOCH.plusDays(serial);
                return new ParsedDocMeta(null, date.toString(), null);
            }
        }

        // 2. Official doc number + date (e.g. "42/NQ-HV ngày 25/11/2021", "2066/QĐ-HV, ngày 30/12/2022")
        Matcher docDateMatcher = DOC_AND_DATE_PATTERN.matcher(s);
        if (docDateMatcher.find()) {
            String docNum = docDateMatcher.group(1).trim();
            int day = Integer.parseInt(docDateMatcher.group(2));
            int month = Integer.parseInt(docDateMatcher.group(3));
            int year = Integer.parseInt(docDateMatcher.group(4));
            String iso = toValidIsoDate(year, month, day);
            if (iso != null) {
                return new ParsedDocMeta(docNum, iso, null);
            }
            return new ParsedDocMeta(docNum, null, s);
        }

        // 3. Standalone ISO date
        Matcher isoMatcher = STANDALONE_ISO_PATTERN.matcher(s);
        if (isoMatcher.matches()) {
            int year = Integer.parseInt(isoMatcher.group(1));
            int month = Integer.parseInt(isoMatcher.group(2));
            int day = Integer.parseInt(isoMatcher.group(3));
            String iso = toValidIsoDate(year, month, day);
            if (iso != null) {
                return new ParsedDocMeta(null, iso, null);
            }
        }

        // 4. Standalone dd/MM/yyyy date
        Matcher dmyMatcher = STANDALONE_DMY_PATTERN.matcher(s);
        if (dmyMatcher.matches()) {
            int day = Integer.parseInt(dmyMatcher.group(1));
            int month = Integer.parseInt(dmyMatcher.group(2));
            int year = Integer.parseInt(dmyMatcher.group(3));
            String iso = toValidIsoDate(year, month, day);
            if (iso != null) {
                return new ParsedDocMeta(null, iso, null);
            }
        }

        // 5. Standalone official doc number (e.g. "256/QĐ-HV")
        Matcher docOnlyMatcher = STANDALONE_DOC_NUM_PATTERN.matcher(s);
        if (docOnlyMatcher.matches()) {
            return new ParsedDocMeta(docOnlyMatcher.group(1).trim(), null, null);
        }

        // 6. Free text / period (e.g. "2017-2022", "Năm 2020", "Bản mô tả PM")
        return new ParsedDocMeta(null, null, s);
    }

    private static String toValidIsoDate(int year, int month, int day) {
        if (year < 1990 || year > 2100) return null;
        try {
            return LocalDate.of(year, month, day).toString();
        } catch (DateTimeException e) {
            return null;
        }
    }

    public static String resolveLegacyDisplayCode(String maMc, String maMcChung, String path, String fallbackCode) {
        String c1 = normalizeNfc(maMc);
        if (!c1.isEmpty()) {
            return truncate(c1, 50);
        }
        String c2 = normalizeNfc(maMcChung);
        if (!c2.isEmpty()) {
            return truncate(c2, 50);
        }
        String p = normalizeNfc(path);
        if (!p.isEmpty()) {
            int lastSlash = Math.max(p.lastIndexOf('/'), p.lastIndexOf('\\'));
            String filename = lastSlash >= 0 ? p.substring(lastSlash + 1) : p;
            int dotIdx = filename.lastIndexOf('.');
            String stem = (dotIdx > 0) ? filename.substring(0, dotIdx) : filename;
            Matcher m = FILENAME_CODE_PATTERN.matcher(stem);
            if (m.find()) {
                String extracted = m.group(1).trim();
                // Avoid returning pure words without dots/hyphens/digits
                if (extracted.contains(".") || extracted.contains("-") || extracted.matches(".*[0-9].*")) {
                    return truncate(extracted, 50);
                }
            }
        }
        String fb = normalizeNfc(fallbackCode);
        return truncate(fb.isEmpty() ? "LEGACY" : fb, 50);
    }

    public static String inferCategoryCode(String titleVi, String docNumber, String path) {
        String title = normalizeLower(titleVi);
        String doc = normalizeLower(docNumber);
        String combined = title + " " + doc;

        if (containsAny(combined,
                "quy chế", "quy định", "nghị quyết", "quyết định", "luật ", "thông tư", "nghị định",
                "/qđ-", "/qd-", "/nq-", "/tt-", "/nđ-", "/nd-")) {
            return "QUY_DINH";
        }
        if (containsAny(combined,
                "quy trình", "hướng dẫn", "sop", "sổ tay", "/hd-")) {
            return "QUY_TRINH";
        }
        if (containsAny(combined,
                "khảo sát", "phiếu lấy ý kiến", "phản hồi", "ý kiến nhận xét", "hài lòng")) {
            return "KHAO_SAT";
        }
        if (containsAny(combined,
                "chương trình giáo dục", "chương trình đào tạo", "đề cương", "chuẩn đầu ra", "ctđt", "khung chương trình")) {
            return "CHUONG_TRINH";
        }
        if (containsAny(combined,
                "giảng viên", "nhân sự", "phân công giảng dạy", "lý lịch", "tuyển dụng", "bổ nhiệm", "tập huấn", "bồi dưỡng", "cán bộ")) {
            return "NHAN_SU";
        }
        if (containsAny(combined,
                "cơ sở vật chất", "phòng máy", "thí nghiệm", "thư viện", "phần mềm", "edusoft", "slink", "hạ tầng", "trang thiết bị")) {
            return "CSVC";
        }
        if (containsAny(combined,
                "báo cáo", "tổng kết", "biên bản", "thống kê", "kế hoạch", "tự đánh giá", "/bc-", "/kh-", "/bb-")) {
            return "BAO_CAO";
        }
        String fileLower = normalizeLower(path);
        if (containsAny(fileLower, "quy_dinh", "quy dinh", "quyet dinh", "nghi quyet")) {
            return "QUY_DINH";
        }
        if (containsAny(fileLower, "bao_cao", "bao cao", "bien ban")) {
            return "BAO_CAO";
        }
        return "KHAC";
    }

    public static String inferVisibilityScope(String noiBanHanh, String doituongKd, String titleVi, String policy) {
        String normPolicy = policy != null ? policy.trim().toUpperCase(Locale.ROOT) : POLICY_SMART_DEFAULT;
        if (POLICY_ALL_INTERNAL_TTKT.equals(normPolicy)) {
            return EvidenceVaultAuthHelper.SCOPE_TTKT;
        }
        if (POLICY_ALL_INSTITUTE_PUBLIC.equals(normPolicy)) {
            return EvidenceVaultAuthHelper.SCOPE_PUBLIC;
        }

        String issuer = normalizeLower(noiBanHanh);
        String title = normalizeLower(titleVi);
        boolean isTtktIssuer = isTtktIssuerText(issuer);

        if (POLICY_ALL_DEPT_ONLY.equals(normPolicy)) {
            return isTtktIssuer ? EvidenceVaultAuthHelper.SCOPE_TTKT : EvidenceVaultAuthHelper.SCOPE_DEPT;
        }

        // SMART_DEFAULT
        if (isTtktIssuer) {
            return EvidenceVaultAuthHelper.SCOPE_TTKT;
        }
        if (containsAny(title,
                "lương", "tài chính", "thu chi", "ngân sách", "kỷ luật",
                "khiếu nại", "thanh tra", "kiểm toán", "hợp đồng lao động")) {
            return EvidenceVaultAuthHelper.SCOPE_TTKT;
        }
        if (containsAny(issuer,
                "học viện", "hội đồng học viện", "hvcs", "bộ gd", "bộ giáo dục",
                "quốc hội", "chính phủ", "thủ tướng", "bộ tt", "bộ thông tin")) {
            return EvidenceVaultAuthHelper.SCOPE_PUBLIC;
        }
        return EvidenceVaultAuthHelper.SCOPE_DEPT;
    }

    private static boolean isTtktIssuerText(String lowerIssuer) {
        return containsAny(lowerIssuer, "tt. kt", "tt kt", "ttkt", "khảo thí", "khao thi", "đbcl", "đảm bảo chất lượng");
    }

    public static OrgMatch matchOwnerOrg(String noiBanHanh, List<OrgRecord> orgs) {
        String raw = normalizeNfc(noiBanHanh);
        if (raw.isEmpty()) {
            return new OrgMatch(null, "", false);
        }
        if (orgs == null || orgs.isEmpty()) {
            return new OrgMatch(null, raw, false);
        }

        String expanded = expandAbbreviations(normalizeLower(raw));
        String rawLower = normalizeLower(raw);

        // 1. Exact abbreviation / code match
        for (OrgRecord org : orgs) {
            if (org.id.isEmpty()) continue;
            String codeLower = normalizeLower(org.code);
            String shortLower = normalizeLower(org.shortName);
            if ((!codeLower.isEmpty() && (codeLower.equals(rawLower) || codeLower.equals(expanded)))
                    || (!shortLower.isEmpty() && (shortLower.equals(rawLower) || shortLower.equals(expanded)))) {
                return new OrgMatch(org.id, org.name, true);
            }
        }

        // 2. Exact name match (NFC normalized)
        for (OrgRecord org : orgs) {
            if (org.id.isEmpty() || org.name.isEmpty()) continue;
            String orgLower = normalizeLower(org.name);
            if (orgLower.equals(rawLower) || orgLower.equals(expanded)) {
                return new OrgMatch(org.id, org.name, true);
            }
        }

        // 3. Longest substring match (avoid overly short accidental matches)
        OrgRecord best = null;
        int bestLen = 0;
        for (OrgRecord org : orgs) {
            if (org.id.isEmpty() || org.name.isEmpty()) continue;
            String orgLower = normalizeLower(org.name);
            if (orgLower.length() < 5) continue;

            if (expanded.length() >= 5 && (orgLower.contains(expanded) || expanded.contains(orgLower))) {
                int matchLen = Math.min(orgLower.length(), expanded.length());
                if (matchLen > bestLen) {
                    bestLen = matchLen;
                    best = org;
                }
            } else if (rawLower.length() >= 5 && (orgLower.contains(rawLower) || rawLower.contains(orgLower))) {
                int matchLen = Math.min(orgLower.length(), rawLower.length());
                if (matchLen > bestLen) {
                    bestLen = matchLen;
                    best = org;
                }
            }
        }

        if (best != null) {
            return new OrgMatch(best.id, best.name, true);
        }
        return new OrgMatch(null, raw, false);
    }

    static String expandAbbreviations(String lower) {
        String s = " " + lower + " ";
        s = s.replace("vphv", "văn phòng học viện");
        s = s.replace("p. ", "phòng ");
        s = s.replace("k. ", "khoa ");
        s = s.replace("tt. ", "trung tâm ");
        s = s.replace(" tt ", " trung tâm ");
        s = s.replace("qtkd", "quản trị kinh doanh");
        s = s.replace("tckt", "tài chính kế toán");
        s = s.replace("attt", "an toàn thông tin");
        s = s.replace("đpt", "đa phương tiện");
        s = s.replace("dpt", "đa phương tiện");
        s = s.replace("cntt", "công nghệ thông tin");
        s = s.replace("đtvt", "điện tử viễn thông");
        s = s.replace("tccb-lđ", "tổ chức cán bộ lao động");
        s = s.replace("tccb", "tổ chức cán bộ");
        s = s.replace("ct&ctsv", "chính trị và công tác sinh viên");
        s = s.replace("kt &đbclgd", "khảo thí và đảm bảo chất lượng giáo dục");
        s = s.replace("kt&đbclgd", "khảo thí và đảm bảo chất lượng giáo dục");
        s = s.replace("kt&đbcl", "khảo thí và đảm bảo chất lượng");
        return WHITESPACE_PATTERN.matcher(s.trim()).replaceAll(" ");
    }

    private static boolean containsAny(String haystack, String... needles) {
        for (String n : needles) {
            if (haystack.contains(n)) return true;
        }
        return false;
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max);
    }
}
