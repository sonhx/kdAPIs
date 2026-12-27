package com.kpi;

import jakarta.annotation.PostConstruct;
import org.apache.poi.ss.usermodel.*;
import org.json.JSONArray;
import org.json.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.BatchPreparedStatementSetter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Types;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * KpiT101Controller - REST endpoints for KPI T1.01
 * "Tỷ lệ sinh viên nhập học / tuyển sinh theo kế hoạch"
 * Chu kỳ: Năm (Year, e.g. YEAR_2026, 2026)
 * Đối soát tự động:
 *   - Chỉ tiêu (Mẫu số): Lấy từ bảng dbo.admissions (đã crawl từ Đề án tuyển sinh PTIT)
 *   - Số thực nhập (Tử số): Nhập từ file Excel do Phòng Đào tạo upload (mức Ngành/CTĐT)
 * Tự động tính toán & tổng hợp:
 *   1. Mức Ngành / Chương trình đào tạo (Granular level)
 *   2. Mức Khoa chủ quản (Department roll-up)
 *   3. Mức Cơ sở BVH & BVS (Campus roll-up)
 *   4. Mức Toàn Học viện (Institutional level -> lưu kpi_data_points cho T1.01)
 */
@RestController
@RequestMapping({"/api/kpi/t101", "/kpi/t101"})
public class KpiT101Controller {

    private static final Logger log = LoggerFactory.getLogger(KpiT101Controller.class);

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired(required = false)
    private kpiExtend kpiExtendService;

    @Autowired(required = false)
    private KpiBatchLedgerService batchLedgerService;

    @PostConstruct
    public void initTable() {
        // Tables dbo.kpi_t101_admission_data and dbo.kpi_t101_major_enrollment are managed via migrations.
        // Startup DDL execution bypassed to prevent database lock contention.
    }

    private String normalizePeriod(String period, int year) {
        if (period == null || period.trim().isEmpty()) {
            return "YEAR_" + year;
        }
        String clean = period.trim().toUpperCase();
        if (clean.startsWith("YEAR_")) {
            return clean;
        }
        Matcher m = Pattern.compile("(\\d{4})").matcher(clean);
        if (m.find()) {
            return "YEAR_" + m.group(1);
        }
        return "YEAR_" + year;
    }

    // -------------------------------------------------------------------------
    // 1. GET /api/kpi/t101/template - Download pre-configured Excel template
    // -------------------------------------------------------------------------
    @GetMapping("/template")
    public ResponseEntity<byte[]> downloadTemplate() {
        try {
            String[] possiblePaths = {
                "e:/eclipse-workspace/qa-ims/apps/qa-dashboard/public/templates/mau_t101_nhap_hoc_tuyen_sinh.xlsx",
                "e:/eclipse-workspace/qa-ims/scratch/mau_t101_nhap_hoc_tuyen_sinh.xlsx",
                "public/templates/mau_t101_nhap_hoc_tuyen_sinh.xlsx"
            };

            for (String p : possiblePaths) {
                File f = new File(p);
                if (f.exists() && f.canRead()) {
                    byte[] data = Files.readAllBytes(Paths.get(p));
                    HttpHeaders headers = new HttpHeaders();
                    headers.setContentType(MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"));
                    headers.set(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"mau_t101_nhap_hoc_tuyen_sinh.xlsx\"");
                    headers.setContentLength(data.length);
                    return ResponseEntity.ok().headers(headers).body(data);
                }
            }

            return ResponseEntity.notFound().build();
        } catch (Exception e) {
            log.error("Error downloading T1.01 template", e);
            return ResponseEntity.internalServerError().build();
        }
    }

    // -------------------------------------------------------------------------
    // 2. POST /api/kpi/t101/upload - Upload filled Excel file, parse, join & persist
    // -------------------------------------------------------------------------
    @PostMapping(value = "/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE, produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> uploadAdmissionData(
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "year", defaultValue = "2026") int year,
            @RequestParam(value = "period", required = false) String period,
            @RequestParam(value = "uploaded_by", required = false) Integer uploadedBy,
            @RequestParam(value = "uploaded_by_name", required = false) String uploadedByName,
            @RequestParam(value = "upload_mode", required = false) String uploadModeParam,
            @RequestParam(value = "target_batch_id", required = false) String targetBatchId,
            @RequestParam(value = "batch_label", required = false) String batchLabel,
            @RequestParam(value = "source_org_id", required = false) String sourceOrgId,
            @RequestParam(value = "source_org_name", required = false) String sourceOrgName,
            @RequestParam(value = "duplicate_strategy", required = false, defaultValue = "SKIP_DUPLICATES") String duplicateStrategy,
            @RequestParam(value = "shared_denominator", required = false, defaultValue = "false") boolean sharedDenominator,
            @RequestParam(value = "dry_run", required = false, defaultValue = "false") boolean dryRun,
            @RequestParam(value = "confirm_warnings", required = false, defaultValue = "false") boolean confirmWarnings) {

        JSONObject result = new JSONObject();

        if (file == null || file.isEmpty()) {
            result.put("status", "ERROR");
            result.put("message", "Tệp Excel không được để trống.");
            return ResponseEntity.badRequest().body(result.toString());
        }

        byte[] fileBytes;
        try {
            fileBytes = file.getBytes();
        } catch (Exception e) {
            result.put("status", "ERROR");
            result.put("message", "Không thể đọc dữ liệu tệp Excel: " + e.getMessage());
            return ResponseEntity.badRequest().body(result.toString());
        }

        try (InputStream is = new ByteArrayInputStream(fileBytes);
             Workbook workbook = WorkbookFactory.create(is)) {

            FormulaEvaluator evaluator = workbook.getCreationHelper().createFormulaEvaluator();
            Sheet sheet = workbook.getNumberOfSheets() > 0 ? workbook.getSheetAt(0) : null;

            if (sheet == null) {
                result.put("status", "ERROR");
                result.put("message", "Tệp Excel không chứa sheet dữ liệu hợp lệ.");
                return ResponseEntity.badRequest().body(result.toString());
            }

            // 0. Auto-detect simplified 3-field (+ auto-formula rate) template vs. legacy detailed template
            int simpleHeaderRowIdx = -1;
            int simpleColYear = -1;
            int simpleColPlanned = -1;
            int simpleColEnrolled = -1;
            boolean hasLegacyMajorCol = false;

            for (int r = 0; r <= Math.min(15, sheet.getLastRowNum()); r++) {
                Row row = sheet.getRow(r);
                if (row == null) continue;

                int rowColYear = -1;
                int rowColPlanned = -1;
                int rowColEnrolled = -1;
                for (int c = 0; c < row.getLastCellNum(); c++) {
                    String val = getCellString(row, c).trim().toLowerCase();
                    if (val.isEmpty()) continue;
                    if (val.contains("mã xét tuyển") || val.contains("mã ngành")) {
                        hasLegacyMajorCol = true;
                    } else if ((val.equals("năm") || val.startsWith("năm ") || val.startsWith("năm(") || val.contains("năm tuyển sinh"))
                            && !val.contains("học kỳ")) {
                        rowColYear = c;
                    } else if (val.contains("kế hoạch") || val.contains("chỉ tiêu")) {
                        rowColPlanned = c;
                    } else if (val.contains("nhập học") || val.contains("thực tế")) {
                        rowColEnrolled = c;
                    }
                }
                if (hasLegacyMajorCol) {
                    break;
                }
                if (rowColPlanned != -1 && rowColEnrolled != -1) {
                    simpleHeaderRowIdx = r;
                    simpleColYear = rowColYear;
                    simpleColPlanned = rowColPlanned;
                    simpleColEnrolled = rowColEnrolled;
                    break;
                }
            }

            if (!hasLegacyMajorCol && simpleHeaderRowIdx != -1) {
                return processSimpleAdmissionUpload(
                    sheet, evaluator, file, fileBytes, year, period, uploadedBy, uploadedByName,
                    KpiBatchLedgerService.UploadMode.parse(uploadModeParam), targetBatchId,
                    batchLabel, sourceOrgId, sourceOrgName, sharedDenominator, dryRun, confirmWarnings,
                    simpleHeaderRowIdx, simpleColYear, simpleColPlanned, simpleColEnrolled
                );
            }

            // ── LEGACY DETAILED FORMAT (BVH/BVS + Major + Program Type + Faculty) ──
            // Preserved intact in code; bypassed when using the simplified template.
            // 1. Fetch official admissions quota from dbo.admissions for target year
            String quotaSql = "SELECT campus_code, major_code, major_name, program_type, target_quota " +
                              "FROM dbo.admissions WHERE admission_year = ?";
            List<Map<String, Object>> quotaList = jdbcTemplate.queryForList(quotaSql, year);

            // Lookup maps for quota
            Map<String, Integer> quotaMapExact = new HashMap<>();
            Map<String, Integer> quotaMapMajorOnly = new HashMap<>();

            for (Map<String, Object> q : quotaList) {
                String cCode = q.get("campus_code") != null ? q.get("campus_code").toString().trim().toUpperCase() : "";
                String mCode = q.get("major_code") != null ? q.get("major_code").toString().trim().toUpperCase() : "";
                String pType = q.get("program_type") != null ? q.get("program_type").toString().trim().toLowerCase() : "";
                int quota = q.get("target_quota") != null ? ((Number) q.get("target_quota")).intValue() : 0;

                quotaMapExact.put(cCode + "|" + mCode + "|" + pType, quota);
                quotaMapMajorOnly.put(cCode + "|" + mCode, quota);
            }

            log.info("Loaded {} admission quota records from dbo.admissions for year {}", quotaList.size(), year);

            // 2. Identify header row and column indices
            int headerRowIdx = -1;
            int colMajorCode = -1;
            int colMajorName = -1;
            int colCampus = -1;
            int colProgType = -1;
            int colDept = -1;
            int colEnrolled = -1;
            int colNotes = -1;

            for (int r = 0; r <= Math.min(15, sheet.getLastRowNum()); r++) {
                Row row = sheet.getRow(r);
                if (row == null) continue;

                for (int c = 0; c < row.getLastCellNum(); c++) {
                    String val = getCellString(row, c).trim().toLowerCase();
                    if (val.contains("mã xét tuyển") || val.contains("mã ngành")) {
                        colMajorCode = c;
                        headerRowIdx = r;
                    } else if (val.contains("tên ngành") || val.contains("chương trình")) {
                        colMajorName = c;
                    } else if (val.contains("cơ sở")) {
                        colCampus = c;
                    } else if (val.contains("loại hình") || val.contains("hệ đào tạo")) {
                        colProgType = c;
                    } else if (val.contains("khoa") || val.contains("đơn vị")) {
                        colDept = c;
                    } else if (val.contains("nhập học") || val.contains("thực tế")) {
                        colEnrolled = c;
                    } else if (val.contains("ghi chú") || val.contains("quyết định")) {
                        colNotes = c;
                    }
                }
                if (colMajorCode != -1 && colEnrolled != -1) {
                    break;
                }
            }

            // Fallback column positions if not found by header text
            if (headerRowIdx == -1) headerRowIdx = 5; // row 6 is standard (0-indexed: 5)
            if (colCampus == -1) colCampus = 1;      // Col B
            if (colMajorCode == -1) colMajorCode = 2; // Col C
            if (colMajorName == -1) colMajorName = 3; // Col D
            if (colProgType == -1) colProgType = 4;   // Col E
            if (colDept == -1) colDept = 5;           // Col F
            if (colEnrolled == -1) colEnrolled = 6;   // Col G
            if (colNotes == -1) colNotes = 7;         // Col H

            // 3. Parse data rows
            String normalizedPeriod = normalizePeriod(period, year);
            String batchId = UUID.randomUUID().toString();

            List<MajorEnrollmentRow> majorRows = new ArrayList<>();
            Map<String, UnitStats> deptStatsMap = new LinkedHashMap<>();
            UnitStats bvhTotal = new UnitStats("BVH", "CAMPUS", "Cơ sở Hà Nội (BVH)");
            UnitStats bvsTotal = new UnitStats("BVS", "CAMPUS", "Cơ sở TP.HCM (BVS)");
            UnitStats allTotal = new UnitStats("ALL", "INSTITUTION", "Toàn Học viện");

            for (int r = headerRowIdx + 1; r <= sheet.getLastRowNum(); r++) {
                Row row = sheet.getRow(r);
                if (row == null) continue;

                String majorCode = getCellString(row, colMajorCode).trim().toUpperCase();
                // Skip empty rows or summary rows
                if (majorCode.isEmpty() || majorCode.contains("TỔNG") || majorCode.equalsIgnoreCase("STT")) {
                    continue;
                }

                String campusRaw = getCellString(row, colCampus).trim();
                String campusCode = "BVH";
                if (campusRaw.contains("BVS") || campusRaw.toUpperCase().contains("TP.HCM") || campusRaw.toUpperCase().contains("HỒ CHÍ MINH")) {
                    campusCode = "BVS";
                }

                String majorName = getCellString(row, colMajorName).trim();
                String progType = getCellString(row, colProgType).trim();
                if (progType.isEmpty()) progType = "Đại trà";

                String deptName = getCellString(row, colDept).trim();
                if (deptName.isEmpty()) {
                    deptName = resolveDepartment(campusCode, majorCode, majorName, progType);
                }
                String deptCode = buildDeptCode(deptName);

                int enrolled = getCellInt(row, colEnrolled, evaluator);
                String notes = getCellString(row, colNotes).trim();

                // Join with target quota from dbo.admissions
                int targetQuota = quotaMapExact.getOrDefault(
                    campusCode + "|" + majorCode + "|" + progType.toLowerCase(),
                    quotaMapMajorOnly.getOrDefault(campusCode + "|" + majorCode, 0)
                );

                double rate = targetQuota > 0
                    ? Math.round((enrolled * 100.0 / targetQuota) * 100.0) / 100.0
                    : 0.0;

                MajorEnrollmentRow mr = new MajorEnrollmentRow();
                mr.periodCode = normalizedPeriod;
                mr.admissionYear = year;
                mr.campusCode = campusCode;
                mr.majorCode = majorCode;
                mr.majorName = majorName;
                mr.programType = progType;
                mr.departmentCode = deptCode;
                mr.departmentName = deptName;
                mr.targetQuota = targetQuota;
                mr.enrolledCount = enrolled;
                mr.enrollmentRate = rate;
                mr.notes = notes;
                mr.batchId = batchId;
                majorRows.add(mr);

                // Accumulate stats by department
                UnitStats ds = deptStatsMap.computeIfAbsent(deptCode, k -> new UnitStats(k, "DEPARTMENT", mr.departmentName));
                ds.campus = campusCode;
                ds.targetQuota += targetQuota;
                ds.enrolledCount += enrolled;

                // Accumulate stats by campus
                if ("BVH".equals(campusCode)) {
                    bvhTotal.targetQuota += targetQuota;
                    bvhTotal.enrolledCount += enrolled;
                } else {
                    bvsTotal.targetQuota += targetQuota;
                    bvsTotal.enrolledCount += enrolled;
                }

                // Accumulate whole institution
                allTotal.targetQuota += targetQuota;
                allTotal.enrolledCount += enrolled;
            }

            if (majorRows.isEmpty()) {
                result.put("status", "ERROR");
                result.put("message", "Không tìm thấy dòng dữ liệu tuyển sinh hợp lệ nào trong tệp.");
                return ResponseEntity.badRequest().body(result.toString());
            }

            // Calculate aggregated percentage rates
            allTotal.calculateRate();
            bvhTotal.calculateRate();
            bvsTotal.calculateRate();
            for (UnitStats ds : deptStatsMap.values()) {
                ds.calculateRate();
            }

            if (batchLedgerService != null) {
                return handleMultiBatchDetailedT101(
                    normalizedPeriod, year, allTotal, majorRows, fileBytes,
                    file.getOriginalFilename() != null ? file.getOriginalFilename() : "mau_t101_nhap_hoc_tuyen_sinh.xlsx",
                    uploadedBy, uploadedByName, KpiBatchLedgerService.UploadMode.parse(uploadModeParam),
                    targetBatchId, batchLabel, sourceOrgId, sourceOrgName, duplicateStrategy,
                    sharedDenominator, dryRun, confirmWarnings
                );
            }

            // 4. Persistence into Database
            // Clean previous records for this period
            jdbcTemplate.update("DELETE FROM dbo.kpi_t101_admission_data WHERE period_code = ?", normalizedPeriod);
            jdbcTemplate.update("DELETE FROM dbo.kpi_t101_major_enrollment WHERE period_code = ?", normalizedPeriod);

            // Batch insert major rows
            String insertMajorSql =
                "INSERT INTO dbo.kpi_t101_major_enrollment " +
                "(period_code, admission_year, campus_code, major_code, major_name, program_type, department_code, department_name, target_quota, enrolled_count, enrollment_rate, notes, batch_id) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";

            jdbcTemplate.batchUpdate(insertMajorSql, new BatchPreparedStatementSetter() {
                @Override
                public void setValues(PreparedStatement ps, int i) throws SQLException {
                    MajorEnrollmentRow m = majorRows.get(i);
                    ps.setString(1, m.periodCode);
                    ps.setInt(2, m.admissionYear);
                    ps.setString(3, m.campusCode);
                    ps.setString(4, m.majorCode);
                    ps.setString(5, m.majorName);
                    ps.setString(6, m.programType);
                    ps.setString(7, m.departmentCode);
                    ps.setString(8, m.departmentName);
                    ps.setInt(9, m.targetQuota);
                    ps.setInt(10, m.enrolledCount);
                    ps.setBigDecimal(11, java.math.BigDecimal.valueOf(m.enrollmentRate));
                    ps.setString(12, m.notes);
                    ps.setString(13, m.batchId);
                }

                @Override
                public int getBatchSize() {
                    return majorRows.size();
                }
            });

            // Prepare summary rows (ALL, BVH, BVS, and each Department)
            List<UnitStats> summaryRows = new ArrayList<>();
            summaryRows.add(allTotal);
            summaryRows.add(bvhTotal);
            summaryRows.add(bvsTotal);
            summaryRows.addAll(deptStatsMap.values());

            String insertSummarySql =
                "INSERT INTO dbo.kpi_t101_admission_data " +
                "(period_code, admission_year, campus, unit_type, unit_code, unit_name, target_quota, enrolled_count, enrollment_rate, notes, uploaded_by, batch_id) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";

            jdbcTemplate.batchUpdate(insertSummarySql, new BatchPreparedStatementSetter() {
                @Override
                public void setValues(PreparedStatement ps, int i) throws SQLException {
                    UnitStats u = summaryRows.get(i);
                    ps.setString(1, normalizedPeriod);
                    ps.setInt(2, year);
                    ps.setString(3, u.campus);
                    ps.setString(4, u.unitType);
                    ps.setString(5, u.unitCode);
                    ps.setString(6, u.unitName);
                    ps.setInt(7, u.targetQuota);
                    ps.setInt(8, u.enrolledCount);
                    ps.setBigDecimal(9, java.math.BigDecimal.valueOf(u.enrollmentRate));
                    ps.setString(10, u.notes);
                    if (uploadedBy != null) ps.setInt(11, uploadedBy);
                    else ps.setNull(11, Types.INTEGER);
                    ps.setString(12, batchId);
                }

                @Override
                public int getBatchSize() {
                    return summaryRows.size();
                }
            });

            // 5. Update KPI T1.01 in kpi_data_points (Institutional actual_value)
            String calcNote = String.format(
                "[Tự động từ tệp kết quả nhập học \"%s\"]: Toàn học viện nhập học %,d / %,d chỉ tiêu (Cơ sở Hà Nội: %,d/%,d = %.2f%%, Cơ sở TP.HCM: %,d/%,d = %.2f%%) → Tỷ lệ T1.01: %.2f%%.",
                file.getOriginalFilename(),
                allTotal.enrolledCount, allTotal.targetQuota,
                bvhTotal.enrolledCount, bvhTotal.targetQuota, bvhTotal.enrollmentRate,
                bvsTotal.enrolledCount, bvsTotal.targetQuota, bvsTotal.enrollmentRate,
                allTotal.enrollmentRate
            );

            syncToKpiDataPoints(year, normalizedPeriod, allTotal.enrollmentRate, calcNote);

            // Build JSON Response
            result.put("status", "SUCCESS");
            result.put("mode", "DETAILED");
            result.put("has_data", true);
            result.put("message", "Tải lên và tính toán chỉ số KPI T1.01 thành công.");
            result.put("period_code", normalizedPeriod);
            result.put("admission_year", year);
            result.put("batch_id", batchId);
            result.put("kpi_code", "T1.01");
            result.put("institutional_rate", allTotal.enrollmentRate);
            result.put("total_enrolled", allTotal.enrolledCount);
            result.put("total_quota", allTotal.targetQuota);
            result.put("calc_note", calcNote);

            // Campus breakdown
            JSONObject campusJson = new JSONObject();
            campusJson.put("bvh", unitStatsToJson(bvhTotal));
            campusJson.put("bvs", unitStatsToJson(bvsTotal));
            campusJson.put("all", unitStatsToJson(allTotal));
            result.put("campus_summary", campusJson);

            // Department breakdown
            JSONArray deptArr = new JSONArray();
            for (UnitStats ds : deptStatsMap.values()) {
                deptArr.put(unitStatsToJson(ds));
            }
            result.put("departments", deptArr);

            // Majors preview
            JSONArray majorsArr = new JSONArray();
            for (MajorEnrollmentRow m : majorRows) {
                JSONObject mo = new JSONObject();
                mo.put("campus", m.campusCode);
                mo.put("majorCode", m.majorCode);
                mo.put("majorName", m.majorName);
                mo.put("programType", m.programType);
                mo.put("department", m.departmentName);
                mo.put("targetQuota", m.targetQuota);
                mo.put("enrolledCount", m.enrolledCount);
                mo.put("enrollmentRate", m.enrollmentRate);
                mo.put("notes", m.notes);
                majorsArr.put(mo);
            }
            result.put("majors", majorsArr);

            return ResponseEntity.ok(result.toString());

        } catch (Exception e) {
            log.error("Error processing T1.01 upload", e);
            result.put("status", "ERROR");
            result.put("message", "Lỗi xử lý tệp: " + e.getMessage());
            return ResponseEntity.badRequest().body(result.toString());
        }
    }

    /**
     * Parses the simplified T1.01 Excel template containing only:
     *   - Năm (*)
     *   - Tuyển sinh theo kế hoạch (*)
     *   - Số lượng nhập học thực tế (*)
     *   - Tỷ lệ (%) [optional auto-formula column, recalculated server-side]
     */
    private ResponseEntity<String> processSimpleAdmissionUpload(
            Sheet sheet,
            FormulaEvaluator evaluator,
            MultipartFile file,
            byte[] fileBytes,
            int requestedYear,
            String period,
            Integer uploadedBy,
            String uploadedByName,
            KpiBatchLedgerService.UploadMode requestedMode,
            String targetBatchId,
            String batchLabel,
            String sourceOrgId,
            String sourceOrgName,
            boolean sharedDenominator,
            boolean dryRun,
            boolean confirmWarnings,
            int headerRowIdx,
            int colYear,
            int colPlanned,
            int colEnrolled) {

        JSONObject result = new JSONObject();

        int effectiveColYear = (colYear != -1) ? colYear : 0;
        int effectiveColPlanned = (colPlanned != -1) ? colPlanned : 1;
        int effectiveColEnrolled = (colEnrolled != -1) ? colEnrolled : 2;

        Integer matchedYear = null;
        int matchedPlanned = 0;
        int matchedEnrolled = 0;
        boolean matchedHasPlanned = false;
        boolean matchedHasEnrolled = false;
        boolean foundRow = false;
        Set<String> filePeriods = new LinkedHashSet<>();

        for (int r = headerRowIdx + 1; r <= sheet.getLastRowNum(); r++) {
            Row row = sheet.getRow(r);
            if (row == null) continue;

            String firstCellLower = getCellString(row, 0).trim().toLowerCase();
            if (firstCellLower.startsWith("ghi chú") || firstCellLower.startsWith("lưu ý")
                    || firstCellLower.startsWith("hướng dẫn") || firstCellLower.startsWith("tổng")) {
                break;
            }

            boolean hasYearVal = hasCellValue(row, effectiveColYear);
            boolean hasPlannedVal = hasCellValue(row, effectiveColPlanned);
            boolean hasEnrolledVal = hasCellValue(row, effectiveColEnrolled);
            if (!hasYearVal && !hasPlannedVal && !hasEnrolledVal) {
                continue;
            }

            Integer rowYear = null;
            if (hasYearVal) {
                String yearStr = getCellString(row, effectiveColYear).trim();
                Matcher ym = Pattern.compile("(20\\d{2})").matcher(yearStr);
                if (ym.find()) {
                    rowYear = Integer.parseInt(ym.group(1));
                }
            }

            if (rowYear != null && rowYear >= 2000) {
                filePeriods.add("YEAR_" + rowYear);
            }

            int plannedVal = hasPlannedVal ? getCellInt(row, effectiveColPlanned, evaluator) : 0;
            int enrolledVal = hasEnrolledVal ? getCellInt(row, effectiveColEnrolled, evaluator) : 0;

            boolean isExactYearMatch = (rowYear != null && rowYear == requestedYear);
            if (!foundRow || isExactYearMatch || (hasPlannedVal && hasEnrolledVal && !(matchedHasPlanned && matchedHasEnrolled))) {
                matchedYear = rowYear;
                matchedPlanned = plannedVal;
                matchedEnrolled = enrolledVal;
                matchedHasPlanned = hasPlannedVal;
                matchedHasEnrolled = hasEnrolledVal;
                foundRow = true;
            }
        }

        if (!foundRow) {
            result.put("status", "ERROR");
            result.put("message", "Không tìm thấy dòng dữ liệu tuyển sinh hợp lệ trong tệp Excel.");
            return ResponseEntity.badRequest().body(result.toString());
        }

        if (matchedYear == null || matchedYear < 2000) {
            result.put("status", "ERROR");
            result.put("message", "Vui lòng nhập Năm tuyển sinh hợp lệ (ví dụ: 2026) trong tệp Excel.");
            return ResponseEntity.badRequest().body(result.toString());
        }

        String expectedPeriod = (period != null && !period.trim().isEmpty()) ? period : ("YEAR_" + requestedYear);
        String periodMismatchErr = KpiPeriodValidationHelper.validateSingleCycle(expectedPeriod, filePeriods);
        if (periodMismatchErr != null) {
            result.put("status", "ERROR");
            result.put("message", periodMismatchErr);
            return ResponseEntity.badRequest().body(result.toString());
        }

        if (!matchedHasPlanned || matchedPlanned <= 0) {
            result.put("status", "ERROR");
            result.put("message", "Vui lòng nhập Chỉ tiêu tuyển sinh (> 0) trong tệp Excel.");
            return ResponseEntity.badRequest().body(result.toString());
        }

        if (!matchedHasEnrolled || matchedEnrolled < 0) {
            result.put("status", "ERROR");
            result.put("message", "Vui lòng nhập Số lượng nhập học thực tế (≥ 0) trong tệp Excel.");
            return ResponseEntity.badRequest().body(result.toString());
        }

        String normalizedPeriod = normalizePeriod(expectedPeriod, matchedYear);
        Matcher periodYearMatcher = Pattern.compile("(20\\d{2})").matcher(normalizedPeriod);
        final int effectiveYear = periodYearMatcher.find()
                ? Integer.parseInt(periodYearMatcher.group(1))
                : matchedYear;
        String batchId = UUID.randomUUID().toString();

        UnitStats allTotal = new UnitStats("ALL", "INSTITUTION", "Toàn Học viện");
        allTotal.campus = "ALL";
        allTotal.targetQuota = matchedPlanned;
        allTotal.enrolledCount = matchedEnrolled;
        allTotal.calculateRate();

        if (batchLedgerService != null) {
            String originalFilename = file.getOriginalFilename() != null ? file.getOriginalFilename() : "mau_t101_nhap_hoc_tuyen_sinh.xlsx";
            KpiBatchLedgerService.IncomingBatch incoming = new KpiBatchLedgerService.IncomingBatch();
            incoming.kpiCode = "T1.01";
            incoming.periodCode = normalizedPeriod;
            incoming.reportPeriodLabel = String.valueOf(effectiveYear);
            incoming.inputProfile = KpiSourcePrecedenceService.PROFILE_DEPT_LONG;
            incoming.shortShape = KpiShortFormController.ShortShape.RATIO;
            incoming.numerator = (double) allTotal.enrolledCount;
            incoming.denominator = (double) allTotal.targetQuota;
            incoming.sharedDenominator = sharedDenominator;
            incoming.computedValue = allTotal.enrollmentRate;
            incoming.rowCount = 1;
            incoming.sourceMode = "EXCEL_UPLOAD";
            incoming.batchLabel = batchLabel;
            incoming.sourceOrgId = sourceOrgId;
            incoming.sourceOrgName = sourceOrgName;
            incoming.fileName = originalFilename;
            incoming.fileSha256 = KpiBatchLedgerService.computeSha256(fileBytes);
            incoming.uploadedBy = uploadedBy;
            incoming.uploadedByName = uploadedByName;
            return batchLedgerService.executeSummaryMultiBatchUpload(
                incoming, requestedMode, targetBatchId, dryRun, confirmWarnings, "%",
                () -> ensureLegacySeededT101(normalizedPeriod, effectiveYear),
                committed -> recomputeSummaryFromActiveBatchesT101(normalizedPeriod, effectiveYear, committed.activeBatches, committed.aggregate, uploadedBy),
                () -> buildT101DataPayload(effectiveYear, normalizedPeriod)
            );
        }

        // Persist into dbo.kpi_t101_admission_data (institution summary only)
        jdbcTemplate.update("DELETE FROM dbo.kpi_t101_admission_data WHERE period_code = ?", normalizedPeriod);
        jdbcTemplate.update("DELETE FROM dbo.kpi_t101_major_enrollment WHERE period_code = ?", normalizedPeriod);

        String insertSummarySql =
            "INSERT INTO dbo.kpi_t101_admission_data " +
            "(period_code, admission_year, campus, unit_type, unit_code, unit_name, target_quota, enrolled_count, enrollment_rate, notes, uploaded_by, batch_id) " +
            "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";

        jdbcTemplate.update(insertSummarySql, ps -> {
            ps.setString(1, normalizedPeriod);
            ps.setInt(2, effectiveYear);
            ps.setString(3, allTotal.campus);
            ps.setString(4, allTotal.unitType);
            ps.setString(5, allTotal.unitCode);
            ps.setString(6, allTotal.unitName);
            ps.setInt(7, allTotal.targetQuota);
            ps.setInt(8, allTotal.enrolledCount);
            ps.setBigDecimal(9, java.math.BigDecimal.valueOf(allTotal.enrollmentRate));
            ps.setString(10, null);
            if (uploadedBy != null) ps.setInt(11, uploadedBy);
            else ps.setNull(11, Types.INTEGER);
            ps.setString(12, batchId);
        });

        String calcNote = String.format(
            "[Tự động từ tệp kết quả nhập học \"%s\"]: Năm %d — Nhập học thực tế %,d / %,d chỉ tiêu tuyển sinh → Tỷ lệ T1.01: %.2f%%.",
            file.getOriginalFilename(),
            effectiveYear,
            allTotal.enrolledCount,
            allTotal.targetQuota,
            allTotal.enrollmentRate
        );

        syncToKpiDataPoints(effectiveYear, normalizedPeriod, allTotal.enrollmentRate, calcNote);

        JSONObject campusJson = new JSONObject();
        campusJson.put("all", unitStatsToJson(allTotal));

        result.put("status", "SUCCESS");
        result.put("mode", "SIMPLE");
        result.put("has_data", true);
        result.put("message", "Tải lên và tính toán chỉ số KPI T1.01 thành công.");
        result.put("period_code", normalizedPeriod);
        result.put("admission_year", effectiveYear);
        result.put("batch_id", batchId);
        result.put("kpi_code", "T1.01");
        result.put("institutional_rate", allTotal.enrollmentRate);
        result.put("total_enrolled", allTotal.enrolledCount);
        result.put("total_quota", allTotal.targetQuota);
        result.put("calc_note", calcNote);
        result.put("campus_summary", campusJson);
        result.put("departments", new JSONArray());
        result.put("majors", new JSONArray());

        return ResponseEntity.ok(result.toString());
    }

    // -------------------------------------------------------------------------
    // 3. GET /api/kpi/t101/data - Retrieve parsed admissions KPI data
    // -------------------------------------------------------------------------
    @GetMapping("/data")
    public ResponseEntity<String> getAdmissionData(
            @RequestParam(value = "year", defaultValue = "2026") int year,
            @RequestParam(value = "period", required = false) String period) {
        String normalizedPeriod = normalizePeriod(period, year);
        try {
            JSONObject result = buildT101DataPayload(year, normalizedPeriod);
            return ResponseEntity.ok(result.toString());
        } catch (Exception e) {
            log.error("Error retrieving T1.01 admission data", e);
            JSONObject err = new JSONObject();
            err.put("status", "ERROR");
            err.put("message", e.getMessage());
            return ResponseEntity.badRequest().body(err.toString());
        }
    }

    @DeleteMapping(value = "/data", produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> deleteAdmissionData(
            @RequestParam(value = "year", defaultValue = "2026") int year,
            @RequestParam(value = "period", required = false) String period,
            @RequestParam(value = "actor_id", required = false) Integer actorId,
            @RequestParam(value = "actor_name", required = false) String actorName) {
        String normalizedPeriod = normalizePeriod(period, year);
        if (batchLedgerService != null) {
            return batchLedgerService.executeDeleteAllBatches(
                "T1.01", normalizedPeriod, KpiSourcePrecedenceService.PROFILE_DEPT_LONG,
                KpiShortFormController.ShortShape.RATIO, actorId, actorName,
                () -> ensureLegacySeededT101(normalizedPeriod, year),
                () -> {
                    jdbcTemplate.update("DELETE FROM dbo.kpi_t101_admission_data WHERE period_code = ?", normalizedPeriod);
                    if (kpiExtendService != null) { try { kpiExtendService.invalidateKpisWithAssignmentsCache(); } catch (Exception ignore) {} }
                },
                () -> buildT101DataPayload(year, normalizedPeriod)
            );
        }
        jdbcTemplate.update("DELETE FROM dbo.kpi_t101_admission_data WHERE period_code = ?", normalizedPeriod);
        jdbcTemplate.update("DELETE FROM dbo.kpi_t101_major_enrollment WHERE period_code = ?", normalizedPeriod);
        return ResponseEntity.ok(new JSONObject().put("status", "SUCCESS").put("period_code", normalizedPeriod).toString());
    }

    @DeleteMapping(value = "/batches/{batchId}", produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> deleteSingleBatchT101(
            @PathVariable("batchId") String batchId,
            @RequestParam("period") String period,
            @RequestParam(value = "year", defaultValue = "2026") int year,
            @RequestParam(value = "actor_id", required = false) Integer actorId,
            @RequestParam(value = "actor_name", required = false) String actorName) {
        if (batchLedgerService == null) {
            return ResponseEntity.badRequest().body(new JSONObject().put("status", "ERROR").put("message", "Batch ledger chưa sẵn sàng.").toString());
        }
        String normalizedPeriod = normalizePeriod(period, year);
        int effYear = extractYearFromPeriod(normalizedPeriod, year);
        return batchLedgerService.executeDeleteSingleBatch(
            "T1.01", normalizedPeriod, KpiSourcePrecedenceService.PROFILE_DEPT_LONG,
            KpiShortFormController.ShortShape.RATIO, batchId, actorId, actorName,
            () -> ensureLegacySeededT101(normalizedPeriod, effYear),
            outcome -> recomputeSummaryFromActiveBatchesT101(normalizedPeriod, effYear, outcome.activeBatches, outcome.aggregate, actorId),
            () -> buildT101DataPayload(effYear, normalizedPeriod)
        );
    }

    @PatchMapping(value = "/batches/{batchId}", consumes = MediaType.APPLICATION_JSON_VALUE, produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> renameBatchT101(@PathVariable("batchId") String batchId, @RequestBody Map<String, Object> body) {
        if (batchLedgerService == null) {
            return ResponseEntity.badRequest().body(new JSONObject().put("status", "ERROR").put("message", "Batch ledger chưa sẵn sàng.").toString());
        }
        String periodStr = body != null && body.get("period") != null ? String.valueOf(body.get("period")) : null;
        String normalizedPeriod = normalizePeriod(periodStr, 2026);
        int effYear = extractYearFromPeriod(normalizedPeriod, 2026);
        return batchLedgerService.executeRenameBatch(
            "T1.01", normalizedPeriod, KpiSourcePrecedenceService.PROFILE_DEPT_LONG, batchId, body,
            () -> buildT101DataPayload(effYear, normalizedPeriod)
        );
    }

    @PostMapping(value = "/batches/restore", consumes = MediaType.APPLICATION_JSON_VALUE, produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> restoreBatchT101(@RequestBody Map<String, Object> body) {
        if (batchLedgerService == null) {
            return ResponseEntity.badRequest().body(new JSONObject().put("status", "ERROR").put("message", "Batch ledger chưa sẵn sàng.").toString());
        }
        String periodStr = body != null && body.get("period") != null ? String.valueOf(body.get("period")) : null;
        String normalizedPeriod = normalizePeriod(periodStr, 2026);
        int effYear = extractYearFromPeriod(normalizedPeriod, 2026);
        Integer actorId = body != null && body.get("actor_id") instanceof Number ? ((Number) body.get("actor_id")).intValue() : null;
        return batchLedgerService.executeRestoreBatch(
            "T1.01", normalizedPeriod, KpiSourcePrecedenceService.PROFILE_DEPT_LONG,
            KpiShortFormController.ShortShape.RATIO, body,
            outcome -> recomputeSummaryFromActiveBatchesT101(normalizedPeriod, effYear, outcome.activeBatches, outcome.aggregate, actorId),
            () -> buildT101DataPayload(effYear, normalizedPeriod)
        );
    }

    private int extractYearFromPeriod(String normalizedPeriod, int fallbackYear) {
        if (normalizedPeriod != null) {
            Matcher m = Pattern.compile("(20\\d{2})").matcher(normalizedPeriod);
            if (m.find()) return Integer.parseInt(m.group(1));
        }
        return fallbackYear;
    }

    private String majorNaturalKeyT101(String campus, String majorCode, String progType) {
        String c = campus != null ? campus.trim().toUpperCase(Locale.ROOT) : "BVH";
        String m = majorCode != null ? majorCode.trim().toUpperCase(Locale.ROOT) : "";
        String p = progType != null ? progType.trim().toLowerCase(Locale.ROOT) : "";
        return m.isEmpty() ? "" : (c + "|" + m + "|" + p);
    }

    private Map<String, Set<String>> loadExistingMajorKeysByBatchT101(String pCode, List<KpiBatchLedgerService.BatchRecord> activeBatches) {
        Map<String, Set<String>> map = new LinkedHashMap<>();
        List<String> ids = KpiBatchLedgerService.extractActiveBatchIds(activeBatches);
        if (ids.isEmpty()) return map;
        Object[] args = new Object[ids.size() + 1];
        args[0] = pCode;
        for (int i = 0; i < ids.size(); i++) args[i + 1] = ids.get(i);
        try {
            for (Map<String, Object> r : jdbcTemplate.queryForList(
                    "SELECT batch_id, campus_code, major_code, program_type FROM dbo.kpi_t101_major_enrollment WHERE period_code = ? AND batch_id IN ("
                            + KpiBatchLedgerService.buildInPlaceholders(ids.size()) + ")", args)) {
                String bId = Objects.toString(r.get("batch_id"), "");
                String k = majorNaturalKeyT101(
                    Objects.toString(r.get("campus_code"), ""),
                    Objects.toString(r.get("major_code"), ""),
                    Objects.toString(r.get("program_type"), "")
                );
                if (!bId.isEmpty() && !k.isEmpty()) map.computeIfAbsent(bId, x -> new HashSet<>()).add(k);
            }
        } catch (Exception e) {
            log.debug("loadExistingMajorKeysByBatchT101 notice: {}", e.getMessage());
        }
        return map;
    }

    private void ensureLegacySeededT101(String periodCode, int year) {
        if (batchLedgerService == null) return;
        try {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT TOP 1 period_code, admission_year, target_quota, enrolled_count, enrollment_rate, notes, uploaded_by, batch_id " +
                "FROM dbo.kpi_t101_admission_data WHERE period_code = ? AND unit_type = 'INSTITUTION' ORDER BY id DESC", periodCode);
            if (rows.isEmpty()) return;
            Map<String, Object> r = rows.get(0);
            int quota = r.get("target_quota") instanceof Number ? ((Number) r.get("target_quota")).intValue() : 0;
            int enrolled = r.get("enrolled_count") instanceof Number ? ((Number) r.get("enrolled_count")).intValue() : 0;
            double rate = r.get("enrollment_rate") instanceof Number ? ((Number) r.get("enrollment_rate")).doubleValue() : 0.0;
            batchLedgerService.ensureLegacyRosterSeeded(
                "T1.01", periodCode, String.valueOf(year),
                KpiSourcePrecedenceService.PROFILE_DEPT_LONG, Objects.toString(r.get("batch_id"), "LEGACY_T101_" + periodCode),
                KpiShortFormController.ShortShape.RATIO, (double) enrolled, (double) quota, rate, 1,
                "EXCEL_UPLOAD", null, Objects.toString(r.get("notes"), null),
                r.get("uploaded_by") instanceof Number ? ((Number) r.get("uploaded_by")).intValue() : null
            );
        } catch (Exception e) {
            log.debug("ensureLegacySeededT101 notice: {}", e.getMessage());
        }
    }

    private ResponseEntity<String> handleMultiBatchDetailedT101(
            String normalizedPeriod, int year, UnitStats allTotal, List<MajorEnrollmentRow> majorRows,
            byte[] fileBytes, String originalFilename, Integer uploadedBy, String uploadedByName,
            KpiBatchLedgerService.UploadMode requestedMode, String targetBatchId, String batchLabel,
            String sourceOrgId, String sourceOrgName, String duplicateStrategy, boolean sharedDenominator,
            boolean dryRun, boolean confirmWarnings) {
        if (!dryRun && batchLedgerService.isPeriodApproved("T1.01", normalizedPeriod)) {
            return KpiBatchLedgerService.buildPeriodApprovedResponse("T1.01", normalizedPeriod);
        }
        ensureLegacySeededT101(normalizedPeriod, year);
        List<KpiBatchLedgerService.BatchRecord> activeBatches = batchLedgerService.listBatches(
            "T1.01", normalizedPeriod, KpiSourcePrecedenceService.PROFILE_DEPT_LONG, false);
        boolean skipDuplicates = !"KEEP_NEW".equalsIgnoreCase(duplicateStrategy);
        KpiBatchLedgerService.RosterOverlapResult overlap = null;
        List<MajorEnrollmentRow> effectiveMajors = new ArrayList<>(majorRows);

        if (!effectiveMajors.isEmpty() && !activeBatches.isEmpty() && requestedMode != KpiBatchLedgerService.UploadMode.REPLACE_ALL) {
            Map<String, String> incomingKeys = new LinkedHashMap<>();
            for (MajorEnrollmentRow m : effectiveMajors) {
                String k = majorNaturalKeyT101(m.campusCode, m.majorCode, m.programType);
                if (!k.isEmpty()) incomingKeys.put(k, m.majorName != null ? m.majorName : m.majorCode);
            }
            String excludeId = requestedMode == KpiBatchLedgerService.UploadMode.REPLACE_BATCH ? targetBatchId : null;
            overlap = KpiBatchLedgerService.detectRosterOverlap(incomingKeys, loadExistingMajorKeysByBatchT101(normalizedPeriod, activeBatches), activeBatches, excludeId);
        }

        int effEnrolled = allTotal.enrolledCount;
        int effQuota = allTotal.targetQuota;
        if (overlap != null && overlap.duplicateCount > 0 && skipDuplicates && (requestedMode == null || requestedMode == KpiBatchLedgerService.UploadMode.APPEND)) {
            List<MajorEnrollmentRow> filtered = new ArrayList<>();
            int enr = 0, qta = 0;
            for (MajorEnrollmentRow m : effectiveMajors) {
                if (!overlap.duplicateKeys.contains(majorNaturalKeyT101(m.campusCode, m.majorCode, m.programType))) {
                    filtered.add(m);
                    enr += m.enrolledCount;
                    qta += m.targetQuota;
                }
            }
            effectiveMajors = filtered;
            effEnrolled = enr;
            effQuota = qta;
        }
        double effRate = effQuota > 0 ? Math.round((effEnrolled * 100.0 / effQuota) * 100.0) / 100.0 : 0.0;

        KpiBatchLedgerService.IncomingBatch incoming = new KpiBatchLedgerService.IncomingBatch();
        incoming.kpiCode = "T1.01";
        incoming.periodCode = normalizedPeriod;
        incoming.reportPeriodLabel = String.valueOf(year);
        incoming.inputProfile = KpiSourcePrecedenceService.PROFILE_DEPT_LONG;
        incoming.shortShape = KpiShortFormController.ShortShape.RATIO;
        incoming.numerator = (double) effEnrolled;
        incoming.denominator = (double) effQuota;
        incoming.sharedDenominator = sharedDenominator;
        incoming.computedValue = effRate;
        incoming.rowCount = Math.max(effectiveMajors.size(), 1);
        incoming.sourceMode = "EXCEL_UPLOAD";
        incoming.batchLabel = batchLabel;
        incoming.sourceOrgId = sourceOrgId;
        incoming.sourceOrgName = sourceOrgName;
        incoming.fileName = originalFilename;
        incoming.fileSha256 = KpiBatchLedgerService.computeSha256(fileBytes);
        incoming.uploadedBy = uploadedBy;
        incoming.uploadedByName = uploadedByName;

        KpiBatchLedgerService.PreviewReport preview = batchLedgerService.evaluatePreview(incoming, requestedMode, targetBatchId, activeBatches);
        if (overlap != null && overlap.duplicateCount > 0 && (requestedMode == null || requestedMode == KpiBatchLedgerService.UploadMode.APPEND)) {
            KpiBatchLedgerService.attachRosterOverlapWarning(preview, overlap, "ngành tuyển sinh");
        }
        if (dryRun) {
            return KpiBatchLedgerService.buildPreviewResponse("T1.01", normalizedPeriod, String.valueOf(year), "%", batchLedgerService.isPeriodApproved("T1.01", normalizedPeriod), preview);
        }
        if (preview.requiresModeSelection) {
            return KpiBatchLedgerService.buildModeRequiredResponse(normalizedPeriod, activeBatches.size(), preview);
        }
        if (preview.hasHardErrors()) {
            return ResponseEntity.badRequest().body(new JSONObject().put("status", "ERROR").put("message", preview.hardErrors.get(0).message).put("preview", KpiBatchLedgerService.previewToJson(preview)).toString());
        }
        if (preview.hasWarnings() && !confirmWarnings) {
            return KpiBatchLedgerService.buildWarningsConflictResponse(normalizedPeriod, preview);
        }

        List<String> ackCodes = new ArrayList<>();
        for (KpiBatchLedgerService.GuardrailIssue w : preview.warnings) ackCodes.add(w.code);
        KpiBatchLedgerService.CommitOutcome committed = batchLedgerService.commitBatch(incoming, preview.effectiveMode, targetBatchId, ackCodes);
        String committedBatchId = committed.createdBatch.batchId;

        if (!effectiveMajors.isEmpty()) {
            String insertMajorSql =
                "INSERT INTO dbo.kpi_t101_major_enrollment " +
                "(period_code, admission_year, campus_code, major_code, major_name, program_type, department_code, department_name, target_quota, enrolled_count, enrollment_rate, notes, batch_id) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
            final List<MajorEnrollmentRow> toInsert = effectiveMajors;
            jdbcTemplate.batchUpdate(insertMajorSql, new BatchPreparedStatementSetter() {
                @Override
                public void setValues(PreparedStatement ps, int i) throws SQLException {
                    MajorEnrollmentRow m = toInsert.get(i);
                    ps.setString(1, m.periodCode);
                    ps.setInt(2, m.admissionYear);
                    ps.setString(3, m.campusCode);
                    ps.setString(4, m.majorCode);
                    ps.setString(5, m.majorName);
                    ps.setString(6, m.programType);
                    ps.setString(7, m.departmentCode);
                    ps.setString(8, m.departmentName);
                    ps.setInt(9, m.targetQuota);
                    ps.setInt(10, m.enrolledCount);
                    ps.setBigDecimal(11, java.math.BigDecimal.valueOf(m.enrollmentRate));
                    ps.setString(12, m.notes);
                    ps.setString(13, committedBatchId);
                }
                @Override
                public int getBatchSize() { return toInsert.size(); }
            });
        }

        recomputeSummaryFromActiveBatchesT101(normalizedPeriod, year, committed.activeBatches, committed.aggregate, uploadedBy);
        JSONObject payload = buildT101DataPayload(year, normalizedPeriod);
        payload.put("status", "SUCCESS")
            .put("operation_id", committed.operationId)
            .put("upload_mode", committed.uploadMode.name())
            .put("active_batch_count", committed.activeBatches.size())
            .put("batch_id", committedBatchId)
            .put("file_name", originalFilename)
            .put("message", committed.activeBatches.size() > 1
                ? String.format("Đã cập nhật Đợt #%d cho T1.01 (tổng hợp %d đợt = %.2f%%).", committed.createdBatch.batchNo, committed.activeBatches.size(), committed.aggregate.computedValue)
                : String.format("Tải lên và tính toán chỉ số KPI T1.01 thành công (%.2f%%).", effRate));
        return ResponseEntity.ok(payload.toString());
    }

    private void recomputeSummaryFromActiveBatchesT101(String normalizedPeriod, int year,
            List<KpiBatchLedgerService.BatchRecord> activeBatches, KpiBatchLedgerService.AggregateSnapshot agg, Integer actorId) {
        jdbcTemplate.update("DELETE FROM dbo.kpi_t101_admission_data WHERE period_code = ?", normalizedPeriod);
        if (activeBatches == null || activeBatches.isEmpty() || agg == null || agg.computedValue == null) {
            if (kpiExtendService != null) { try { kpiExtendService.invalidateKpisWithAssignmentsCache(); } catch (Exception ignore) {} }
            return;
        }
        KpiBatchLedgerService.BatchRecord latest = activeBatches.get(activeBatches.size() - 1);
        List<String> activeIds = KpiBatchLedgerService.extractActiveBatchIds(activeBatches);
        List<Map<String, Object>> activeMajors = Collections.emptyList();
        if (!activeIds.isEmpty()) {
            Object[] args = new Object[activeIds.size() + 1];
            args[0] = normalizedPeriod;
            for (int i = 0; i < activeIds.size(); i++) args[i + 1] = activeIds.get(i);
            activeMajors = jdbcTemplate.queryForList(
                "SELECT campus_code, department_code, department_name, target_quota, enrolled_count FROM dbo.kpi_t101_major_enrollment " +
                "WHERE period_code = ? AND batch_id IN (" + KpiBatchLedgerService.buildInPlaceholders(activeIds.size()) + ")", args);
        }

        List<UnitStats> summaryRows = new ArrayList<>();
        UnitStats allTotal = new UnitStats("ALL", "INSTITUTION", "Toàn Học viện");
        allTotal.campus = "ALL";
        allTotal.enrolledCount = agg.numerator != null ? (int) Math.round(agg.numerator) : 0;
        allTotal.targetQuota = agg.denominator != null ? (int) Math.round(agg.denominator) : 0;
        allTotal.enrollmentRate = agg.computedValue;
        summaryRows.add(allTotal);

        if (!activeMajors.isEmpty()) {
            UnitStats bvhTotal = new UnitStats("BVH", "CAMPUS", "Cơ sở Hà Nội (BVH)");
            UnitStats bvsTotal = new UnitStats("BVS", "CAMPUS", "Cơ sở TP.HCM (BVS)");
            Map<String, UnitStats> deptMap = new LinkedHashMap<>();
            for (Map<String, Object> m : activeMajors) {
                String campus = Objects.toString(m.get("campus_code"), "BVH");
                String dCode = Objects.toString(m.get("department_code"), "KHOA_CHUNG");
                String dName = Objects.toString(m.get("department_name"), dCode);
                int q = m.get("target_quota") instanceof Number ? ((Number) m.get("target_quota")).intValue() : 0;
                int e = m.get("enrolled_count") instanceof Number ? ((Number) m.get("enrolled_count")).intValue() : 0;
                UnitStats ds = deptMap.computeIfAbsent(dCode, k -> new UnitStats(k, "DEPARTMENT", dName));
                ds.campus = campus;
                ds.targetQuota += q;
                ds.enrolledCount += e;
                if ("BVH".equalsIgnoreCase(campus)) { bvhTotal.targetQuota += q; bvhTotal.enrolledCount += e; }
                else { bvsTotal.targetQuota += q; bvsTotal.enrolledCount += e; }
            }
            bvhTotal.calculateRate();
            bvsTotal.calculateRate();
            for (UnitStats ds : deptMap.values()) ds.calculateRate();
            summaryRows.add(bvhTotal);
            summaryRows.add(bvsTotal);
            summaryRows.addAll(deptMap.values());
        }

        String insertSummarySql =
            "INSERT INTO dbo.kpi_t101_admission_data " +
            "(period_code, admission_year, campus, unit_type, unit_code, unit_name, target_quota, enrolled_count, enrollment_rate, notes, uploaded_by, batch_id) " +
            "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        jdbcTemplate.batchUpdate(insertSummarySql, new BatchPreparedStatementSetter() {
            @Override
            public void setValues(PreparedStatement ps, int i) throws SQLException {
                UnitStats u = summaryRows.get(i);
                ps.setString(1, normalizedPeriod);
                ps.setInt(2, year);
                ps.setString(3, u.campus);
                ps.setString(4, u.unitType);
                ps.setString(5, u.unitCode);
                ps.setString(6, u.unitName);
                ps.setInt(7, u.targetQuota);
                ps.setInt(8, u.enrolledCount);
                ps.setBigDecimal(9, java.math.BigDecimal.valueOf(u.enrollmentRate));
                ps.setString(10, u.notes);
                if (actorId != null) ps.setInt(11, actorId); else ps.setNull(11, Types.INTEGER);
                ps.setString(12, latest.batchId);
            }
            @Override
            public int getBatchSize() { return summaryRows.size(); }
        });

        String calcNote = activeBatches.size() > 1
            ? String.format("Tổng hợp từ %d đợt: Năm %d nhập học %,d / %,d chỉ tiêu → Tỷ lệ T1.01: %.2f%%.",
                activeBatches.size(), year, allTotal.enrolledCount, allTotal.targetQuota, allTotal.enrollmentRate)
            : String.format("[Từ tệp \"%s\"]: Năm %d — Nhập học thực tế %,d / %,d chỉ tiêu tuyển sinh → Tỷ lệ T1.01: %.2f%%.",
                latest.fileName != null ? latest.fileName : "Excel", year, allTotal.enrolledCount, allTotal.targetQuota, allTotal.enrollmentRate);
        syncToKpiDataPoints(year, normalizedPeriod, allTotal.enrollmentRate, calcNote);
    }

    private JSONObject buildT101DataPayload(int year, String normalizedPeriod) {
        JSONObject result = new JSONObject();

        List<String> activeBatchIds = Collections.emptyList();
        if (batchLedgerService != null) {
            ensureLegacySeededT101(normalizedPeriod, year);
            activeBatchIds = KpiBatchLedgerService.extractActiveBatchIds(
                batchLedgerService.listBatches("T1.01", normalizedPeriod, KpiSourcePrecedenceService.PROFILE_DEPT_LONG, false)
            );
        }

        // Summary rows
        String summarySql =
            "SELECT period_code, admission_year, campus, unit_type, unit_code, unit_name, " +
            "       target_quota, enrolled_count, enrollment_rate, notes, uploaded_at, batch_id " +
            "FROM dbo.kpi_t101_admission_data " +
            "WHERE period_code = ? OR admission_year = ? " +
            "ORDER BY CASE unit_type WHEN 'INSTITUTION' THEN 1 WHEN 'CAMPUS' THEN 2 ELSE 3 END, campus, unit_name";

        List<Map<String, Object>> summaryList = jdbcTemplate.queryForList(summarySql, normalizedPeriod, year);

        // Major rows
        List<Map<String, Object>> majorList;
        if (batchLedgerService != null && !activeBatchIds.isEmpty()) {
            Object[] args = new Object[activeBatchIds.size() + 1];
            args[0] = normalizedPeriod;
            for (int i = 0; i < activeBatchIds.size(); i++) args[i + 1] = activeBatchIds.get(i);
            majorList = jdbcTemplate.queryForList(
                "SELECT id, period_code, admission_year, campus_code, major_code, major_name, " +
                "       program_type, department_code, department_name, target_quota, enrolled_count, " +
                "       enrollment_rate, notes, batch_id " +
                "FROM dbo.kpi_t101_major_enrollment " +
                "WHERE period_code = ? AND batch_id IN (" + KpiBatchLedgerService.buildInPlaceholders(activeBatchIds.size()) + ") " +
                "ORDER BY campus_code, program_type, major_code", args);
        } else if (batchLedgerService != null && summaryList.isEmpty()) {
            majorList = Collections.emptyList();
        } else {
            String majorSql =
                "SELECT id, period_code, admission_year, campus_code, major_code, major_name, " +
                "       program_type, department_code, department_name, target_quota, enrolled_count, " +
                "       enrollment_rate, notes, batch_id " +
                "FROM dbo.kpi_t101_major_enrollment " +
                "WHERE period_code = ? OR admission_year = ? " +
                "ORDER BY campus_code, program_type, major_code";
            majorList = jdbcTemplate.queryForList(majorSql, normalizedPeriod, year);
        }

        JSONObject campusJson = new JSONObject();
        JSONArray deptArr = new JSONArray();
        double instRate = 0.0;
        int totalEnrolled = 0;
        int totalQuota = 0;
        int storedYear = year;

        for (Map<String, Object> r : summaryList) {
            String uType = (String) r.get("unit_type");
            String uCode = (String) r.get("unit_code");
            JSONObject uObj = mapToUnitJson(r);

            if ("INSTITUTION".equalsIgnoreCase(uType)) {
                campusJson.put("all", uObj);
                Number yNum = (Number) r.get("admission_year");
                if (yNum != null && yNum.intValue() > 0) storedYear = yNum.intValue();
                Number rateNum = (Number) r.get("enrollment_rate");
                if (rateNum != null) instRate = rateNum.doubleValue();
                Number eNum = (Number) r.get("enrolled_count");
                if (eNum != null) totalEnrolled = eNum.intValue();
                Number qNum = (Number) r.get("target_quota");
                if (qNum != null) totalQuota = qNum.intValue();
            } else if ("CAMPUS".equalsIgnoreCase(uType)) {
                if ("BVH".equalsIgnoreCase(uCode)) campusJson.put("bvh", uObj);
                else if ("BVS".equalsIgnoreCase(uCode)) campusJson.put("bvs", uObj);
            } else if ("DEPARTMENT".equalsIgnoreCase(uType)) {
                deptArr.put(uObj);
            }
        }

        JSONArray majorsArr = new JSONArray();
        for (Map<String, Object> m : majorList) {
            JSONObject mo = new JSONObject();
            mo.put("id", m.get("id"));
            mo.put("campus", m.get("campus_code"));
            mo.put("majorCode", m.get("major_code"));
            mo.put("majorName", m.get("major_name"));
            mo.put("programType", m.get("program_type"));
            mo.put("department", m.get("department_name"));
            mo.put("targetQuota", m.get("target_quota"));
            mo.put("enrolledCount", m.get("enrolled_count"));
            mo.put("enrollmentRate", m.get("enrollment_rate"));
            mo.put("notes", m.get("notes"));
            majorsArr.put(mo);
        }

        boolean hasData = !summaryList.isEmpty();
        boolean isDetailed = majorsArr.length() > 0 || deptArr.length() > 0 || campusJson.has("bvh") || campusJson.has("bvs");

        result.put("status", "SUCCESS");
        result.put("has_data", hasData);
        result.put("mode", isDetailed ? "DETAILED" : "SIMPLE");
        result.put("period_code", normalizedPeriod);
        result.put("admission_year", storedYear);
        result.put("kpi_code", "T1.01");
        result.put("institutional_rate", instRate);
        result.put("total_enrolled", totalEnrolled);
        result.put("total_quota", totalQuota);
        result.put("campus_summary", campusJson);
        result.put("departments", deptArr);
        result.put("majors", majorsArr);
        if (hasData) {
            result.put("calc_note", String.format("Năm %d — Nhập học thực tế %,d / %,d chỉ tiêu → Tỷ lệ T1.01: %.2f%%.", storedYear, totalEnrolled, totalQuota, instRate));
        }
        if (batchLedgerService != null) {
            batchLedgerService.appendBatchFieldsToDataResponse(result, "T1.01", normalizedPeriod, KpiSourcePrecedenceService.PROFILE_DEPT_LONG);
        }
        return result;
    }

    // -------------------------------------------------------------------------
    // Helper: Sync to kpi_data_points
    // -------------------------------------------------------------------------
    private void syncToKpiDataPoints(int year, String periodCode, double actualValue, String notes) {
        try {
            // Find kpi_id for T1.01
            Integer kpiId = null;
            try {
                kpiId = jdbcTemplate.queryForObject(
                    "SELECT TOP 1 kpi_id FROM dbo.kpi_definitions WHERE kpi_code = 'T1.01' AND (is_deleted = 0 OR is_deleted IS NULL)",
                    Integer.class
                );
            } catch (Exception ignore) {}

            if (kpiId == null) {
                kpiId = 1; // Fallback standard default kpi_id for T1.01
            }

            // Determine period_id
            Integer periodId = null;
            try {
                periodId = jdbcTemplate.queryForObject(
                    "SELECT TOP 1 period_id FROM dbo.timeline WHERE period = ? OR period LIKE ?",
                    Integer.class, periodCode, "%" + year + "%"
                );
            } catch (Exception ignore) {}

            if (periodId == null) {
                try {
                    periodId = jdbcTemplate.queryForObject("SELECT TOP 1 period_id FROM dbo.timeline ORDER BY period_id DESC", Integer.class);
                } catch (Exception ignore) {}
            }
            if (periodId == null) periodId = 1;

            // Check if record exists in kpi_data_points (respecting period manual lock)
            String checkSql = "SELECT TOP 1 data_id, is_auto_locked FROM dbo.kpi_data_points WHERE kpi_id = ? AND period_id = ? AND department_id IS NULL ORDER BY data_id DESC";
            List<Map<String, Object>> existingRows = jdbcTemplate.queryForList(checkSql, kpiId, periodId);

            if (!existingRows.isEmpty()) {
                Map<String, Object> existing = existingRows.get(0);
                int dataId = ((Number) existing.get("data_id")).intValue();
                boolean isLocked = existing.get("is_auto_locked") != null &&
                        (Boolean.TRUE.equals(existing.get("is_auto_locked")) || "1".equals(existing.get("is_auto_locked").toString()));
                if (isLocked) {
                    log.info("Auto-sync IGNORED for KPI T1.01 period {}: Period is locked by manual entry.", periodId);
                } else {
                    String updateSql = "UPDATE dbo.kpi_data_points SET actual_value = ?, updated_at = GETDATE(), notes = ?, entry_source = 'AUTOMATED_SYNC', updated_by_system = 'KpiT101Controller' WHERE data_id = ? AND (is_auto_locked = 0 OR is_auto_locked IS NULL)";
                    jdbcTemplate.update(updateSql, actualValue, notes, dataId);
                    log.info("Updated kpi_data_points (data_id: {}) for KPI T1.01: {}%", dataId, actualValue);
                }
            } else {
                String insertSql = "INSERT INTO dbo.kpi_data_points (kpi_id, period_id, actual_value, updated_at, status_id, notes, entry_source, updated_by_system, is_auto_locked) VALUES (?, ?, ?, GETDATE(), 5, ?, 'AUTOMATED_SYNC', 'KpiT101Controller', 0)";
                jdbcTemplate.update(insertSql, kpiId, periodId, actualValue, notes);
                log.info("Inserted new kpi_data_points for KPI T1.01: {}%", actualValue);
            }

            // Invalidate cache if service is present
            if (kpiExtendService != null) {
                try {
                    kpiExtendService.invalidateKpisWithAssignmentsCache();
                } catch (Exception ignore) {}
            }

        } catch (Exception e) {
            log.warn("Could not sync KPI T1.01 to kpi_data_points: {}", e.getMessage());
        }
    }

    // -------------------------------------------------------------------------
    // Helper Classes & Parsing Methods
    // -------------------------------------------------------------------------
    private static class MajorEnrollmentRow {
        String periodCode;
        int admissionYear;
        String campusCode;
        String majorCode;
        String majorName;
        String programType;
        String departmentCode;
        String departmentName;
        int targetQuota = 0;
        int enrolledCount = 0;
        double enrollmentRate = 0.0;
        String notes;
        String batchId;
    }

    private static class UnitStats {
        String unitCode;
        String unitType;
        String unitName;
        String campus = "ALL";
        int targetQuota = 0;
        int enrolledCount = 0;
        double enrollmentRate = 0.0;
        String notes;

        UnitStats(String unitCode, String unitType, String unitName) {
            this.unitCode = unitCode;
            this.unitType = unitType;
            this.unitName = unitName;
        }

        void calculateRate() {
            this.enrollmentRate = this.targetQuota > 0
                ? Math.round((this.enrolledCount * 100.0 / this.targetQuota) * 100.0) / 100.0
                : 0.0;
        }
    }

    private boolean hasCellValue(Row row, int col) {
        if (row == null || col < 0) return false;
        Cell cell = row.getCell(col);
        if (cell == null) return false;
        CellType type = cell.getCellType();
        if (type == CellType.BLANK) return false;
        if (type == CellType.STRING) return !cell.getStringCellValue().trim().isEmpty();
        return type == CellType.NUMERIC || type == CellType.FORMULA;
    }

    private String getCellString(Row row, int col) {
        if (row == null || col < 0) return "";
        Cell cell = row.getCell(col);
        if (cell == null) return "";
        try {
            switch (cell.getCellType()) {
                case STRING: return cell.getStringCellValue().trim();
                case NUMERIC: return String.valueOf((long) cell.getNumericCellValue());
                case FORMULA: return cell.getCellFormula();
                default: return "";
            }
        } catch (Exception e) {
            return "";
        }
    }

    private int getCellInt(Row row, int col, FormulaEvaluator evaluator) {
        if (row == null || col < 0) return 0;
        Cell cell = row.getCell(col);
        if (cell == null) return 0;
        try {
            CellType type = cell.getCellType();
            if (type == CellType.FORMULA && evaluator != null) {
                CellValue cv = evaluator.evaluate(cell);
                if (cv != null) {
                    if (cv.getCellType() == CellType.NUMERIC) return (int) Math.round(cv.getNumberValue());
                    if (cv.getCellType() == CellType.STRING) return parseSafeInt(cv.getStringValue());
                }
            } else if (type == CellType.NUMERIC) {
                return (int) Math.round(cell.getNumericCellValue());
            } else if (type == CellType.STRING) {
                return parseSafeInt(cell.getStringCellValue());
            }
        } catch (Exception e) {
            try {
                return (int) Math.round(cell.getNumericCellValue());
            } catch (Exception ignore) {}
        }
        return 0;
    }

    private int parseSafeInt(String s) {
        if (s == null) return 0;
        String clean = s.replaceAll("[^0-9]", "");
        if (clean.isEmpty()) return 0;
        try {
            return Integer.parseInt(clean);
        } catch (Exception e) {
            return 0;
        }
    }

    private String buildDeptCode(String deptName) {
        if (deptName == null || deptName.isEmpty()) return "KHOA_CHUNG";
        String n = deptName.toLowerCase();
        if (n.contains("quốc tế") || n.contains("cie")) return "CIE";
        if (n.contains("an toàn thông tin")) return "KHOA_ATTT";
        if (n.contains("đa phương tiện")) return "KHOA_DPT";
        if (n.contains("marketing")) return "KHOA_MKT";
        if (n.contains("công nghệ thông tin 1") || (n.contains("cntt") && n.contains("1"))) return "KHOA_CNTT_1";
        if (n.contains("công nghệ thông tin 2") || (n.contains("cntt") && n.contains("2"))) return "KHOA_CNTT_2";
        if (n.contains("viễn thông 1")) return "KHOA_VT_1";
        if (n.contains("viễn thông 2")) return "KHOA_VT_2";
        if (n.contains("điện tử 1")) return "KHOA_DT_1";
        if (n.contains("điện tử 2")) return "KHOA_DT_2";
        if (n.contains("quản trị kinh doanh 1") || (n.contains("qtkd") && n.contains("1"))) return "KHOA_QTKD_1";
        if (n.contains("quản trị kinh doanh 2") || (n.contains("qtkd") && n.contains("2"))) return "KHOA_QTKD_2";
        if (n.contains("tài chính kế toán 1") || (n.contains("kế toán") && n.contains("1"))) return "KHOA_TCKT_1";
        if (n.contains("tài chính kế toán 2") || (n.contains("kế toán") && n.contains("2"))) return "KHOA_TCKT_2";
        return "KHOA_CHUNG";
    }

    private String resolveDepartment(String campus, String majorCode, String majorName, String progType) {
        String c = majorCode != null ? majorCode.toUpperCase() : "";
        String n = majorName != null ? majorName.toLowerCase() : "";

        if (c.contains("LK") || n.contains("liên kết")) {
            return "Trung tâm Đào tạo Quốc tế (CIE)";
        }
        if (c.contains("7480202") || c.contains("8480202") || n.contains("an toàn thông tin")) {
            return "BVH".equals(campus) ? "Khoa An toàn Thông tin" : "Khoa Công nghệ Thông tin 2";
        }
        if (c.contains("7480201") || c.contains("7480101") || c.contains("7480102") || c.contains("7480107") ||
            c.contains("8480101") || c.contains("8480104") || n.contains("công nghệ thông tin") ||
            n.contains("trí tuệ nhân tạo") || n.contains("khoa học dữ liệu") || n.contains("kỹ thuật dữ liệu")) {
            return "BVH".equals(campus) ? "Khoa Công nghệ Thông tin 1" : "Khoa Công nghệ Thông tin 2";
        }
        if (c.contains("7520207") || c.contains("7520208") || c.contains("8520208") ||
            n.contains("viễn thông") || n.contains("iot") || n.contains("hàng không")) {
            return "BVH".equals(campus) ? "Khoa Viễn thông 1" : "Khoa Viễn thông 2";
        }
        if (c.contains("7510301") || c.contains("7520216") || c.contains("8520203") ||
            n.contains("điện tử") || n.contains("vi mạch") || n.contains("tự động hóa") || n.contains("robot")) {
            return "BVH".equals(campus) ? "Khoa Kỹ thuật Điện tử 1" : "Khoa Kỹ thuật Điện tử 2";
        }
        if (c.contains("7320101") || c.contains("7320104") || c.contains("7329001") ||
            n.contains("báo chí") || n.contains("truyền thông") || n.contains("game") || n.contains("văn hóa")) {
            return "Khoa Đa phương tiện";
        }
        if (c.contains("7340115") || n.contains("marketing") || n.contains("quan hệ công chúng")) {
            return "BVH".equals(campus) ? "Khoa Marketing" : "Khoa Quản trị Kinh doanh 2";
        }
        if (c.contains("7340101") || c.contains("7340122") || n.contains("quản trị kinh doanh") ||
            n.contains("thương mại điện tử") || n.contains("logistics")) {
            return "BVH".equals(campus) ? "Khoa Quản trị Kinh doanh 1" : "Khoa Quản trị Kinh doanh 2";
        }
        if (c.contains("7340301") || c.contains("7340201") || c.contains("7340205") ||
            n.contains("kế toán") || n.contains("tài chính") || n.contains("fintech")) {
            return "BVH".equals(campus) ? "Khoa Tài chính Kế toán 1" : "Khoa Tài chính Kế toán 2";
        }
        return "BVH".equals(campus) ? "Khoa Quản trị Kinh doanh 1" : "Khoa Quản trị Kinh doanh 2";
    }

    private JSONObject unitStatsToJson(UnitStats u) {
        JSONObject obj = new JSONObject();
        obj.put("unitCode", u.unitCode);
        obj.put("unitType", u.unitType);
        obj.put("unitName", u.unitName);
        obj.put("campus", u.campus);
        obj.put("targetQuota", u.targetQuota);
        obj.put("enrolledCount", u.enrolledCount);
        obj.put("enrollmentRate", u.enrollmentRate);
        return obj;
    }

    private JSONObject mapToUnitJson(Map<String, Object> r) {
        JSONObject obj = new JSONObject();
        obj.put("unitCode", r.get("unit_code"));
        obj.put("unitType", r.get("unit_type"));
        obj.put("unitName", r.get("unit_name"));
        obj.put("campus", r.get("campus"));
        obj.put("targetQuota", r.get("target_quota"));
        obj.put("enrolledCount", r.get("enrolled_count"));
        obj.put("enrollmentRate", r.get("enrollment_rate"));
        obj.put("notes", r.get("notes"));
        return obj;
    }
}
