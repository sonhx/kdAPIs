package com.kpi;

import jakarta.annotation.PostConstruct;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.xssf.usermodel.*;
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

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Types;
import java.text.Normalizer;
import java.time.LocalDate;
import java.time.Year;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * KpiC504Controller - REST endpoints for KPI C5.04
 * "Số báo cáo SAR được cập nhật đúng kỳ" = Tổng số báo cáo SAR đúng hạn (updated_date <= deadline_date)
 * Supports both:
 *  - Excel upload with detailed list of SAR reports (titles, programs, deadlines, updated dates, updaters)
 *  - Direct manual count entry (with optional breakdown of total / late / not updated)
 */
@RestController
@RequestMapping({"/api/kpi/c504", "/kpi/c504"})
public class KpiC504Controller {

    private static final Logger log = LoggerFactory.getLogger(KpiC504Controller.class);
    private static final String TEMPLATE_FILENAME = "mau_c504_bao_cao_sar_dung_ky.xlsx";
    private static final DateTimeFormatter DISPLAY_DATE_FMT = DateTimeFormatter.ofPattern("dd/MM/yyyy");
    private static final List<DateTimeFormatter> PARSE_DATE_FMTS = List.of(
        DateTimeFormatter.ofPattern("dd/MM/yyyy"),
        DateTimeFormatter.ofPattern("d/M/yyyy"),
        DateTimeFormatter.ofPattern("dd-MM-yyyy"),
        DateTimeFormatter.ofPattern("d-M-yyyy"),
        DateTimeFormatter.ofPattern("yyyy-MM-dd"),
        DateTimeFormatter.ofPattern("yyyy/MM/dd"),
        DateTimeFormatter.ofPattern("dd.MM.yyyy"),
        DateTimeFormatter.ofPattern("d.M.yyyy")
    );

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired(required = false)
    private kpiExtend kpiExtendService;

    @PostConstruct
    public void initTable() {
        // Tables dbo.kpi_c504_sar_summary and dbo.kpi_c504_sar_details are managed via migration V62.
    }

    private static class PeriodInfo {
        final String periodCode;
        final String label;

        PeriodInfo(String periodCode, String label) {
            this.periodCode = periodCode;
            this.label = label;
        }
    }

    private PeriodInfo normalizePeriod(String raw, String fallbackPeriod) {
        String candidate = (raw != null && !raw.trim().isEmpty()) ? raw.trim() : fallbackPeriod;
        if (candidate == null || candidate.trim().isEmpty()) {
            String yr = String.valueOf(Year.now().getValue());
            return new PeriodInfo("ANNUAL_" + yr, yr);
        }

        String clean = candidate.trim();
        Matcher syMatcher = Pattern.compile("(\\d{4})\\s*[-_–]\\s*(\\d{4})").matcher(clean);
        if (syMatcher.find()) {
            String sy = syMatcher.group(1) + "-" + syMatcher.group(2);
            return new PeriodInfo("SCHOOLYEAR_" + sy, sy);
        }

        Matcher yrMatcher = Pattern.compile("(20\\d{2}|19\\d{2})").matcher(clean);
        if (yrMatcher.find()) {
            String yr = yrMatcher.group(1);
            return new PeriodInfo("ANNUAL_" + yr, yr);
        }

        String upper = clean.toUpperCase(Locale.ROOT);
        return new PeriodInfo(upper, clean);
    }

    private String normalizeText(String s) {
        if (s == null) return "";
        String n = Normalizer.normalize(s, Normalizer.Form.NFD);
        return n.replaceAll("\\p{InCombiningDiacriticalMarks}+", "")
                .replace('đ', 'd')
                .replace('Đ', 'D')
                .toLowerCase(Locale.ROOT)
                .trim();
    }

    private String normalizeSarType(String raw) {
        String norm = normalizeText(raw);
        if (norm.contains("csgd") || norm.contains("co so") || norm.contains("institution")) {
            return "CSGD";
        }
        return "CTĐT";
    }

    private double computeRate(int onTime, int total) {
        if (total <= 0) return 0.0;
        return BigDecimal.valueOf((onTime * 100.0) / total)
                .setScale(2, RoundingMode.HALF_UP)
                .doubleValue();
    }

    // -------------------------------------------------------------------------
    // 1. GET /kpi/c504/template
    // -------------------------------------------------------------------------
    @GetMapping("/template")
    public ResponseEntity<byte[]> downloadTemplate() {
        try {
            String[] possiblePaths = {
                "e:/eclipse-workspace/qa-ims/apps/qa-dashboard/public/templates/" + TEMPLATE_FILENAME,
                "public/templates/" + TEMPLATE_FILENAME
            };

            byte[] data = null;
            for (String p : possiblePaths) {
                File f = new File(p);
                if (f.exists() && f.canRead()) {
                    data = Files.readAllBytes(Paths.get(p));
                    break;
                }
            }

            if (data == null) {
                data = generateFallbackTemplateBytes();
            }

            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"));
            headers.set(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + TEMPLATE_FILENAME + "\"");
            headers.setContentLength(data.length);
            return ResponseEntity.ok().headers(headers).body(data);
        } catch (Exception e) {
            log.error("Error downloading C5.04 template", e);
            return ResponseEntity.internalServerError().build();
        }
    }

    private byte[] generateFallbackTemplateBytes() throws Exception {
        try (XSSFWorkbook wb = new XSSFWorkbook();
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {

            // Sheet 1: Danh sach bao cao SAR
            XSSFSheet wsDetail = wb.createSheet("Danh sach bao cao SAR");
            wsDetail.addMergedRegion(new CellRangeAddress(0, 0, 0, 9));
            wsDetail.createRow(0).createCell(0).setCellValue("BIỂU MẪU KPI C5.04: DANH SÁCH BÁO CÁO TỰ ĐÁNH GIÁ (SAR) ĐƯỢC CẬP NHẬT ĐÚNG KỲ");
            wsDetail.addMergedRegion(new CellRangeAddress(1, 1, 0, 9));
            wsDetail.createRow(1).createCell(0).setCellValue("Điền danh sách báo cáo SAR, chương trình đào tạo/CSGD, hạn cập nhật theo kế hoạch, ngày cập nhật thực tế và người cập nhật.");

            Row hRow = wsDetail.createRow(3);
            String[] headers = {
                "STT", "Năm / Kỳ (*)", "Mã báo cáo SAR", "Tên báo cáo SAR (*)",
                "Tên chương trình đào tạo / CSGD (*)", "Loại báo cáo",
                "Hạn cập nhật theo kế hoạch (*)", "Ngày cập nhật thực tế",
                "Người cập nhật (*)", "Trạng thái đúng hạn"
            };
            for (int i = 0; i < headers.length; i++) {
                hRow.createCell(i).setCellValue(headers[i]);
            }
            for (int i = 1; i <= 20; i++) {
                Row r = wsDetail.createRow(3 + i);
                r.createCell(0).setCellValue(i);
            }

            // Sheet 2: Tong hop
            XSSFSheet wsSummary = wb.createSheet("Tong hop");
            wsSummary.addMergedRegion(new CellRangeAddress(0, 0, 0, 6));
            wsSummary.createRow(0).createCell(0).setCellValue("TỔNG HỢP SỐ BÁO CÁO SAR ĐƯỢC CẬP NHẬT ĐÚNG KỲ (KPI C5.04)");
            Row sHeader = wsSummary.createRow(3);
            String[] sHeaders = {
                "STT", "Năm / Kỳ (*)", "Tổng số báo cáo SAR", "Số SAR đúng hạn (C5.04)",
                "Số SAR trễ hạn", "Số SAR chưa cập nhật", "Tỷ lệ đúng hạn (%)"
            };
            for (int i = 0; i < sHeaders.length; i++) {
                sHeader.createCell(i).setCellValue(sHeaders[i]);
            }
            String[] labels = {"2024", "2025", "2026", "2025-2026"};
            for (int i = 0; i < labels.length; i++) {
                Row r = wsSummary.createRow(4 + i);
                r.createCell(0).setCellValue(i + 1);
                r.createCell(1).setCellValue(labels[i]);
            }

            // Sheet 3: Huong dan
            XSSFSheet wsInfo = wb.createSheet("Huong dan");
            wsInfo.createRow(0).createCell(0).setCellValue("HƯỚNG DẪN NHẬP LIỆU BIỂU MẪU KPI C5.04 – SỐ BÁO CÁO SAR ĐƯỢC CẬP NHẬT ĐÚNG KỲ");

            wb.write(out);
            return out.toByteArray();
        }
    }

    // -------------------------------------------------------------------------
    // 2. POST /kpi/c504/upload
    // -------------------------------------------------------------------------
    @PostMapping(value = "/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<String> uploadSarTimelinessData(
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
        PeriodInfo defaultPeriod = normalizePeriod(period, null);

        try (InputStream is = file.getInputStream();
             Workbook workbook = WorkbookFactory.create(is)) {

            FormulaEvaluator evaluator = workbook.getCreationHelper().createFormulaEvaluator();

            Sheet detailSheet = findDetailSheet(workbook);
            Sheet summarySheet = findSummarySheet(workbook, detailSheet);

            Map<String, List<SarDetailRow>> detailsByPeriod = new LinkedHashMap<>();
            Map<String, PeriodInfo> periodMeta = new LinkedHashMap<>();
            List<String> validationErrors = new ArrayList<>();

            if (detailSheet != null) {
                parseDetailSheet(detailSheet, evaluator, defaultPeriod, batchId, detailsByPeriod, periodMeta, validationErrors);
            }

            if (!validationErrors.isEmpty()) {
                result.put("status", "ERROR");
                result.put("message", String.join(" ", validationErrors.subList(0, Math.min(3, validationErrors.size()))));
                return ResponseEntity.badRequest().body(result.toString());
            }

            Map<String, SarSummaryRow> summaryFromSheet = new LinkedHashMap<>();
            if (summarySheet != null) {
                parseSummarySheet(summarySheet, evaluator, defaultPeriod, originalFilename, batchId, summaryFromSheet, periodMeta);
            }

            // Build final summaries: detail rows take priority for any period present in detailSheet
            Map<String, SarSummaryRow> finalSummaries = new LinkedHashMap<>();
            int rowIdx = 1;

            for (Map.Entry<String, List<SarDetailRow>> entry : detailsByPeriod.entrySet()) {
                String pCode = entry.getKey();
                List<SarDetailRow> rawList = entry.getValue();
                if (rawList.isEmpty()) continue;

                // Deduplicate by non-empty sar_code (or normalized program_name + sar_title) within the same period
                Set<String> seenCodes = new HashSet<>();
                Set<String> seenComposite = new HashSet<>();
                List<SarDetailRow> deduped = new ArrayList<>();
                int onTimeCount = 0;
                int lateCount = 0;
                int notUpdatedCount = 0;

                for (SarDetailRow dr : rawList) {
                    String codeKey = dr.sarCode != null ? dr.sarCode.trim().toUpperCase(Locale.ROOT) : "";
                    String compKey = normalizeText(dr.programName) + "|" + normalizeText(dr.sarTitle);
                    if (!codeKey.isEmpty()) {
                        if (!seenCodes.add(codeKey)) {
                            continue;
                        }
                    } else if (!compKey.equals("|")) {
                        if (!seenComposite.add(compKey)) {
                            continue;
                        }
                    }
                    deduped.add(dr);
                    if ("ON_TIME".equals(dr.timelinessStatus)) {
                        onTimeCount++;
                    } else if ("LATE".equals(dr.timelinessStatus)) {
                        lateCount++;
                    } else {
                        notUpdatedCount++;
                    }
                }
                entry.setValue(deduped);

                PeriodInfo pi = periodMeta.getOrDefault(pCode, defaultPeriod);
                SarSummaryRow sr = new SarSummaryRow();
                sr.rowOrder = rowIdx++;
                sr.periodCode = pCode;
                sr.reportPeriodLabel = pi.label;
                sr.totalSarReports = deduped.size();
                sr.onTimeSarCount = onTimeCount;
                sr.lateSarCount = lateCount;
                sr.notUpdatedCount = notUpdatedCount;
                sr.onTimeRate = computeRate(onTimeCount, deduped.size());
                sr.sourceMode = "EXCEL_UPLOAD";
                sr.validationStatus = "OK";
                SarSummaryRow sheetNoteRow = summaryFromSheet.get(pCode);
                sr.notes = (sheetNoteRow != null && sheetNoteRow.notes != null && !sheetNoteRow.notes.isEmpty())
                        ? sheetNoteRow.notes
                        : String.format("Tổng hợp từ %d báo cáo SAR (%d đúng hạn, %d trễ hạn, %d chưa cập nhật).",
                                sr.totalSarReports, sr.onTimeSarCount, sr.lateSarCount, sr.notUpdatedCount);
                sr.fileName = originalFilename;
                sr.batchId = batchId;

                finalSummaries.put(pCode, sr);
            }

            // Also include periods entered only in Tong hop sheet (with totalSarReports > 0 or onTimeSarCount > 0)
            for (Map.Entry<String, SarSummaryRow> entry : summaryFromSheet.entrySet()) {
                String pCode = entry.getKey();
                SarSummaryRow candidate = entry.getValue();
                if (!finalSummaries.containsKey(pCode) && (candidate.totalSarReports > 0 || candidate.onTimeSarCount > 0)) {
                    candidate.rowOrder = rowIdx++;
                    finalSummaries.put(pCode, candidate);
                }
            }

            if (finalSummaries.isEmpty()) {
                result.put("status", "ERROR");
                result.put("message", "Không tìm thấy dòng dữ liệu hợp lệ nào trong tệp Excel. Vui lòng điền ít nhất 1 báo cáo SAR ở sheet \"Danh sach bao cao SAR\" hoặc số liệu > 0 ở sheet \"Tong hop\".");
                return ResponseEntity.badRequest().body(result.toString());
            }

            Set<String> uploadedPeriods = new LinkedHashSet<>();
            uploadedPeriods.addAll(detailsByPeriod.keySet());
            uploadedPeriods.addAll(finalSummaries.keySet());
            String periodMismatchErr = KpiPeriodValidationHelper.validateSingleCycle(period, uploadedPeriods);
            if (periodMismatchErr != null) {
                result.put("status", "ERROR");
                result.put("message", periodMismatchErr);
                return ResponseEntity.badRequest().body(result.toString());
            }

            int totalDetailCount = 0;

            for (Map.Entry<String, SarSummaryRow> entry : finalSummaries.entrySet()) {
                String pCode = entry.getKey();
                SarSummaryRow sr = entry.getValue();

                // Replace existing summary for this period
                jdbcTemplate.update("DELETE FROM dbo.kpi_c504_sar_summary WHERE period_code = ?", pCode);
                jdbcTemplate.update(
                    "INSERT INTO dbo.kpi_c504_sar_summary " +
                    "(period_code, report_period_label, row_order, total_sar_reports, on_time_sar_count, late_sar_count, " +
                    "not_updated_count, on_time_rate, source_mode, validation_status, notes, file_name, uploaded_by, batch_id) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    sr.periodCode, sr.reportPeriodLabel, sr.rowOrder, sr.totalSarReports, sr.onTimeSarCount,
                    sr.lateSarCount, sr.notUpdatedCount, sr.onTimeRate, sr.sourceMode, sr.validationStatus,
                    sr.notes, sr.fileName, uploadedBy, sr.batchId
                );

                // Replace detail rows if present for this period
                List<SarDetailRow> pDetails = detailsByPeriod.get(pCode);
                if (pDetails != null && !pDetails.isEmpty()) {
                    jdbcTemplate.update("DELETE FROM dbo.kpi_c504_sar_details WHERE period_code = ?", pCode);
                    String insertDetailSql =
                        "INSERT INTO dbo.kpi_c504_sar_details " +
                        "(period_code, report_period_label, row_order, sar_code, sar_title, program_name, sar_type, " +
                        "deadline_date, updated_date, updated_by_name, is_on_time, timeliness_status, days_diff, notes, batch_id) " +
                        "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
                    jdbcTemplate.batchUpdate(insertDetailSql, new BatchPreparedStatementSetter() {
                        @Override
                        public void setValues(PreparedStatement ps, int i) throws SQLException {
                            SarDetailRow d = pDetails.get(i);
                            ps.setString(1, d.periodCode);
                            ps.setString(2, d.reportPeriodLabel);
                            ps.setInt(3, d.rowOrder);
                            setNullableString(ps, 4, d.sarCode);
                            ps.setString(5, d.sarTitle);
                            ps.setString(6, d.programName);
                            ps.setString(7, d.sarType);
                            ps.setDate(8, Date.valueOf(d.deadlineDate));
                            if (d.updatedDate != null) {
                                ps.setDate(9, Date.valueOf(d.updatedDate));
                            } else {
                                ps.setNull(9, Types.DATE);
                            }
                            setNullableString(ps, 10, d.updatedByName);
                            ps.setBoolean(11, d.isOnTime);
                            ps.setString(12, d.timelinessStatus);
                            if (d.daysDiff != null) {
                                ps.setInt(13, d.daysDiff);
                            } else {
                                ps.setNull(13, Types.INTEGER);
                            }
                            setNullableString(ps, 14, d.notes);
                            ps.setString(15, d.batchId);
                        }

                        @Override
                        public int getBatchSize() {
                            return pDetails.size();
                        }
                    });
                    totalDetailCount += pDetails.size();
                }

                String syncNote = String.format(
                    "[Từ tệp \"%s\"]: Kỳ %s có %d/%d báo cáo SAR cập nhật đúng hạn (%d trễ hạn, %d chưa cập nhật).",
                    originalFilename, sr.reportPeriodLabel, sr.onTimeSarCount, sr.totalSarReports, sr.lateSarCount, sr.notUpdatedCount
                );
                syncToKpiDataPoints(sr.periodCode, sr.reportPeriodLabel, sr.onTimeSarCount, syncNote, "EXCEL_UPLOAD");
            }

            String targetPeriod = defaultPeriod.periodCode;
            if (!finalSummaries.containsKey(targetPeriod)) {
                targetPeriod = finalSummaries.keySet().iterator().next();
            }

            JSONObject dataRes = buildDataResponse(targetPeriod);
            dataRes.put("status", "SUCCESS");
            dataRes.put("message", String.format(
                "Đã tải lên thành công %d kỳ báo cáo (%d báo cáo SAR chi tiết).",
                finalSummaries.size(), totalDetailCount
            ));
            dataRes.put("parsed_period_count", finalSummaries.size());
            dataRes.put("parsed_detail_count", totalDetailCount);
            return ResponseEntity.ok(dataRes.toString());

        } catch (Exception e) {
            log.error("Error parsing C5.04 Excel file", e);
            result.put("status", "ERROR");
            result.put("message", "Lỗi khi đọc tệp Excel C5.04: " + e.getMessage());
            return ResponseEntity.internalServerError().body(result.toString());
        }
    }

    // -------------------------------------------------------------------------
    // 3. POST /kpi/c504/save (Direct manual count entry)
    // -------------------------------------------------------------------------
    @PostMapping(value = "/save", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> saveManualCount(@RequestBody String body) {
        JSONObject result = new JSONObject();
        try {
            JSONObject payload = new JSONObject(body);
            PeriodInfo pi = normalizePeriod(payload.optString("period", null), null);

            Integer onTimeCount = payload.has("on_time_sar_count") && !payload.isNull("on_time_sar_count")
                    ? payload.getInt("on_time_sar_count") : null;
            Integer totalCount = payload.has("total_sar_reports") && !payload.isNull("total_sar_reports")
                    ? payload.getInt("total_sar_reports") : null;
            Integer lateCount = payload.has("late_sar_count") && !payload.isNull("late_sar_count")
                    ? payload.getInt("late_sar_count") : null;
            Integer notUpdatedCount = payload.has("not_updated_count") && !payload.isNull("not_updated_count")
                    ? payload.getInt("not_updated_count") : null;

            if (onTimeCount == null) {
                result.put("status", "ERROR");
                result.put("message", "Vui lòng nhập Số báo cáo SAR đúng hạn (C5.04).");
                return ResponseEntity.badRequest().body(result.toString());
            }

            if (onTimeCount < 0
                    || (totalCount != null && totalCount < 0)
                    || (lateCount != null && lateCount < 0)
                    || (notUpdatedCount != null && notUpdatedCount < 0)) {
                result.put("status", "ERROR");
                result.put("message", "Số lượng báo cáo SAR không được nhỏ hơn 0.");
                return ResponseEntity.badRequest().body(result.toString());
            }

            int finalLate = lateCount != null ? lateCount : 0;
            int finalNotUpdated = notUpdatedCount != null ? notUpdatedCount : 0;
            int finalTotal = totalCount != null ? totalCount : (onTimeCount + finalLate + finalNotUpdated);

            if (finalTotal < onTimeCount + finalLate + finalNotUpdated) {
                result.put("status", "ERROR");
                result.put("message", "Tổng số báo cáo SAR không được nhỏ hơn tổng (Đúng hạn + Trễ hạn + Chưa cập nhật).");
                return ResponseEntity.badRequest().body(result.toString());
            }
            if (notUpdatedCount == null && totalCount != null) {
                finalNotUpdated = Math.max(0, finalTotal - onTimeCount - finalLate);
            }

            double onTimeRate = computeRate(onTimeCount, finalTotal);
            String notes = payload.optString("notes", "").trim();
            Integer uploadedBy = payload.has("uploaded_by") && !payload.isNull("uploaded_by")
                    ? payload.optInt("uploaded_by") : null;
            boolean clearDetails = payload.optBoolean("clear_details", false);
            String batchId = UUID.randomUUID().toString();

            jdbcTemplate.update("DELETE FROM dbo.kpi_c504_sar_summary WHERE period_code = ?", pi.periodCode);
            if (clearDetails) {
                jdbcTemplate.update("DELETE FROM dbo.kpi_c504_sar_details WHERE period_code = ?", pi.periodCode);
            }

            String summaryNote = notes.isEmpty()
                    ? String.format("Nhập trực tiếp: %d/%d báo cáo SAR cập nhật đúng hạn.", onTimeCount, finalTotal)
                    : notes;

            jdbcTemplate.update(
                "INSERT INTO dbo.kpi_c504_sar_summary " +
                "(period_code, report_period_label, row_order, total_sar_reports, on_time_sar_count, late_sar_count, " +
                "not_updated_count, on_time_rate, source_mode, validation_status, notes, file_name, uploaded_by, batch_id) " +
                "VALUES (?, ?, 1, ?, ?, ?, ?, ?, N'MANUAL_DIRECT', N'OK', ?, N'Nhập trực tiếp', ?, ?)",
                pi.periodCode, pi.label, finalTotal, onTimeCount, finalLate, finalNotUpdated, onTimeRate,
                summaryNote, uploadedBy, batchId
            );

            String syncNote = String.format(
                "[Nhập trực tiếp]: Kỳ %s có %d/%d báo cáo SAR được cập nhật đúng hạn (%d trễ hạn, %d chưa cập nhật).",
                pi.label, onTimeCount, finalTotal, finalLate, finalNotUpdated
            );
            syncToKpiDataPoints(pi.periodCode, pi.label, onTimeCount, syncNote, "MANUAL");

            JSONObject dataRes = buildDataResponse(pi.periodCode);
            dataRes.put("status", "SUCCESS");
            dataRes.put("message", "Đã lưu số liệu KPI C5.04 thành công.");
            return ResponseEntity.ok(dataRes.toString());

        } catch (Exception e) {
            log.error("Error saving C5.04 manual count", e);
            result.put("status", "ERROR");
            result.put("message", "Lỗi lưu số liệu C5.04: " + e.getMessage());
            return ResponseEntity.internalServerError().body(result.toString());
        }
    }

    // -------------------------------------------------------------------------
    // 4. GET /kpi/c504/data
    // -------------------------------------------------------------------------
    @GetMapping("/data")
    public ResponseEntity<String> getSarTimelinessData(
            @RequestParam(value = "period", required = false) String period) {
        try {
            PeriodInfo pi = normalizePeriod(period, null);
            JSONObject dataRes = buildDataResponse(pi.periodCode);
            dataRes.put("status", "SUCCESS");
            return ResponseEntity.ok(dataRes.toString());
        } catch (Exception e) {
            log.error("Error retrieving C5.04 data", e);
            JSONObject err = new JSONObject();
            err.put("status", "ERROR");
            err.put("message", "Không thể tải dữ liệu C5.04: " + e.getMessage());
            return ResponseEntity.internalServerError().body(err.toString());
        }
    }

    // -------------------------------------------------------------------------
    // 5. DELETE /kpi/c504/data
    // -------------------------------------------------------------------------
    @DeleteMapping("/data")
    public ResponseEntity<String> deleteSarTimelinessData(
            @RequestParam(value = "period") String period) {
        JSONObject res = new JSONObject();
        try {
            PeriodInfo pi = normalizePeriod(period, null);
            int deletedDetails = jdbcTemplate.update("DELETE FROM dbo.kpi_c504_sar_details WHERE period_code = ?", pi.periodCode);
            int deletedSummaries = jdbcTemplate.update("DELETE FROM dbo.kpi_c504_sar_summary WHERE period_code = ?", pi.periodCode);
            res.put("status", "SUCCESS");
            res.put("period_code", pi.periodCode);
            res.put("deleted_summaries", deletedSummaries);
            res.put("deleted_details", deletedDetails);
            return ResponseEntity.ok(res.toString());
        } catch (Exception e) {
            log.error("Error deleting C5.04 data", e);
            res.put("status", "ERROR");
            res.put("message", "Lỗi xóa dữ liệu C5.04: " + e.getMessage());
            return ResponseEntity.internalServerError().body(res.toString());
        }
    }

    // -------------------------------------------------------------------------
    // Helpers: Sheet detection & parsing
    // -------------------------------------------------------------------------
    private Sheet findDetailSheet(Workbook workbook) {
        for (int i = 0; i < workbook.getNumberOfSheets(); i++) {
            Sheet s = workbook.getSheetAt(i);
            String name = normalizeText(s.getSheetName());
            if (name.contains("huong dan")) continue;
            if (name.contains("danh sach") || name.contains("bao cao") || name.contains("sar") || name.contains("chi tiet")) {
                return s;
            }
        }
        if (workbook.getNumberOfSheets() > 0) {
            Sheet first = workbook.getSheetAt(0);
            if (hasHeaderMatching(first, "ten bao cao", "chuong trinh", "han cap nhat")) {
                return first;
            }
        }
        return null;
    }

    private Sheet findSummarySheet(Workbook workbook, Sheet detailSheet) {
        for (int i = 0; i < workbook.getNumberOfSheets(); i++) {
            Sheet s = workbook.getSheetAt(i);
            if (s == detailSheet) continue;
            String name = normalizeText(s.getSheetName());
            if (name.contains("huong dan")) continue;
            if (name.contains("tong hop") || name.contains("summary")) {
                return s;
            }
        }
        return null;
    }

    private boolean hasHeaderMatching(Sheet sheet, String... keywords) {
        for (int r = 0; r <= Math.min(12, sheet.getLastRowNum()); r++) {
            Row row = sheet.getRow(r);
            if (row == null) continue;
            StringBuilder sb = new StringBuilder();
            for (int c = 0; c < Math.min(15, row.getLastCellNum()); c++) {
                Cell cell = row.getCell(c);
                if (cell != null) sb.append(" ").append(normalizeText(cell.toString()));
            }
            String line = sb.toString();
            for (String kw : keywords) {
                if (line.contains(kw)) return true;
            }
        }
        return false;
    }

    private void parseDetailSheet(
            Sheet sheet,
            FormulaEvaluator evaluator,
            PeriodInfo defaultPeriod,
            String batchId,
            Map<String, List<SarDetailRow>> detailsByPeriod,
            Map<String, PeriodInfo> periodMeta,
            List<String> validationErrors) {

        int headerRowIdx = -1;
        int colStt = 0;
        int colPeriod = 1;
        int colCode = 2;
        int colTitle = 3;
        int colProgram = 4;
        int colType = 5;
        int colDeadline = 6;
        int colUpdatedDate = 7;
        int colUpdatedBy = 8;
        int colNotes = -1;

        for (int r = 0; r <= Math.min(15, sheet.getLastRowNum()); r++) {
            Row row = sheet.getRow(r);
            if (row == null) continue;
            boolean hasTitleCol = false;
            boolean hasSecondaryCol = false;
            for (int c = 0; c < Math.min(15, row.getLastCellNum()); c++) {
                String txt = normalizeText(getCellString(row.getCell(c), evaluator));
                if (txt.contains("ten bao cao") || txt.contains("sar")) {
                    hasTitleCol = true;
                } else if (txt.contains("chuong trinh") || txt.contains("han cap nhat") || txt.contains("nguoi cap nhat")) {
                    hasSecondaryCol = true;
                }
            }
            if (hasTitleCol && hasSecondaryCol) {
                headerRowIdx = r;
                for (int c = 0; c < Math.min(15, row.getLastCellNum()); c++) {
                    String h = normalizeText(getCellString(row.getCell(c), evaluator));
                    if (h.equals("stt")) colStt = c;
                    else if (h.contains("nam") || h.contains("ky")) colPeriod = c;
                    else if (h.contains("ma bao cao") || h.contains("ma sar")) colCode = c;
                    else if (h.contains("ten bao cao") || h.contains("tieu de")) colTitle = c;
                    else if (h.contains("chuong trinh") || h.contains("csgd") || h.contains("ctdt")) colProgram = c;
                    else if (h.contains("loai")) colType = c;
                    else if (h.contains("han cap nhat") || h.contains("deadline") || h.contains("ke hoach")) colDeadline = c;
                    else if (h.contains("ngay cap nhat") || h.contains("thuc te") || h.contains("updated at")) colUpdatedDate = c;
                    else if (h.contains("nguoi cap nhat") || h.contains("updated by") || h.contains("phu trach")) colUpdatedBy = c;
                    else if (h.contains("ghi chu")) colNotes = c;
                }
                break;
            }
        }

        if (headerRowIdx < 0) headerRowIdx = 3;

        for (int r = headerRowIdx + 1; r <= sheet.getLastRowNum(); r++) {
            Row row = sheet.getRow(r);
            if (row == null) continue;

            String sarTitle = getCellString(row.getCell(colTitle), evaluator);
            String programName = getCellString(row.getCell(colProgram), evaluator);
            String sarCode = getCellString(row.getCell(colCode), evaluator);

            if (sarTitle.isEmpty() && programName.isEmpty() && sarCode.isEmpty()) {
                continue;
            }

            LocalDate deadlineDate = parseLocalDate(row.getCell(colDeadline), evaluator);
            if (deadlineDate == null) {
                validationErrors.add(String.format(
                    "Dòng %d (\"%s\"): thiếu hoặc sai định dạng 'Hạn cập nhật theo kế hoạch' (dd/MM/yyyy).",
                    r + 1, !sarTitle.isEmpty() ? sarTitle : programName
                ));
                continue;
            }

            LocalDate updatedDate = parseLocalDate(row.getCell(colUpdatedDate), evaluator);
            String rawPeriod = getCellString(row.getCell(colPeriod), evaluator);
            PeriodInfo pi = rawPeriod.isEmpty() ? defaultPeriod : normalizePeriod(rawPeriod, defaultPeriod.periodCode);
            periodMeta.putIfAbsent(pi.periodCode, pi);

            Integer sttVal = parseNonNegativeInt(row.getCell(colStt), evaluator);

            SarDetailRow dr = new SarDetailRow();
            dr.rowOrder = sttVal != null ? sttVal : (r - headerRowIdx);
            dr.periodCode = pi.periodCode;
            dr.reportPeriodLabel = pi.label;
            dr.sarCode = sarCode;
            dr.sarTitle = !sarTitle.isEmpty() ? sarTitle : ("Báo cáo SAR - " + programName);
            dr.programName = !programName.isEmpty() ? programName : dr.sarTitle;
            dr.sarType = normalizeSarType(getCellString(row.getCell(colType), evaluator));
            dr.deadlineDate = deadlineDate;
            dr.updatedDate = updatedDate;
            dr.updatedByName = getCellString(row.getCell(colUpdatedBy), evaluator);
            dr.notes = colNotes >= 0 ? getCellString(row.getCell(colNotes), evaluator) : "";
            dr.batchId = batchId;

            if (updatedDate == null) {
                dr.isOnTime = false;
                dr.timelinessStatus = "NOT_UPDATED";
                dr.daysDiff = null;
            } else {
                int diff = (int) ChronoUnit.DAYS.between(updatedDate, deadlineDate);
                dr.daysDiff = diff;
                dr.isOnTime = diff >= 0;
                dr.timelinessStatus = dr.isOnTime ? "ON_TIME" : "LATE";
            }

            detailsByPeriod.computeIfAbsent(pi.periodCode, k -> new ArrayList<>()).add(dr);
        }
    }

    private void parseSummarySheet(
            Sheet sheet,
            FormulaEvaluator evaluator,
            PeriodInfo defaultPeriod,
            String originalFilename,
            String batchId,
            Map<String, SarSummaryRow> summaryFromSheet,
            Map<String, PeriodInfo> periodMeta) {

        int headerRowIdx = -1;
        int colPeriod = 1;
        int colTotal = 2;
        int colOnTime = 3;
        int colLate = 4;
        int colNotUpdated = 5;
        int colNote = -1;

        for (int r = 0; r <= Math.min(15, sheet.getLastRowNum()); r++) {
            Row row = sheet.getRow(r);
            if (row == null) continue;
            for (int c = 0; c < Math.min(12, row.getLastCellNum()); c++) {
                String txt = normalizeText(getCellString(row.getCell(c), evaluator));
                if (txt.contains("dung han") || txt.contains("tong so bao cao")) {
                    headerRowIdx = r;
                    break;
                }
            }
            if (headerRowIdx >= 0) {
                for (int c = 0; c < Math.min(12, row.getLastCellNum()); c++) {
                    String h = normalizeText(getCellString(row.getCell(c), evaluator));
                    if (h.contains("nam") || h.contains("ky")) colPeriod = c;
                    else if (h.contains("tong")) colTotal = c;
                    else if (h.contains("dung han") && !h.contains("ty le")) colOnTime = c;
                    else if (h.contains("tre han")) colLate = c;
                    else if (h.contains("chua cap nhat")) colNotUpdated = c;
                    else if (h.contains("ghi chu")) colNote = c;
                }
                break;
            }
        }

        if (headerRowIdx < 0) headerRowIdx = 3;

        for (int r = headerRowIdx + 1; r <= sheet.getLastRowNum(); r++) {
            Row row = sheet.getRow(r);
            if (row == null) continue;

            String rawPeriod = getCellString(row.getCell(colPeriod), evaluator);
            if (rawPeriod.isEmpty()) continue;

            Integer totalCount = parseNonNegativeInt(row.getCell(colTotal), evaluator);
            Integer onTimeCount = parseNonNegativeInt(row.getCell(colOnTime), evaluator);
            Integer lateCount = parseNonNegativeInt(row.getCell(colLate), evaluator);
            Integer notUpdatedCount = parseNonNegativeInt(row.getCell(colNotUpdated), evaluator);
            String notes = colNote >= 0 ? getCellString(row.getCell(colNote), evaluator) : "";

            int ot = onTimeCount != null ? onTimeCount : 0;
            int lt = lateCount != null ? lateCount : 0;
            int nu = notUpdatedCount != null ? notUpdatedCount : 0;
            int tot = totalCount != null ? totalCount : (ot + lt + nu);

            PeriodInfo pi = normalizePeriod(rawPeriod, defaultPeriod.periodCode);
            periodMeta.putIfAbsent(pi.periodCode, pi);

            SarSummaryRow sr = new SarSummaryRow();
            sr.periodCode = pi.periodCode;
            sr.reportPeriodLabel = pi.label;
            sr.totalSarReports = tot;
            sr.onTimeSarCount = ot;
            sr.lateSarCount = lt;
            sr.notUpdatedCount = nu;
            sr.onTimeRate = computeRate(ot, tot);
            sr.sourceMode = "EXCEL_UPLOAD";
            sr.validationStatus = "OK";
            sr.notes = notes;
            sr.fileName = originalFilename;
            sr.batchId = batchId;

            summaryFromSheet.put(pi.periodCode, sr);
        }
    }

    private JSONObject buildDataResponse(String targetPeriod) {
        JSONObject res = new JSONObject();
        res.put("kpi_code", "C5.04");
        res.put("active_period", targetPeriod);

        List<Map<String, Object>> dbRows = jdbcTemplate.queryForList(
            "SELECT id, period_code, report_period_label, row_order, total_sar_reports, on_time_sar_count, " +
            "late_sar_count, not_updated_count, on_time_rate, source_mode, validation_status, notes, file_name, batch_id, uploaded_at " +
            "FROM dbo.kpi_c504_sar_summary ORDER BY report_period_label ASC, id ASC"
        );

        JSONArray rowsArr = new JSONArray();
        JSONObject activeRow = null;
        JSONObject latestRow = null;
        String latestFileName = null;
        String latestUploadedAt = null;
        String latestBatchId = null;

        PeriodInfo targetInfo = normalizePeriod(targetPeriod, null);

        for (Map<String, Object> row : dbRows) {
            JSONObject jo = new JSONObject();
            String pCode = Objects.toString(row.get("period_code"), "");
            String label = Objects.toString(row.get("report_period_label"), "");
            int totalSar = row.get("total_sar_reports") != null ? ((Number) row.get("total_sar_reports")).intValue() : 0;
            int onTime = row.get("on_time_sar_count") != null ? ((Number) row.get("on_time_sar_count")).intValue() : 0;
            int late = row.get("late_sar_count") != null ? ((Number) row.get("late_sar_count")).intValue() : 0;
            int notUpdated = row.get("not_updated_count") != null ? ((Number) row.get("not_updated_count")).intValue() : 0;
            double rate = row.get("on_time_rate") != null ? ((Number) row.get("on_time_rate")).doubleValue() : computeRate(onTime, totalSar);

            jo.put("id", row.get("id"));
            jo.put("period_code", pCode);
            jo.put("report_period_label", label);
            jo.put("row_order", row.get("row_order"));
            jo.put("total_sar_reports", totalSar);
            jo.put("on_time_sar_count", onTime);
            jo.put("late_sar_count", late);
            jo.put("not_updated_count", notUpdated);
            jo.put("on_time_rate", rate);
            jo.put("source_mode", Objects.toString(row.get("source_mode"), "EXCEL_UPLOAD"));
            jo.put("validation_status", Objects.toString(row.get("validation_status"), "OK"));
            jo.put("notes", Objects.toString(row.get("notes"), ""));
            jo.put("file_name", Objects.toString(row.get("file_name"), ""));
            jo.put("batch_id", Objects.toString(row.get("batch_id"), ""));
            jo.put("uploaded_at", row.get("uploaded_at") != null ? row.get("uploaded_at").toString() : "");
            rowsArr.put(jo);

            if (pCode.equalsIgnoreCase(targetPeriod) || pCode.equalsIgnoreCase(targetInfo.periodCode)
                    || (!label.isEmpty() && targetPeriod.contains(label))) {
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
            int onTimeVal = selected.getInt("on_time_sar_count");
            int totalVal = selected.getInt("total_sar_reports");
            int lateVal = selected.getInt("late_sar_count");
            int notUpdVal = selected.getInt("not_updated_count");
            String pCode = selected.getString("period_code");
            String label = selected.getString("report_period_label");
            String srcMode = selected.optString("source_mode", "EXCEL_UPLOAD");

            res.put("active_row", selected);
            res.put("active_report_label", label);
            res.put("active_value", onTimeVal);
            String prefix = "MANUAL_DIRECT".equalsIgnoreCase(srcMode)
                    ? "Nhập trực tiếp"
                    : ("Từ tệp \"" + selected.optString("file_name", "Excel") + "\"");
            String calcNote = String.format(
                "[%s]: Kỳ %s có %d/%d báo cáo SAR cập nhật đúng hạn (%d trễ hạn, %d chưa cập nhật).",
                prefix, label, onTimeVal, totalVal, lateVal, notUpdVal
            );
            res.put("calc_note", calcNote);

            List<Map<String, Object>> detailRows = jdbcTemplate.queryForList(
                "SELECT TOP 500 id, period_code, report_period_label, row_order, sar_code, sar_title, " +
                "program_name, sar_type, deadline_date, updated_date, updated_by_name, is_on_time, timeliness_status, days_diff, notes " +
                "FROM dbo.kpi_c504_sar_details WHERE period_code = ? ORDER BY row_order ASC, id ASC",
                pCode
            );

            for (Map<String, Object> d : detailRows) {
                JSONObject dj = new JSONObject();
                dj.put("id", d.get("id"));
                dj.put("period_code", Objects.toString(d.get("period_code"), ""));
                dj.put("report_period_label", Objects.toString(d.get("report_period_label"), ""));
                dj.put("row_order", d.get("row_order"));
                dj.put("sar_code", Objects.toString(d.get("sar_code"), ""));
                dj.put("sar_title", Objects.toString(d.get("sar_title"), ""));
                dj.put("program_name", Objects.toString(d.get("program_name"), ""));
                dj.put("sar_type", Objects.toString(d.get("sar_type"), "CTĐT"));
                dj.put("deadline_date", formatSqlDate(d.get("deadline_date")));
                dj.put("updated_date", formatSqlDate(d.get("updated_date")));
                dj.put("updated_by_name", Objects.toString(d.get("updated_by_name"), ""));
                boolean isOnTime = d.get("is_on_time") instanceof Boolean
                        ? (Boolean) d.get("is_on_time")
                        : (d.get("is_on_time") instanceof Number && ((Number) d.get("is_on_time")).intValue() != 0);
                dj.put("is_on_time", isOnTime);
                dj.put("timeliness_status", Objects.toString(d.get("timeliness_status"), "NOT_UPDATED"));
                dj.put("days_diff", d.get("days_diff") != null ? ((Number) d.get("days_diff")).intValue() : JSONObject.NULL);
                dj.put("notes", Objects.toString(d.get("notes"), ""));
                detailsArr.put(dj);
            }
        } else {
            res.put("active_value", JSONObject.NULL);
        }
        res.put("details", detailsArr);

        if (latestFileName != null && !latestFileName.isEmpty()) res.put("file_name", latestFileName);
        if (latestUploadedAt != null && !latestUploadedAt.isEmpty()) res.put("uploaded_at", latestUploadedAt);
        if (latestBatchId != null && !latestBatchId.isEmpty()) res.put("batch_id", latestBatchId);

        return res;
    }

    private String formatSqlDate(Object val) {
        if (val == null) return "";
        if (val instanceof java.sql.Date sqlDate) {
            return sqlDate.toLocalDate().format(DISPLAY_DATE_FMT);
        }
        if (val instanceof LocalDate ld) {
            return ld.format(DISPLAY_DATE_FMT);
        }
        String s = val.toString().trim();
        if (s.length() >= 10) {
            try {
                return LocalDate.parse(s.substring(0, 10)).format(DISPLAY_DATE_FMT);
            } catch (Exception ignore) {}
        }
        return s;
    }

    private void syncToKpiDataPoints(String periodCode, String reportLabel, int actualValue, String notes, String entrySource) {
        try {
            Integer kpiId = null;
            try {
                kpiId = jdbcTemplate.queryForObject(
                    "SELECT TOP 1 kpi_id FROM dbo.kpi_definitions WHERE kpi_code = 'C5.04' AND (is_deleted = 0 OR is_deleted IS NULL)",
                    Integer.class
                );
            } catch (Exception ignore) {}

            if (kpiId == null) {
                log.warn("KPI definition C5.04 not found in dbo.kpi_definitions; skipping kpi_data_points sync.");
                return;
            }

            Integer periodId = null;
            try {
                periodId = jdbcTemplate.queryForObject(
                    "SELECT TOP 1 period_id FROM dbo.period_instances WHERE period_code = ? OR period_code LIKE ?",
                    Integer.class, periodCode, "%" + reportLabel + "%"
                );
            } catch (Exception ignore) {}

            if (periodId == null) {
                log.info("No matching period_id in dbo.period_instances for {}; skipping kpi_data_points sync for C5.04.", periodCode);
                return;
            }

            String checkSql = "SELECT TOP 1 data_id FROM dbo.kpi_data_points WHERE kpi_id = ? AND period_id = ? AND department_id IS NULL ORDER BY data_id DESC";
            List<Map<String, Object>> existingRows = jdbcTemplate.queryForList(checkSql, kpiId, periodId);

            if (!existingRows.isEmpty()) {
                int dataId = ((Number) existingRows.get(0).get("data_id")).intValue();
                String updateSql = "UPDATE dbo.kpi_data_points SET actual_value = ?, updated_at = GETDATE(), notes = ?, entry_source = ?, updated_by_system = 'KpiC504Controller', is_auto_locked = 1 WHERE data_id = ?";
                jdbcTemplate.update(updateSql, actualValue, notes, entrySource, dataId);
            } else {
                String insertSql = "INSERT INTO dbo.kpi_data_points (kpi_id, period_id, actual_value, updated_at, status_id, notes, entry_source, updated_by_system, is_auto_locked) VALUES (?, ?, ?, GETDATE(), 5, ?, ?, 'KpiC504Controller', 1)";
                jdbcTemplate.update(insertSql, kpiId, periodId, actualValue, notes, entrySource);
            }
        } catch (Exception e) {
            log.warn("Could not sync KPI C5.04 ({}) to kpi_data_points: {}", periodCode, e.getMessage());
        }
    }

    private void setNullableString(PreparedStatement ps, int index, String val) throws SQLException {
        if (val == null || val.trim().isEmpty()) {
            ps.setNull(index, Types.NVARCHAR);
        } else {
            ps.setString(index, val.trim());
        }
    }

    private LocalDate parseLocalDate(Cell cell, FormulaEvaluator evaluator) {
        if (cell == null) return null;
        try {
            if (cell.getCellType() == CellType.NUMERIC && DateUtil.isCellDateFormatted(cell)) {
                return cell.getLocalDateTimeCellValue().toLocalDate();
            }
            CellValue cv = evaluator.evaluate(cell);
            if (cv == null) return null;
            if (cv.getCellType() == CellType.NUMERIC) {
                double num = cv.getNumberValue();
                if (DateUtil.isValidExcelDate(num) && num >= 20000) {
                    return DateUtil.getLocalDateTime(num).toLocalDate();
                }
                return null;
            }
            if (cv.getCellType() == CellType.STRING) {
                String s = cv.getStringValue().trim();
                if (s.isEmpty()) return null;
                if (s.length() > 10 && (s.charAt(10) == 'T' || s.charAt(10) == ' ')) {
                    s = s.substring(0, 10);
                }
                for (DateTimeFormatter fmt : PARSE_DATE_FMTS) {
                    try {
                        return LocalDate.parse(s, fmt);
                    } catch (Exception ignore) {}
                }
            }
        } catch (Exception e) {
            log.debug("Could not parse date cell: {}", e.getMessage());
        }
        return null;
    }

    private String getCellString(Cell cell, FormulaEvaluator evaluator) {
        if (cell == null) return "";
        try {
            if (cell.getCellType() == CellType.NUMERIC && DateUtil.isCellDateFormatted(cell)) {
                LocalDate ld = cell.getLocalDateTimeCellValue().toLocalDate();
                return ld.format(DISPLAY_DATE_FMT);
            }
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

    private static class SarSummaryRow {
        int rowOrder;
        String periodCode;
        String reportPeriodLabel;
        int totalSarReports;
        int onTimeSarCount;
        int lateSarCount;
        int notUpdatedCount;
        double onTimeRate;
        String sourceMode;
        String validationStatus;
        String notes;
        String fileName;
        String batchId;
    }

    private static class SarDetailRow {
        int rowOrder;
        String periodCode;
        String reportPeriodLabel;
        String sarCode;
        String sarTitle;
        String programName;
        String sarType;
        LocalDate deadlineDate;
        LocalDate updatedDate;
        String updatedByName;
        boolean isOnTime;
        String timelinessStatus;
        Integer daysDiff;
        String notes;
        String batchId;
    }
}
