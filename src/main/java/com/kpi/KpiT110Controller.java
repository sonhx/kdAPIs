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

import java.io.File;
import java.io.InputStream;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Types;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * KpiT110Controller - REST endpoints for KPI T1.10
 * "Tỷ lệ SV đạt giải thưởng học thuật" = Số SV đạt giải / tổng SV × 100%
 * Chu kỳ: Năm học (School Year, e.g. SCHOOLYEAR_2025-2026)
 * Đơn vị đầu mối: P. QLKHCN & HTQT
 */
@RestController
@RequestMapping({"/api/kpi/t110", "/kpi/t110"})
public class KpiT110Controller {

    private static final Logger log = LoggerFactory.getLogger(KpiT110Controller.class);
    private static final String TEMPLATE_FILENAME = "mau_t110_sv_dat_giai_hoc_thuat.xlsx";

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired(required = false)
    private kpiExtend kpiExtendService;

    @PostConstruct
    public void initTable() {
        // Tables dbo.kpi_t110_award_summary and dbo.kpi_t110_award_details are managed via migration V52.
    }

    private String normalizeSchoolYear(String raw) {
        if (raw == null) return null;
        String clean = raw.trim();
        Matcher m = Pattern.compile("(\\d{4})\\s*[-_–]\\s*(\\d{4})").matcher(clean);
        if (m.find()) {
            return m.group(1) + "-" + m.group(2);
        }
        return null;
    }

    private String normalizePeriod(String period, String fallbackSchoolYear) {
        if (period != null && !period.trim().isEmpty()) {
            String sy = normalizeSchoolYear(period);
            if (sy != null) {
                return "SCHOOLYEAR_" + sy;
            }
            return period.trim().toUpperCase();
        }
        if (fallbackSchoolYear != null) {
            return "SCHOOLYEAR_" + fallbackSchoolYear;
        }
        return "SCHOOLYEAR_2025-2026";
    }

    // -------------------------------------------------------------------------
    // 1. GET /kpi/t110/template
    // -------------------------------------------------------------------------
    @GetMapping("/template")
    public ResponseEntity<byte[]> downloadTemplate() {
        try {
            String[] possiblePaths = {
                "e:/eclipse-workspace/qa-ims/apps/qa-dashboard/public/templates/" + TEMPLATE_FILENAME,
                "public/templates/" + TEMPLATE_FILENAME
            };

            for (String p : possiblePaths) {
                File f = new File(p);
                if (f.exists() && f.canRead()) {
                    byte[] data = Files.readAllBytes(Paths.get(p));
                    HttpHeaders headers = new HttpHeaders();
                    headers.setContentType(MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"));
                    headers.set(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + TEMPLATE_FILENAME + "\"");
                    headers.setContentLength(data.length);
                    return ResponseEntity.ok().headers(headers).body(data);
                }
            }
            return ResponseEntity.notFound().build();
        } catch (Exception e) {
            log.error("Error downloading T1.10 template", e);
            return ResponseEntity.internalServerError().build();
        }
    }

    // -------------------------------------------------------------------------
    // 2. POST /kpi/t110/upload
    // -------------------------------------------------------------------------
    @PostMapping(value = "/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<String> uploadAwardData(
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "period", required = false) String period,
            @RequestParam(value = "uploaded_by", required = false) Integer uploadedBy) {

        JSONObject result = new JSONObject();

        if (file == null || file.isEmpty()) {
            result.put("status", "ERROR");
            result.put("message", "Tệp Excel không được để trống.");
            return ResponseEntity.badRequest().body(result.toString());
        }

        String originalFilename = file.getOriginalFilename() != null ? file.getOriginalFilename() : TEMPLATE_FILENAME;
        String batchId = UUID.randomUUID().toString();

        try (InputStream is = file.getInputStream();
             Workbook workbook = WorkbookFactory.create(is)) {

            FormulaEvaluator evaluator = workbook.getCreationHelper().createFormulaEvaluator();
            Sheet summarySheet = workbook.getNumberOfSheets() > 0 ? workbook.getSheetAt(0) : null;

            if (summarySheet == null) {
                result.put("status", "ERROR");
                result.put("message", "Tệp Excel không chứa sheet dữ liệu hợp lệ.");
                return ResponseEntity.badRequest().body(result.toString());
            }

            // Parse optional Sheet 2: Danh sach SV dat giai
            Sheet detailSheet = findDetailSheet(workbook);
            Map<String, List<AwardDetailRow>> detailsByYear = new LinkedHashMap<>();
            if (detailSheet != null) {
                parseDetailSheet(detailSheet, evaluator, batchId, detailsByYear);
            }

            // Locate header row in Sheet 1 (contains "Năm học")
            int headerRowIdx = -1;
            int colStt = 0;
            int colYear = 1;
            int colTotalStudents = 2;
            int colAwardStudents = 3;
            int colTotalAwards = 4;
            int colIntl = 5;
            int colNatl = 6;
            int colUniv = 7;
            int colNotes = -1;

            for (int r = 0; r <= Math.min(15, summarySheet.getLastRowNum()); r++) {
                Row row = summarySheet.getRow(r);
                if (row == null) continue;
                for (int c = 0; c < row.getLastCellNum(); c++) {
                    String val = getCellString(row.getCell(c), evaluator).toLowerCase();
                    if (val.contains("năm học")) {
                        headerRowIdx = r;
                        colYear = c;
                        break;
                    }
                }
                if (headerRowIdx >= 0) {
                    for (int c = 0; c < row.getLastCellNum(); c++) {
                        String val = getCellString(row.getCell(c), evaluator).toLowerCase();
                        if (val.contains("stt")) colStt = c;
                        else if (val.contains("tổng sv") || val.contains("mẫu số")) colTotalStudents = c;
                        else if (val.contains("sv đạt giải") || val.contains("tử số")) colAwardStudents = c;
                        else if (val.contains("tổng số giải")) colTotalAwards = c;
                        else if (val.contains("quốc tế")) colIntl = c;
                        else if (val.contains("quốc gia")) colNatl = c;
                        else if (val.contains("học viện") || val.contains("trường")) colUniv = c;
                        else if (val.contains("ghi chú")) colNotes = c;
                    }
                    break;
                }
            }

            if (headerRowIdx < 0) {
                headerRowIdx = 4; // Fallback row 5 (0-based 4)
            }

            List<AwardSummaryRow> parsedSummaries = new ArrayList<>();
            List<String> validationErrors = new ArrayList<>();

            for (int r = headerRowIdx + 1; r <= summarySheet.getLastRowNum(); r++) {
                Row row = summarySheet.getRow(r);
                if (row == null) continue;

                String yearRaw = getCellString(row.getCell(colYear), evaluator);
                String sttRaw = getCellString(row.getCell(colStt), evaluator);
                if (sttRaw.toLowerCase().startsWith("ghi chú") || yearRaw.toLowerCase().startsWith("ghi chú")) {
                    break;
                }

                String schoolYear = normalizeSchoolYear(yearRaw);
                if (schoolYear == null) continue;

                String totalSvStr = getCellString(row.getCell(colTotalStudents), evaluator);
                String awardSvStr = getCellString(row.getCell(colAwardStudents), evaluator);
                List<AwardDetailRow> yearDetails = detailsByYear.getOrDefault(schoolYear, Collections.emptyList());

                // Skip completely blank summary rows (unless detail rows exist for that year)
                if (totalSvStr.isEmpty() && awardSvStr.isEmpty() && yearDetails.isEmpty()) {
                    continue;
                }

                Integer totalSvVal = parseNonNegativeInt(row.getCell(colTotalStudents), evaluator);
                if (totalSvVal == null || totalSvVal <= 0) {
                    validationErrors.add("Năm học " + schoolYear + ": Tổng SV toàn trường (mẫu số) phải là số nguyên dương (> 0).");
                    continue;
                }

                Integer awardSvVal = awardSvStr.isEmpty() ? null : parseNonNegativeInt(row.getCell(colAwardStudents), evaluator);
                Integer totalAwardsVal = parseNonNegativeInt(row.getCell(colTotalAwards), evaluator);
                Integer intlVal = parseNonNegativeInt(row.getCell(colIntl), evaluator);
                Integer natlVal = parseNonNegativeInt(row.getCell(colNatl), evaluator);
                Integer univVal = parseNonNegativeInt(row.getCell(colUniv), evaluator);

                // If Sheet 2 has details for this year, compute distinct student count & breakdowns as fallback
                if (!yearDetails.isEmpty()) {
                    Set<String> uniqueStudents = new HashSet<>();
                    int intlCount = 0;
                    int natlCount = 0;
                    int univCount = 0;
                    for (AwardDetailRow d : yearDetails) {
                        String key = (d.studentCode != null && !d.studentCode.isEmpty())
                                ? "CODE:" + d.studentCode.toUpperCase()
                                : "NAME:" + d.studentName.toLowerCase();
                        uniqueStudents.add(key);

                        String lvl = d.awardLevel != null ? d.awardLevel.toLowerCase() : "";
                        if (lvl.contains("quốc tế") || lvl.contains("international")) {
                            intlCount++;
                        } else if (lvl.contains("quốc gia") || lvl.contains("bộ") || lvl.contains("national")) {
                            natlCount++;
                        } else {
                            univCount++;
                        }
                    }

                    if (awardSvVal == null || awardSvVal == 0) {
                        awardSvVal = uniqueStudents.size();
                    }
                    if (totalAwardsVal == null || totalAwardsVal == 0) {
                        totalAwardsVal = yearDetails.size();
                    }
                    if (intlVal == null) intlVal = intlCount;
                    if (natlVal == null) natlVal = natlCount;
                    if (univVal == null) univVal = univCount;
                } else {
                    if (awardSvVal == null) {
                        validationErrors.add("Năm học " + schoolYear + ": Số SV đạt giải không hợp lệ hoặc bị bỏ trống.");
                        continue;
                    }
                    if (totalAwardsVal == null) totalAwardsVal = awardSvVal;
                    if (intlVal == null) intlVal = 0;
                    if (natlVal == null) natlVal = 0;
                    if (univVal == null) univVal = 0;
                }

                if (awardSvVal > totalSvVal) {
                    validationErrors.add("Năm học " + schoolYear + ": Số SV đạt giải (" + awardSvVal + ") vượt quá Tổng SV toàn trường (" + totalSvVal + ").");
                    continue;
                }

                double rate = Math.round(((double) awardSvVal / totalSvVal) * 10000.0) / 100.0;
                Integer sttVal = parseNonNegativeInt(row.getCell(colStt), evaluator);
                String notes = colNotes >= 0 ? getCellString(row.getCell(colNotes), evaluator) : "";

                AwardSummaryRow sr = new AwardSummaryRow();
                sr.rowOrder = sttVal != null ? sttVal : (parsedSummaries.size() + 1);
                sr.schoolYear = schoolYear;
                sr.periodCode = "SCHOOLYEAR_" + schoolYear;
                sr.totalStudents = totalSvVal;
                sr.awardWinningStudents = awardSvVal;
                sr.totalAwards = totalAwardsVal;
                sr.internationalAwards = intlVal;
                sr.nationalAwards = natlVal;
                sr.universityAwards = univVal;
                sr.awardRate = rate;
                sr.validationStatus = "OK";
                sr.notes = notes;
                sr.fileName = originalFilename;
                sr.batchId = batchId;
                parsedSummaries.add(sr);
            }

            if (!validationErrors.isEmpty()) {
                result.put("status", "ERROR");
                result.put("message", String.join(" ", validationErrors));
                result.put("errors", new JSONArray(validationErrors));
                return ResponseEntity.badRequest().body(result.toString());
            }

            if (parsedSummaries.isEmpty()) {
                result.put("status", "ERROR");
                result.put("message", "Không tìm thấy dòng dữ liệu hợp lệ nào trong tệp Excel.");
                return ResponseEntity.badRequest().body(result.toString());
            }

            Set<String> filePeriods = new LinkedHashSet<>();
            for (AwardSummaryRow sr : parsedSummaries) {
                filePeriods.add(sr.periodCode != null ? sr.periodCode : ("SCHOOLYEAR_" + sr.schoolYear));
            }
            for (String sy : detailsByYear.keySet()) {
                if (sy != null && !sy.trim().isEmpty()) {
                    filePeriods.add("SCHOOLYEAR_" + sy.trim());
                }
            }
            String periodMismatchErr = KpiPeriodValidationHelper.validateSingleCycle(period, filePeriods);
            if (periodMismatchErr != null) {
                result.put("status", "ERROR");
                result.put("message", periodMismatchErr);
                return ResponseEntity.badRequest().body(result.toString());
            }

            // Persist summaries (replace per school_year)
            for (AwardSummaryRow sr : parsedSummaries) {
                jdbcTemplate.update("DELETE FROM dbo.kpi_t110_award_summary WHERE school_year = ?", sr.schoolYear);
                jdbcTemplate.update("DELETE FROM dbo.kpi_t110_award_details WHERE school_year = ?", sr.schoolYear);
            }

            String insertSummarySql = "INSERT INTO dbo.kpi_t110_award_summary " +
                    "(period_code, school_year, row_order, total_students, award_winning_students, total_awards, " +
                    "international_awards, national_awards, university_awards, award_rate, validation_status, notes, " +
                    "file_name, uploaded_by, batch_id) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";

            jdbcTemplate.batchUpdate(insertSummarySql, new BatchPreparedStatementSetter() {
                @Override
                public void setValues(PreparedStatement ps, int i) throws SQLException {
                    AwardSummaryRow sr = parsedSummaries.get(i);
                    ps.setString(1, sr.periodCode);
                    ps.setString(2, sr.schoolYear);
                    ps.setInt(3, sr.rowOrder);
                    ps.setInt(4, sr.totalStudents);
                    ps.setInt(5, sr.awardWinningStudents);
                    ps.setInt(6, sr.totalAwards);
                    ps.setInt(7, sr.internationalAwards);
                    ps.setInt(8, sr.nationalAwards);
                    ps.setInt(9, sr.universityAwards);
                    ps.setBigDecimal(10, BigDecimal.valueOf(sr.awardRate));
                    ps.setString(11, sr.validationStatus);
                    ps.setString(12, sr.notes);
                    ps.setString(13, sr.fileName);
                    if (uploadedBy != null) ps.setInt(14, uploadedBy);
                    else ps.setNull(14, Types.INTEGER);
                    ps.setString(15, sr.batchId);
                }

                @Override
                public int getBatchSize() {
                    return parsedSummaries.size();
                }
            });

            // Persist details for uploaded school years
            List<AwardDetailRow> allDetailsToInsert = new ArrayList<>();
            for (AwardSummaryRow sr : parsedSummaries) {
                List<AwardDetailRow> list = detailsByYear.get(sr.schoolYear);
                if (list != null) {
                    allDetailsToInsert.addAll(list);
                }
            }

            if (!allDetailsToInsert.isEmpty()) {
                String insertDetailSql = "INSERT INTO dbo.kpi_t110_award_details " +
                        "(period_code, school_year, row_order, student_code, student_name, class_name, faculty_name, " +
                        "major_name, award_name, award_level, award_rank, award_date, evidence_note, batch_id) " +
                        "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";

                jdbcTemplate.batchUpdate(insertDetailSql, new BatchPreparedStatementSetter() {
                    @Override
                    public void setValues(PreparedStatement ps, int i) throws SQLException {
                        AwardDetailRow dr = allDetailsToInsert.get(i);
                        ps.setString(1, dr.periodCode);
                        ps.setString(2, dr.schoolYear);
                        ps.setInt(3, dr.rowOrder);
                        ps.setString(4, dr.studentCode);
                        ps.setString(5, dr.studentName);
                        ps.setString(6, dr.className);
                        ps.setString(7, dr.facultyName);
                        ps.setString(8, dr.majorName);
                        ps.setString(9, dr.awardName);
                        ps.setString(10, dr.awardLevel);
                        ps.setString(11, dr.awardRank);
                        ps.setString(12, dr.awardDate);
                        ps.setString(13, dr.evidenceNote);
                        ps.setString(14, dr.batchId);
                    }

                    @Override
                    public int getBatchSize() {
                        return allDetailsToInsert.size();
                    }
                });
            }

            // Sync each uploaded school year to kpi_data_points
            for (AwardSummaryRow sr : parsedSummaries) {
                String note = String.format(
                    "[Từ tệp \"%s\"]: Năm học %s có %,d / %,d SV đạt giải thưởng học thuật (%d giải) → Tỷ lệ T1.10: %.2f%%.",
                    originalFilename, sr.schoolYear, sr.awardWinningStudents, sr.totalStudents, sr.totalAwards, sr.awardRate
                );
                syncToKpiDataPoints(sr.schoolYear, sr.periodCode, sr.awardRate, note);
            }

            if (kpiExtendService != null) {
                try {
                    kpiExtendService.invalidateKpisWithAssignmentsCache();
                } catch (Exception ignore) {}
            }

            String targetPeriod = normalizePeriod(period, parsedSummaries.get(parsedSummaries.size() - 1).schoolYear);
            JSONObject responsePayload = buildDataResponse(targetPeriod);
            responsePayload.put("status", "SUCCESS");
            responsePayload.put("message", "Tải lên và đồng bộ dữ liệu KPI T1.10 thành công (" + parsedSummaries.size() + " năm học, " + allDetailsToInsert.size() + " bản ghi giải thưởng).");
            responsePayload.put("uploaded_count", parsedSummaries.size());
            responsePayload.put("detail_count", allDetailsToInsert.size());
            responsePayload.put("batch_id", batchId);
            responsePayload.put("file_name", originalFilename);

            return ResponseEntity.ok(responsePayload.toString());

        } catch (Exception e) {
            log.error("Error processing T1.10 Excel upload", e);
            result.put("status", "ERROR");
            result.put("message", "Lỗi đọc tệp Excel: " + e.getMessage());
            return ResponseEntity.badRequest().body(result.toString());
        }
    }

    // -------------------------------------------------------------------------
    // 3. GET /kpi/t110/data
    // -------------------------------------------------------------------------
    @GetMapping("/data")
    public ResponseEntity<String> getAwardData(
            @RequestParam(value = "period", required = false) String period) {
        try {
            String normalizedPeriod = normalizePeriod(period, null);
            JSONObject response = buildDataResponse(normalizedPeriod);
            response.put("status", "SUCCESS");
            return ResponseEntity.ok(response.toString());
        } catch (Exception e) {
            log.error("Error fetching T1.10 data", e);
            JSONObject err = new JSONObject();
            err.put("status", "ERROR");
            err.put("message", "Lỗi tải dữ liệu T1.10: " + e.getMessage());
            return ResponseEntity.internalServerError().body(err.toString());
        }
    }

    // -------------------------------------------------------------------------
    // 4. POST /kpi/t110/save (Quick manual entry / update for a school year)
    // -------------------------------------------------------------------------
    @PostMapping(value = "/save", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> saveManualSummary(@RequestBody String body) {
        JSONObject result = new JSONObject();
        try {
            JSONObject req = new JSONObject(body);
            String rawPeriod = req.optString("period", "SCHOOLYEAR_2025-2026");
            String schoolYear = normalizeSchoolYear(req.optString("school_year", rawPeriod));
            if (schoolYear == null) {
                schoolYear = "2025-2026";
            }
            String periodCode = "SCHOOLYEAR_" + schoolYear;

            int totalStudents = req.optInt("total_students", 0);
            int awardStudents = req.optInt("award_winning_students", 0);
            int totalAwards = req.optInt("total_awards", awardStudents);
            int intlAwards = req.optInt("international_awards", 0);
            int natlAwards = req.optInt("national_awards", 0);
            int univAwards = req.optInt("university_awards", 0);
            String notes = req.optString("notes", "");
            Integer uploadedBy = req.has("uploaded_by") && !req.isNull("uploaded_by") ? req.optInt("uploaded_by") : null;

            if (totalStudents <= 0) {
                result.put("status", "ERROR");
                result.put("message", "Tổng SV toàn trường phải lớn hơn 0.");
                return ResponseEntity.badRequest().body(result.toString());
            }
            if (awardStudents < 0 || awardStudents > totalStudents) {
                result.put("status", "ERROR");
                result.put("message", "Số SV đạt giải phải từ 0 đến Tổng SV toàn trường (" + totalStudents + ").");
                return ResponseEntity.badRequest().body(result.toString());
            }

            double rate = Math.round(((double) awardStudents / totalStudents) * 10000.0) / 100.0;
            String batchId = UUID.randomUUID().toString();

            jdbcTemplate.update("DELETE FROM dbo.kpi_t110_award_summary WHERE school_year = ?", schoolYear);
            jdbcTemplate.update(
                "INSERT INTO dbo.kpi_t110_award_summary " +
                "(period_code, school_year, row_order, total_students, award_winning_students, total_awards, " +
                "international_awards, national_awards, university_awards, award_rate, validation_status, notes, " +
                "file_name, uploaded_by, batch_id) " +
                "VALUES (?, ?, 1, ?, ?, ?, ?, ?, ?, ?, N'OK', ?, N'Nhập trực tiếp', ?, ?)",
                periodCode, schoolYear, totalStudents, awardStudents, totalAwards,
                intlAwards, natlAwards, univAwards, BigDecimal.valueOf(rate), notes,
                uploadedBy, batchId
            );

            String syncNote = String.format(
                "[Nhập trực tiếp T1.10]: Năm học %s có %,d / %,d SV đạt giải thưởng học thuật → Tỷ lệ T1.10: %.2f%%.",
                schoolYear, awardStudents, totalStudents, rate
            );
            syncToKpiDataPoints(schoolYear, periodCode, rate, syncNote);

            if (kpiExtendService != null) {
                try {
                    kpiExtendService.invalidateKpisWithAssignmentsCache();
                } catch (Exception ignore) {}
            }

            JSONObject resp = buildDataResponse(periodCode);
            resp.put("status", "SUCCESS");
            resp.put("message", "Đã lưu và đồng bộ số liệu KPI T1.10 cho năm học " + schoolYear + ".");
            return ResponseEntity.ok(resp.toString());
        } catch (Exception e) {
            log.error("Error saving T1.10 manual data", e);
            result.put("status", "ERROR");
            result.put("message", "Lỗi lưu dữ liệu T1.10: " + e.getMessage());
            return ResponseEntity.internalServerError().body(result.toString());
        }
    }

    // -------------------------------------------------------------------------
    // 5. DELETE /kpi/t110/data
    // -------------------------------------------------------------------------
    @DeleteMapping("/data")
    public ResponseEntity<String> deleteAwardData(@RequestParam("period") String period) {
        JSONObject result = new JSONObject();
        try {
            String schoolYear = normalizeSchoolYear(period);
            if (schoolYear == null) {
                result.put("status", "ERROR");
                result.put("message", "Chu kỳ năm học không hợp lệ.");
                return ResponseEntity.badRequest().body(result.toString());
            }
            int sumDel = jdbcTemplate.update("DELETE FROM dbo.kpi_t110_award_summary WHERE school_year = ?", schoolYear);
            int detDel = jdbcTemplate.update("DELETE FROM dbo.kpi_t110_award_details WHERE school_year = ?", schoolYear);
            result.put("status", "SUCCESS");
            result.put("deleted_summary", sumDel);
            result.put("deleted_details", detDel);
            return ResponseEntity.ok(result.toString());
        } catch (Exception e) {
            log.error("Error deleting T1.10 data", e);
            result.put("status", "ERROR");
            result.put("message", "Lỗi xóa dữ liệu T1.10: " + e.getMessage());
            return ResponseEntity.internalServerError().body(result.toString());
        }
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------
    private Sheet findDetailSheet(Workbook workbook) {
        for (int i = 1; i < workbook.getNumberOfSheets(); i++) {
            Sheet s = workbook.getSheetAt(i);
            String name = s.getSheetName().toLowerCase();
            if (name.contains("danh sach") || name.contains("chi tiet") || name.contains("sv dat giai")) {
                return s;
            }
        }
        return null;
    }

    private void parseDetailSheet(Sheet sheet, FormulaEvaluator evaluator, String batchId,
                                  Map<String, List<AwardDetailRow>> detailsByYear) {
        int headerRowIdx = -1;
        int colStt = 0;
        int colYear = 1;
        int colCode = 2;
        int colName = 3;
        int colClass = 4;
        int colFaculty = 5;
        int colMajor = 6;
        int colAward = 7;
        int colLevel = 8;
        int colRank = 9;
        int colDate = 10;
        int colNote = -1;

        for (int r = 0; r <= Math.min(10, sheet.getLastRowNum()); r++) {
            Row row = sheet.getRow(r);
            if (row == null) continue;
            for (int c = 0; c < row.getLastCellNum(); c++) {
                String val = getCellString(row.getCell(c), evaluator).toLowerCase();
                if (val.contains("họ và tên") || val.contains("mã sv")) {
                    headerRowIdx = r;
                    break;
                }
            }
            if (headerRowIdx >= 0) {
                for (int c = 0; c < row.getLastCellNum(); c++) {
                    String val = getCellString(row.getCell(c), evaluator).toLowerCase();
                    if (val.contains("stt")) colStt = c;
                    else if (val.contains("năm học")) colYear = c;
                    else if (val.contains("mã sv")) colCode = c;
                    else if (val.contains("họ và tên") || val.contains("họ tên")) colName = c;
                    else if (val.contains("lớp")) colClass = c;
                    else if (val.contains("khoa")) colFaculty = c;
                    else if (val.contains("ngành")) colMajor = c;
                    else if (val.contains("cuộc thi") || val.contains("tên giải")) colAward = c;
                    else if (val.contains("cấp giải")) colLevel = c;
                    else if (val.contains("xếp loại") || val.contains("hạng giải")) colRank = c;
                    else if (val.contains("thời gian") || val.contains("quyết định") || val.contains("qđ")) colDate = c;
                    else if (val.contains("ghi chú") || val.contains("minh chứng")) colNote = c;
                }
                break;
            }
        }

        if (headerRowIdx < 0) headerRowIdx = 3;

        for (int r = headerRowIdx + 1; r <= sheet.getLastRowNum(); r++) {
            Row row = sheet.getRow(r);
            if (row == null) continue;

            String studentName = getCellString(row.getCell(colName), evaluator);
            String awardName = getCellString(row.getCell(colAward), evaluator);
            String schoolYear = normalizeSchoolYear(getCellString(row.getCell(colYear), evaluator));

            if (studentName.isEmpty() && awardName.isEmpty()) continue;
            if (schoolYear == null) continue;

            AwardDetailRow dr = new AwardDetailRow();
            Integer sttVal = parseNonNegativeInt(row.getCell(colStt), evaluator);
            dr.rowOrder = sttVal != null ? sttVal : (r - headerRowIdx);
            dr.schoolYear = schoolYear;
            dr.periodCode = "SCHOOLYEAR_" + schoolYear;
            dr.studentCode = getCellString(row.getCell(colCode), evaluator);
            dr.studentName = studentName.isEmpty() ? dr.studentCode : studentName;
            dr.className = getCellString(row.getCell(colClass), evaluator);
            dr.facultyName = getCellString(row.getCell(colFaculty), evaluator);
            dr.majorName = getCellString(row.getCell(colMajor), evaluator);
            dr.awardName = awardName.isEmpty() ? "Giải thưởng học thuật" : awardName;
            dr.awardLevel = getCellString(row.getCell(colLevel), evaluator);
            dr.awardRank = getCellString(row.getCell(colRank), evaluator);
            dr.awardDate = getCellString(row.getCell(colDate), evaluator);
            dr.evidenceNote = colNote >= 0 ? getCellString(row.getCell(colNote), evaluator) : "";
            dr.batchId = batchId;

            detailsByYear.computeIfAbsent(schoolYear, k -> new ArrayList<>()).add(dr);
        }
    }

    private JSONObject buildDataResponse(String targetPeriod) {
        JSONObject res = new JSONObject();
        res.put("kpi_code", "T1.10");
        res.put("active_period", targetPeriod);

        List<Map<String, Object>> dbRows = jdbcTemplate.queryForList(
            "SELECT id, period_code, school_year, row_order, total_students, award_winning_students, " +
            "total_awards, international_awards, national_awards, university_awards, award_rate, " +
            "validation_status, notes, file_name, batch_id, uploaded_at " +
            "FROM dbo.kpi_t110_award_summary ORDER BY school_year ASC"
        );

        JSONArray rowsArr = new JSONArray();
        JSONObject activeRow = null;
        JSONObject latestRow = null;
        String latestFileName = null;
        String latestUploadedAt = null;
        String latestBatchId = null;

        for (Map<String, Object> row : dbRows) {
            JSONObject jo = new JSONObject();
            String pCode = Objects.toString(row.get("period_code"), "");
            String sy = Objects.toString(row.get("school_year"), "");
            int totalSv = row.get("total_students") != null ? ((Number) row.get("total_students")).intValue() : 0;
            int awardSv = row.get("award_winning_students") != null ? ((Number) row.get("award_winning_students")).intValue() : 0;
            int totalAwards = row.get("total_awards") != null ? ((Number) row.get("total_awards")).intValue() : 0;
            int intlAwards = row.get("international_awards") != null ? ((Number) row.get("international_awards")).intValue() : 0;
            int natlAwards = row.get("national_awards") != null ? ((Number) row.get("national_awards")).intValue() : 0;
            int univAwards = row.get("university_awards") != null ? ((Number) row.get("university_awards")).intValue() : 0;
            double rate = row.get("award_rate") != null ? ((Number) row.get("award_rate")).doubleValue() : 0.0;

            jo.put("id", row.get("id"));
            jo.put("period_code", pCode);
            jo.put("school_year", sy);
            jo.put("row_order", row.get("row_order"));
            jo.put("total_students", totalSv);
            jo.put("award_winning_students", awardSv);
            jo.put("total_awards", totalAwards);
            jo.put("international_awards", intlAwards);
            jo.put("national_awards", natlAwards);
            jo.put("university_awards", univAwards);
            jo.put("award_rate", rate);
            jo.put("validation_status", Objects.toString(row.get("validation_status"), "OK"));
            jo.put("notes", Objects.toString(row.get("notes"), ""));
            jo.put("file_name", Objects.toString(row.get("file_name"), ""));
            jo.put("batch_id", Objects.toString(row.get("batch_id"), ""));
            jo.put("uploaded_at", row.get("uploaded_at") != null ? row.get("uploaded_at").toString() : "");
            rowsArr.put(jo);

            if (pCode.equalsIgnoreCase(targetPeriod) || targetPeriod.contains(sy)) {
                activeRow = jo;
            }
            latestRow = jo;
            latestFileName = jo.optString("file_name", null);
            latestUploadedAt = jo.optString("uploaded_at", null);
            latestBatchId = jo.optString("batch_id", null);
        }

        JSONObject selected = activeRow != null ? activeRow : latestRow;
        res.put("rows", rowsArr);

        JSONArray detailsArr = new JSONArray();
        if (selected != null) {
            double rate = selected.getDouble("award_rate");
            String sy = selected.getString("school_year");
            res.put("active_row", selected);
            res.put("active_school_year", sy);
            res.put("active_rate", rate);
            res.put("calc_note", String.format(
                "[Từ tệp \"%s\"]: Năm học %s có %,d / %,d SV đạt giải thưởng học thuật → Tỷ lệ T1.10: %.2f%%.",
                selected.optString("file_name", "Excel"),
                sy,
                selected.getInt("award_winning_students"),
                selected.getInt("total_students"),
                rate
            ));

            List<Map<String, Object>> detailRows = jdbcTemplate.queryForList(
                "SELECT TOP 500 id, period_code, school_year, row_order, student_code, student_name, " +
                "class_name, faculty_name, major_name, award_name, award_level, award_rank, award_date, evidence_note " +
                "FROM dbo.kpi_t110_award_details WHERE school_year = ? ORDER BY row_order ASC, id ASC",
                sy
            );
            for (Map<String, Object> d : detailRows) {
                JSONObject dj = new JSONObject();
                dj.put("id", d.get("id"));
                dj.put("school_year", Objects.toString(d.get("school_year"), ""));
                dj.put("row_order", d.get("row_order"));
                dj.put("student_code", Objects.toString(d.get("student_code"), ""));
                dj.put("student_name", Objects.toString(d.get("student_name"), ""));
                dj.put("class_name", Objects.toString(d.get("class_name"), ""));
                dj.put("faculty_name", Objects.toString(d.get("faculty_name"), ""));
                dj.put("major_name", Objects.toString(d.get("major_name"), ""));
                dj.put("award_name", Objects.toString(d.get("award_name"), ""));
                dj.put("award_level", Objects.toString(d.get("award_level"), ""));
                dj.put("award_rank", Objects.toString(d.get("award_rank"), ""));
                dj.put("award_date", Objects.toString(d.get("award_date"), ""));
                dj.put("evidence_note", Objects.toString(d.get("evidence_note"), ""));
                detailsArr.put(dj);
            }
        } else {
            res.put("active_rate", JSONObject.NULL);
        }
        res.put("details", detailsArr);

        if (latestFileName != null && !latestFileName.isEmpty()) res.put("file_name", latestFileName);
        if (latestUploadedAt != null && !latestUploadedAt.isEmpty()) res.put("uploaded_at", latestUploadedAt);
        if (latestBatchId != null && !latestBatchId.isEmpty()) res.put("batch_id", latestBatchId);

        return res;
    }

    private void syncToKpiDataPoints(String schoolYear, String periodCode, double actualValue, String notes) {
        try {
            Integer kpiId = null;
            try {
                kpiId = jdbcTemplate.queryForObject(
                    "SELECT TOP 1 kpi_id FROM dbo.kpi_definitions WHERE kpi_code = 'T1.10' AND (is_deleted = 0 OR is_deleted IS NULL)",
                    Integer.class
                );
            } catch (Exception ignore) {}

            if (kpiId == null) {
                log.warn("KPI definition T1.10 not found in dbo.kpi_definitions; skipping kpi_data_points sync.");
                return;
            }

            Integer periodId = null;
            try {
                periodId = jdbcTemplate.queryForObject(
                    "SELECT TOP 1 period_id FROM dbo.period_instances WHERE period_code = ? OR period_code LIKE ?",
                    Integer.class, periodCode, "%" + schoolYear + "%"
                );
            } catch (Exception ignore) {}

            if (periodId == null) {
                log.info("No matching period_id in dbo.period_instances for {}; skipping kpi_data_points sync for T1.10.", periodCode);
                return;
            }

            String checkSql = "SELECT TOP 1 data_id FROM dbo.kpi_data_points WHERE kpi_id = ? AND period_id = ? AND department_id IS NULL ORDER BY data_id DESC";
            List<Map<String, Object>> existingRows = jdbcTemplate.queryForList(checkSql, kpiId, periodId);

            if (!existingRows.isEmpty()) {
                int dataId = ((Number) existingRows.get(0).get("data_id")).intValue();
                String updateSql = "UPDATE dbo.kpi_data_points SET actual_value = ?, updated_at = GETDATE(), notes = ?, entry_source = 'EXCEL_UPLOAD', updated_by_system = 'KpiT110Controller', is_auto_locked = 1 WHERE data_id = ?";
                jdbcTemplate.update(updateSql, actualValue, notes, dataId);
            } else {
                String insertSql = "INSERT INTO dbo.kpi_data_points (kpi_id, period_id, actual_value, updated_at, status_id, notes, entry_source, updated_by_system, is_auto_locked) VALUES (?, ?, ?, GETDATE(), 5, ?, 'EXCEL_UPLOAD', 'KpiT110Controller', 1)";
                jdbcTemplate.update(insertSql, kpiId, periodId, actualValue, notes);
            }
        } catch (Exception e) {
            log.warn("Could not sync KPI T1.10 ({}) to kpi_data_points: {}", schoolYear, e.getMessage());
        }
    }

    private String getCellString(Cell cell, FormulaEvaluator evaluator) {
        if (cell == null) return "";
        try {
            CellValue cv = evaluator.evaluate(cell);
            if (cv == null) return "";
            return switch (cv.getCellType()) {
                case STRING -> cv.getStringValue().trim();
                case NUMERIC -> {
                    double d = cv.getNumberValue();
                    if (d == Math.floor(d)) yield String.valueOf((long) d);
                    yield String.valueOf(d);
                }
                case BOOLEAN -> String.valueOf(cv.getBooleanValue());
                default -> "";
            };
        } catch (Exception e) {
            return cell.toString().trim();
        }
    }

    private Integer parseNonNegativeInt(Cell cell, FormulaEvaluator evaluator) {
        if (cell == null) return null;
        try {
            CellValue cv = evaluator.evaluate(cell);
            if (cv == null) return null;
            if (cv.getCellType() == CellType.NUMERIC) {
                double d = cv.getNumberValue();
                if (d < 0) return null;
                return (int) Math.round(d);
            }
            if (cv.getCellType() == CellType.STRING) {
                String s = cv.getStringValue().replaceAll("[,\\s]", "").trim();
                if (s.isEmpty()) return null;
                int v = Integer.parseInt(s);
                return v >= 0 ? v : null;
            }
            return null;
        } catch (Exception e) {
            return null;
        }
    }

    private static class AwardSummaryRow {
        int rowOrder;
        String schoolYear;
        String periodCode;
        int totalStudents;
        int awardWinningStudents;
        int totalAwards;
        int internationalAwards;
        int nationalAwards;
        int universityAwards;
        double awardRate;
        String validationStatus;
        String notes;
        String fileName;
        String batchId;
    }

    private static class AwardDetailRow {
        int rowOrder;
        String schoolYear;
        String periodCode;
        String studentCode;
        String studentName;
        String className;
        String facultyName;
        String majorName;
        String awardName;
        String awardLevel;
        String awardRank;
        String awardDate;
        String evidenceNote;
        String batchId;
    }
}

