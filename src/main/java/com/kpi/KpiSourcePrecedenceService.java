package com.kpi;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Types;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Source Precedence & Non-Destructive Override Protection Service (Phase 3).
 *
 * Manages clean separation between:
 *   - ADMIN_SHORT (qa-dashboard short-form summary overrides)
 *   - DEPT_LONG   (qa-ims department detailed/roster/combined submissions)
 *   - AUTO_SYNC   (automated synchronization jobs)
 *
 * Key safety guarantees:
 *  1. Conflict guard (HTTP 409): Admin short-form writes over an existing DEPT_LONG period
 *     require explicit `confirm_override=true`; Department long-form writes against a locked
 *     ADMIN_SHORT period are rejected until Admin unlocks/deletes the override.
 *  2. Non-destructive backup: Before Admin short-form overwrites a DEPT_LONG value on
 *     dbo.kpi_data_points, the department's value/notes/source are preserved in
 *     dept_long_backup_* columns (without deleting any per-KPI detail rows).
 *  3. Clean revert: Deleting the Admin short-form override automatically restores the
 *     backed-up DEPT_LONG value (or unlocks to AUTO_SYNC if no department backup exists).
 *  4. Full audit trail in dbo.kpi_input_mode_audit_log.
 */
@Service
public class KpiSourcePrecedenceService {

    private static final Logger log = LoggerFactory.getLogger(KpiSourcePrecedenceService.class);

    public static final String PROFILE_ADMIN_SHORT = "ADMIN_SHORT";
    public static final String PROFILE_DEPT_LONG = "DEPT_LONG";
    public static final String PROFILE_AUTO_SYNC = "AUTO_SYNC";

    @Autowired(required = false)
    private JdbcTemplate jdbcTemplate;

    public KpiSourcePrecedenceService() {
    }

    public KpiSourcePrecedenceService(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public static final class PeriodSourceStatus {
        public final Long dataId;
        public final String activeProfile;
        public final Double actualValue;
        public final String notes;
        public final String entrySource;
        public final boolean isAutoLocked;
        public final boolean hasDeptLongBackup;
        public final Double deptLongBackupValue;
        public final String deptLongBackupNotes;

        public PeriodSourceStatus(
                Long dataId,
                String activeProfile,
                Double actualValue,
                String notes,
                String entrySource,
                boolean isAutoLocked,
                boolean hasDeptLongBackup,
                Double deptLongBackupValue,
                String deptLongBackupNotes) {
            this.dataId = dataId;
            this.activeProfile = activeProfile;
            this.actualValue = actualValue;
            this.notes = notes;
            this.entrySource = entrySource;
            this.isAutoLocked = isAutoLocked;
            this.hasDeptLongBackup = hasDeptLongBackup;
            this.deptLongBackupValue = deptLongBackupValue;
            this.deptLongBackupNotes = deptLongBackupNotes;
        }
    }

    public static final class ConflictCheckResult {
        public final boolean conflict;
        public final String existingProfile;
        public final Double existingValue;
        public final String message;

        private ConflictCheckResult(boolean conflict, String existingProfile, Double existingValue, String message) {
            this.conflict = conflict;
            this.existingProfile = existingProfile;
            this.existingValue = existingValue;
            this.message = message;
        }

        public static ConflictCheckResult ok() {
            return new ConflictCheckResult(false, null, null, null);
        }

        public static ConflictCheckResult conflict(String existingProfile, Double existingValue, String message) {
            return new ConflictCheckResult(true, existingProfile, existingValue, message);
        }
    }

    public static final class SyncOutcome {
        public final boolean synced;
        public final boolean overrodeDeptLong;
        public final boolean restoredDeptLong;
        public final Double previousValue;
        public final Double restoredValue;
        public final String activeProfile;

        public SyncOutcome(
                boolean synced,
                boolean overrodeDeptLong,
                boolean restoredDeptLong,
                Double previousValue,
                Double restoredValue,
                String activeProfile) {
            this.synced = synced;
            this.overrodeDeptLong = overrodeDeptLong;
            this.restoredDeptLong = restoredDeptLong;
            this.previousValue = previousValue;
            this.restoredValue = restoredValue;
            this.activeProfile = activeProfile;
        }
    }

    public Integer resolveKpiId(String kpiCode) {
        if (jdbcTemplate == null || kpiCode == null || kpiCode.trim().isEmpty()) return null;
        try {
            return jdbcTemplate.queryForObject(
                    "SELECT TOP 1 kpi_id FROM dbo.kpi_definitions WHERE UPPER(kpi_code) = ?",
                    Integer.class,
                    kpiCode.trim().toUpperCase(Locale.ROOT)
            );
        } catch (Exception e) {
            return null;
        }
    }

    public Integer resolvePeriodId(String periodCode) {
        if (jdbcTemplate == null || periodCode == null || periodCode.trim().isEmpty()) return null;
        String clean = periodCode.trim();
        try {
            List<Map<String, Object>> exact = jdbcTemplate.queryForList(
                    "SELECT TOP 1 period_id FROM dbo.period_instances WHERE period_code = ? ORDER BY period_id DESC",
                    clean
            );
            if (!exact.isEmpty() && exact.get(0).get("period_id") != null) {
                return ((Number) exact.get(0).get("period_id")).intValue();
            }

            // Fallback match by canonical key label (e.g. "2025-2026" inside "SCHOOLYEAR_2025-2026")
            String key = KpiPeriodValidationHelper.canonicalKey(clean);
            String token = key.contains(":") ? key.substring(key.indexOf(':') + 1) : clean;
            if (!token.isEmpty()) {
                List<Map<String, Object>> fuzzy = jdbcTemplate.queryForList(
                        "SELECT TOP 1 period_id FROM dbo.period_instances WHERE period_code LIKE ? ORDER BY period_id DESC",
                        "%" + token.replace(":", "%") + "%"
                );
                if (!fuzzy.isEmpty() && fuzzy.get(0).get("period_id") != null) {
                    return ((Number) fuzzy.get(0).get("period_id")).intValue();
                }
            }
        } catch (Exception e) {
            log.debug("Could not resolve period_id for {}: {}", periodCode, e.getMessage());
        }
        return null;
    }

    public PeriodSourceStatus getPeriodSourceStatus(String kpiCode, String periodCode) {
        if (jdbcTemplate == null) return null;
        Integer kpiId = resolveKpiId(kpiCode);
        Integer periodId = resolvePeriodId(periodCode);
        if (kpiId == null || periodId == null) return null;

        try {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                    "SELECT TOP 1 data_id, actual_value, notes, entry_source, is_auto_locked, "
                            + "active_input_profile, dept_long_backup_value, dept_long_backup_notes "
                            + "FROM dbo.kpi_data_points "
                            + "WHERE kpi_id = ? AND period_id = ? AND department_id IS NULL "
                            + "ORDER BY data_id DESC",
                    kpiId, periodId
            );
            if (rows.isEmpty()) return null;
            Map<String, Object> r = rows.get(0);
            Long dataId = r.get("data_id") != null ? ((Number) r.get("data_id")).longValue() : null;
            Double actualVal = r.get("actual_value") != null ? ((Number) r.get("actual_value")).doubleValue() : null;
            String notes = r.get("notes") != null ? String.valueOf(r.get("notes")) : null;
            String entrySource = r.get("entry_source") != null ? String.valueOf(r.get("entry_source")) : null;
            boolean locked = r.get("is_auto_locked") != null && Boolean.parseBoolean(String.valueOf(r.get("is_auto_locked")));
            String activeProfile = r.get("active_input_profile") != null
                    ? String.valueOf(r.get("active_input_profile")).trim().toUpperCase(Locale.ROOT)
                    : inferLegacyProfile(entrySource, locked);
            Double backupVal = r.get("dept_long_backup_value") != null ? ((Number) r.get("dept_long_backup_value")).doubleValue() : null;
            String backupNotes = r.get("dept_long_backup_notes") != null ? String.valueOf(r.get("dept_long_backup_notes")) : null;

            return new PeriodSourceStatus(
                    dataId, activeProfile, actualVal, notes, entrySource, locked,
                    backupVal != null, backupVal, backupNotes
            );
        } catch (Exception e) {
            // Fallback if V108 columns are not yet present in this DB
            try {
                List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                        "SELECT TOP 1 data_id, actual_value, notes, entry_source, is_auto_locked "
                                + "FROM dbo.kpi_data_points "
                                + "WHERE kpi_id = ? AND period_id = ? AND department_id IS NULL "
                                + "ORDER BY data_id DESC",
                        kpiId, periodId
                );
                if (rows.isEmpty()) return null;
                Map<String, Object> r = rows.get(0);
                Long dataId = r.get("data_id") != null ? ((Number) r.get("data_id")).longValue() : null;
                Double actualVal = r.get("actual_value") != null ? ((Number) r.get("actual_value")).doubleValue() : null;
                String notes = r.get("notes") != null ? String.valueOf(r.get("notes")) : null;
                String entrySource = r.get("entry_source") != null ? String.valueOf(r.get("entry_source")) : null;
                boolean locked = r.get("is_auto_locked") != null && Boolean.parseBoolean(String.valueOf(r.get("is_auto_locked")));
                return new PeriodSourceStatus(
                        dataId, inferLegacyProfile(entrySource, locked), actualVal, notes, entrySource,
                        locked, false, null, null
                );
            } catch (Exception ignored) {
                return null;
            }
        }
    }

    private String inferLegacyProfile(String entrySource, boolean locked) {
        if (entrySource == null) return locked ? PROFILE_DEPT_LONG : PROFILE_AUTO_SYNC;
        String upper = entrySource.trim().toUpperCase(Locale.ROOT);
        if ("AUTOMATED_SYNC".equals(upper) || "AUTO_SYNC".equals(upper)) return PROFILE_AUTO_SYNC;
        if (upper.startsWith("ADMIN_SHORT")) return PROFILE_ADMIN_SHORT;
        if (locked || "EXCEL_UPLOAD".equals(upper) || "MANUAL_DIRECT".equals(upper) || "MANUAL_SUMMARY".equals(upper)) {
            return PROFILE_DEPT_LONG;
        }
        return PROFILE_AUTO_SYNC;
    }

    /**
     * Evaluate whether writing under `incomingProfile` conflicts with the currently active source
     * on `kpi_data_points` for `(kpiCode, periodCode)`.
     */
    public ConflictCheckResult checkConflict(
            String kpiCode,
            String periodCode,
            String incomingProfile,
            boolean confirmOverride) {

        PeriodSourceStatus status = getPeriodSourceStatus(kpiCode, periodCode);
        if (status == null || status.actualValue == null) {
            return ConflictCheckResult.ok();
        }

        String formattedExisting = formatNumber(status.actualValue);
        String periodLabel = KpiPeriodValidationHelper.formatDisplayLabel(periodCode);

        if (PROFILE_ADMIN_SHORT.equals(incomingProfile)
                && PROFILE_DEPT_LONG.equals(status.activeProfile)
                && !confirmOverride) {
            String msg = "Đơn vị đã nộp dữ liệu chi tiết cho chỉ số " + kpiCode + " (" + periodLabel
                    + ") với giá trị hiện tại là " + formattedExisting
                    + ". Vui lòng xác nhận nếu bạn muốn ghi đè bằng số liệu tổng hợp (dữ liệu chi tiết của đơn vị vẫn được bảo lưu).";
            return ConflictCheckResult.conflict(PROFILE_DEPT_LONG, status.actualValue, msg);
        }

        if (PROFILE_DEPT_LONG.equals(incomingProfile)
                && PROFILE_ADMIN_SHORT.equals(status.activeProfile)
                && !confirmOverride) {
            String msg = "Quản trị viên đã chốt số liệu cho chỉ số " + kpiCode + " (" + periodLabel
                    + ") với giá trị " + formattedExisting
                    + ". Vui lòng liên hệ Quản trị viên mở khóa trước khi tải lên lại dữ liệu.";
            return ConflictCheckResult.conflict(PROFILE_ADMIN_SHORT, status.actualValue, msg);
        }

        return ConflictCheckResult.ok();
    }

    /**
     * Persist an Admin short-form value onto dbo.kpi_data_points with non-destructive backup
     * if the period previously held a DEPT_LONG submission.
     */
    public SyncOutcome applyShortFormValue(
            String kpiCode,
            String periodCode,
            double actualValue,
            String notes,
            String entrySource,
            Integer actorId) {

        if (jdbcTemplate == null) {
            return new SyncOutcome(false, false, false, null, null, PROFILE_ADMIN_SHORT);
        }
        Integer kpiId = resolveKpiId(kpiCode);
        Integer periodId = resolvePeriodId(periodCode);
        if (kpiId == null || periodId == null) {
            log.info("Skipping kpi_data_points sync for {} ({}): kpiId={}, periodId={}", kpiCode, periodCode, kpiId, periodId);
            return new SyncOutcome(false, false, false, null, null, PROFILE_ADMIN_SHORT);
        }

        PeriodSourceStatus existing = getPeriodSourceStatus(kpiCode, periodCode);
        boolean overridingDeptLong = existing != null
                && PROFILE_DEPT_LONG.equals(existing.activeProfile)
                && existing.actualValue != null;
        Double previousValue = existing != null ? existing.actualValue : null;
        String previousProfile = existing != null ? existing.activeProfile : null;

        try {
            if (existing != null && existing.dataId != null) {
                if (overridingDeptLong && !existing.hasDeptLongBackup) {
                    jdbcTemplate.update(
                            "UPDATE dbo.kpi_data_points "
                                    + "SET dept_long_backup_value = actual_value, "
                                    + "    dept_long_backup_notes = notes, "
                                    + "    dept_long_backup_source = entry_source, "
                                    + "    actual_value = ?, updated_at = GETDATE(), notes = ?, "
                                    + "    entry_source = ?, updated_by_system = 'KpiShortFormController', "
                                    + "    is_auto_locked = 1, active_input_profile = ? "
                                    + "WHERE data_id = ?",
                            actualValue, notes, entrySource, PROFILE_ADMIN_SHORT, existing.dataId
                    );
                } else {
                    jdbcTemplate.update(
                            "UPDATE dbo.kpi_data_points "
                                    + "SET actual_value = ?, updated_at = GETDATE(), notes = ?, "
                                    + "    entry_source = ?, updated_by_system = 'KpiShortFormController', "
                                    + "    is_auto_locked = 1, active_input_profile = ? "
                                    + "WHERE data_id = ?",
                            actualValue, notes, entrySource, PROFILE_ADMIN_SHORT, existing.dataId
                    );
                }
            } else {
                jdbcTemplate.update(
                        "INSERT INTO dbo.kpi_data_points "
                                + "(kpi_id, period_id, actual_value, updated_at, status_id, notes, entry_source, "
                                + " updated_by_system, is_auto_locked, active_input_profile) "
                                + "VALUES (?, ?, ?, GETDATE(), 5, ?, ?, 'KpiShortFormController', 1, ?)",
                        kpiId, periodId, actualValue, notes, entrySource, PROFILE_ADMIN_SHORT
                );
            }
        } catch (Exception e) {
            // Graceful fallback if V108 columns aren't applied yet
            log.debug("V108 precedence columns not available on kpi_data_points ({}); using basic sync.", e.getMessage());
            try {
                if (existing != null && existing.dataId != null) {
                    jdbcTemplate.update(
                            "UPDATE dbo.kpi_data_points SET actual_value = ?, updated_at = GETDATE(), notes = ?, "
                                    + "entry_source = ?, updated_by_system = 'KpiShortFormController', is_auto_locked = 1 "
                                    + "WHERE data_id = ?",
                            actualValue, notes, entrySource, existing.dataId
                    );
                } else {
                    jdbcTemplate.update(
                            "INSERT INTO dbo.kpi_data_points "
                                    + "(kpi_id, period_id, actual_value, updated_at, status_id, notes, entry_source, "
                                    + " updated_by_system, is_auto_locked) "
                                    + "VALUES (?, ?, ?, GETDATE(), 5, ?, ?, 'KpiShortFormController', 1)",
                            kpiId, periodId, actualValue, notes, entrySource
                    );
                }
            } catch (Exception ex2) {
                log.warn("Could not sync short-form KPI {} ({}) to kpi_data_points: {}", kpiCode, periodCode, ex2.getMessage());
                return new SyncOutcome(false, false, false, previousValue, null, PROFILE_ADMIN_SHORT);
            }
        }

        recordAuditLog(
                kpiCode, periodCode, previousProfile, PROFILE_ADMIN_SHORT,
                previousValue, actualValue,
                overridingDeptLong ? "OVERRIDE_DEPT_WITH_SHORT" : "SAVE_SHORT",
                actorId, notes
        );

        return new SyncOutcome(true, overridingDeptLong, false, previousValue, null, PROFILE_ADMIN_SHORT);
    }

    /**
     * Called when Admin deletes a short-form entry:
     *  - If a DEPT_LONG backup exists on dbo.kpi_data_points, cleanly restores it.
     *  - Otherwise unlocks the period to AUTO_SYNC.
     */
    public SyncOutcome revertShortFormOverride(String kpiCode, String periodCode, Integer actorId) {
        if (jdbcTemplate == null) {
            return new SyncOutcome(false, false, false, null, null, PROFILE_AUTO_SYNC);
        }
        PeriodSourceStatus existing = getPeriodSourceStatus(kpiCode, periodCode);
        if (existing == null || existing.dataId == null) {
            return new SyncOutcome(false, false, false, null, null, PROFILE_AUTO_SYNC);
        }

        if (existing.hasDeptLongBackup && existing.deptLongBackupValue != null) {
            try {
                jdbcTemplate.update(
                        "UPDATE dbo.kpi_data_points "
                                + "SET actual_value = dept_long_backup_value, "
                                + "    notes = dept_long_backup_notes, "
                                + "    entry_source = COALESCE(dept_long_backup_source, 'EXCEL_UPLOAD'), "
                                + "    active_input_profile = ?, "
                                + "    is_auto_locked = 1, "
                                + "    dept_long_backup_value = NULL, "
                                + "    dept_long_backup_notes = NULL, "
                                + "    dept_long_backup_source = NULL, "
                                + "    updated_at = GETDATE(), "
                                + "    updated_by_system = 'KpiShortFormController' "
                                + "WHERE data_id = ?",
                        PROFILE_DEPT_LONG, existing.dataId
                );
                recordAuditLog(
                        kpiCode, periodCode, PROFILE_ADMIN_SHORT, PROFILE_DEPT_LONG,
                        existing.actualValue, existing.deptLongBackupValue,
                        "REVERT_TO_DEPT_LONG", actorId,
                        "Xóa bản ghi ghi đè của Quản trị viên và khôi phục dữ liệu của đơn vị"
                );
                return new SyncOutcome(
                        true, false, true, existing.actualValue, existing.deptLongBackupValue, PROFILE_DEPT_LONG
                );
            } catch (Exception e) {
                log.warn("Could not restore DEPT_LONG backup for {} ({}): {}", kpiCode, periodCode, e.getMessage());
            }
        }

        // No department backup: unlock period back to AUTO_SYNC
        try {
            jdbcTemplate.update(
                    "UPDATE dbo.kpi_data_points SET is_auto_locked = 0, active_input_profile = ?, updated_at = GETDATE() WHERE data_id = ?",
                    PROFILE_AUTO_SYNC, existing.dataId
            );
        } catch (Exception e) {
            try {
                jdbcTemplate.update("UPDATE dbo.kpi_data_points SET is_auto_locked = 0 WHERE data_id = ?", existing.dataId);
            } catch (Exception ignored) {
                // ignore
            }
        }
        recordAuditLog(
                kpiCode, periodCode, existing.activeProfile, PROFILE_AUTO_SYNC,
                existing.actualValue, existing.actualValue,
                "UNLOCK_TO_AUTO", actorId, "Xóa bản ghi nhập liệu của Quản trị viên"
        );
        return new SyncOutcome(true, false, false, existing.actualValue, null, PROFILE_AUTO_SYNC);
    }

    private void recordAuditLog(
            String kpiCode,
            String periodCode,
            String previousProfile,
            String newProfile,
            Double previousValue,
            Double newValue,
            String actionType,
            Integer actorId,
            String reason) {
        if (jdbcTemplate == null) return;
        try {
            jdbcTemplate.update(
                    "INSERT INTO dbo.kpi_input_mode_audit_log "
                            + "(kpi_code, period_code, previous_profile, new_profile, previous_value, new_value, action_type, actor_id, reason) "
                            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    new Object[]{
                            kpiCode,
                            periodCode,
                            previousProfile,
                            newProfile,
                            previousValue,
                            newValue,
                            actionType,
                            actorId,
                            reason != null && reason.length() > 500 ? reason.substring(0, 500) : reason
                    },
                    new int[]{
                            Types.NVARCHAR, Types.NVARCHAR, Types.NVARCHAR, Types.NVARCHAR,
                            Types.DECIMAL, Types.DECIMAL, Types.NVARCHAR, Types.INTEGER, Types.NVARCHAR
                    }
            );
        } catch (Exception e) {
            // Audit table may not exist yet before V108 migration runs
            log.debug("Audit log skipped for {} ({}): {}", kpiCode, periodCode, e.getMessage());
        }
    }

    private String formatNumber(Double val) {
        if (val == null) return "";
        return BigDecimal.valueOf(val).setScale(2, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString();
    }
}
