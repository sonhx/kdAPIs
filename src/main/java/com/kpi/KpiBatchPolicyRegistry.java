package com.kpi;

import java.util.*;

/**
 * Central Accumulation Policy Registry for all KPIs across ADMIN_SHORT and DEPT_LONG profiles.
 *
 * Explicitly declares how multiple uploaded batches in the same reporting period are combined
 * so mathematically invalid accumulations (such as summing unweighted 1-5 satisfaction scores
 * or snapshot maturity checklists) are prevented at both backend and frontend layers.
 */
public final class KpiBatchPolicyRegistry {

    public enum AccumulationPolicy {
        /** Pure additive counts: sum(count_i) */
        ADDITIVE_COUNT,
        /** Ratio KPIs: (sum(num_i) / sum(den_i)) * 100, or shared denominator when flagged */
        ADDITIVE_RATIO,
        /** Average ratio KPIs (non-percentage, e.g. G2.05 papers/lecturer): sum(num_i) / sum(den_i) */
        ADDITIVE_AVG_RATIO,
        /** Long-form roster/detail tables: union active batch_ids with duplicate natural-key detection */
        ROSTER_UNION,
        /** Score KPIs (1-5): weighted mean sum(score_i * n_i) / sum(n_i) ONLY when sample_size > 0; else REPLACE_ONLY */
        WEIGHTED_SCORE,
        /** KPIs with dedicated multi-slot/multi-dept workflows (G2.04 per-faculty, T1.03/T1.04 2-batch) */
        DEDICATED_MULTI_SLOT,
        /** Snapshot/checklist KPIs that cannot be summed across fractions */
        REPLACE_ONLY
    }

    private static final Set<String> ROSTER_LONG_KPIS = Set.of(
            "N3.01", "N3.07", "G2.02", "G2.07", "T1.06", "T1.10", "T1.01",
            "C5.01", "C5.02", "C5.03", "C5.04",
            "K6.03", "K6.04", "K6.05",
            "D8.01", "D8.05", "D8.07", "D8.08"
    );

    private static final Set<String> DEDICATED_MULTI_SLOT_KPIS = Set.of(
            "G2.04", "T1.03", "T1.04"
    );

    private static final Set<String> REPLACE_ONLY_KPIS = Set.of(
            "D8.06", "K6.01", "K6.02"
    );

    private static final Set<String> SCORE_KPIS = Set.of(
            "T1.07", "G2.09", "H4.02", "H4.03", "H4.04", "H4.05", "C5.05", "Q7.04"
    );

    private static final Set<String> COUNT_KPIS = Set.of(
            "N3.01", "N3.07", "C5.01", "C5.04", "K6.04"
    );

    private static final Set<String> AVG_RATIO_KPIS = Set.of(
            "G2.05", "G2.10", "Q7.01"
    );

    private KpiBatchPolicyRegistry() {
    }

    public static AccumulationPolicy getPolicy(String rawKpiCode, String rawInputProfile) {
        String code = normalizeCode(rawKpiCode);
        boolean isDeptLong = isDeptLongProfile(rawInputProfile);

        if (DEDICATED_MULTI_SLOT_KPIS.contains(code) && (isDeptLong || !"G2.04".equals(code))) {
            return AccumulationPolicy.DEDICATED_MULTI_SLOT;
        }
        if (REPLACE_ONLY_KPIS.contains(code)) {
            return AccumulationPolicy.REPLACE_ONLY;
        }
        if (isDeptLong && ROSTER_LONG_KPIS.contains(code)) {
            return AccumulationPolicy.ROSTER_UNION;
        }
        if (SCORE_KPIS.contains(code)) {
            return AccumulationPolicy.WEIGHTED_SCORE;
        }
        if (COUNT_KPIS.contains(code)) {
            return AccumulationPolicy.ADDITIVE_COUNT;
        }
        if (AVG_RATIO_KPIS.contains(code)) {
            return AccumulationPolicy.ADDITIVE_AVG_RATIO;
        }
        // Fallback: check KpiShortFormController spec shape if registered
        KpiShortFormController.ShortKpiSpec spec = KpiShortFormController.resolveSpec(code);
        if (spec != null) {
            switch (spec.shape) {
                case COUNT:
                    return AccumulationPolicy.ADDITIVE_COUNT;
                case AVG_RATIO:
                    return AccumulationPolicy.ADDITIVE_AVG_RATIO;
                case SCORE:
                    return AccumulationPolicy.WEIGHTED_SCORE;
                case RATIO:
                default:
                    return AccumulationPolicy.ADDITIVE_RATIO;
            }
        }
        return AccumulationPolicy.ADDITIVE_RATIO;
    }

    /**
     * Whether APPEND (accumulate) mode is allowed for the given KPI, profile, and optional sample size.
     */
    public static boolean isAppendAllowed(String rawKpiCode, String rawInputProfile, boolean hasSampleSize) {
        AccumulationPolicy policy = getPolicy(rawKpiCode, rawInputProfile);
        if (policy == AccumulationPolicy.REPLACE_ONLY) {
            return false;
        }
        if (policy == AccumulationPolicy.WEIGHTED_SCORE) {
            return hasSampleSize;
        }
        return true;
    }

    public static String getAppendDisabledReason(AccumulationPolicy policy) {
        if (policy == AccumulationPolicy.REPLACE_ONLY) {
            return "Chỉ số này là trạng thái/bảng kiểm toàn cục, không hỗ trợ cộng dồn theo đợt. Vui lòng dùng chế độ Thay thế.";
        }
        if (policy == AccumulationPolicy.WEIGHTED_SCORE) {
            return "Chỉ số điểm trung bình (1–5) chỉ hỗ trợ cộng dồn khi khai báo kèm Số phiếu khảo sát (cỡ mẫu) để tính trung bình gia quyền. Nếu không có cỡ mẫu, vui lòng chọn chế độ Thay thế.";
        }
        return null;
    }

    public static String getPolicyLabelVi(AccumulationPolicy policy) {
        if (policy == null) return "Thay thế";
        switch (policy) {
            case ADDITIVE_COUNT:
                return "Cộng dồn tổng số lượng (Σ số lượng)";
            case ADDITIVE_RATIO:
                return "Cộng dồn tử số & mẫu số (Σ tử / Σ mẫu × 100%)";
            case ADDITIVE_AVG_RATIO:
                return "Cộng dồn tử số & mẫu số (Σ tử / Σ mẫu)";
            case ROSTER_UNION:
                return "Gộp danh sách chi tiết theo đợt (kiểm tra trùng mã)";
            case WEIGHTED_SCORE:
                return "Trung bình gia quyền theo số phiếu (chỉ cộng dồn khi có cỡ mẫu)";
            case DEDICATED_MULTI_SLOT:
                return "Nhập nhiều đợt/đơn vị chuyên biệt";
            case REPLACE_ONLY:
            default:
                return "Chỉ ghi đè / thay thế (không cộng dồn)";
        }
    }

    private static String normalizeCode(String raw) {
        if (raw == null) return "";
        String clean = raw.trim().toUpperCase(Locale.ROOT);
        if (clean.matches("^[A-Z]\\d\\d{2}$")) {
            return clean.substring(0, 2) + "." + clean.substring(2);
        }
        return clean;
    }

    private static boolean isDeptLongProfile(String rawProfile) {
        if (rawProfile == null) return false;
        String upper = rawProfile.trim().toUpperCase(Locale.ROOT);
        return "DEPT_LONG".equals(upper) || "DEPARTMENT_LONG".equals(upper) || "LONG".equals(upper);
    }
}
