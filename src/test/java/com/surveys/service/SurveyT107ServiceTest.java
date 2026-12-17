package com.surveys.service;

import com.kpi.KpiH402CalculationService;
import com.kpi.KpiH403CalculationService;
import com.kpi.KpiH404CalculationService;
import com.kpi.KpiH405CalculationService;
import com.kpi.kpiExtend;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.sql.Date;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class SurveyT107ServiceTest {

    @Mock
    private JdbcTemplate jdbcTemplate;

    @Mock
    private TransactionTemplate transactionTemplate;

    @Mock
    private SurveyStatsService surveyStatsService;

    @Mock
    private kpiExtend kpiExtendService;

    @Mock
    private KpiH402CalculationService kpiH402CalculationService;

    @Mock
    private KpiH403CalculationService kpiH403CalculationService;

    @Mock
    private KpiH404CalculationService kpiH404CalculationService;

    @Mock
    private KpiH405CalculationService kpiH405CalculationService;

    @InjectMocks
    private SurveyT107Service surveyT107Service;

    @Test
    void normalizePeriodInputConvertsDisplayLabelsToCodes() {
        assertEquals("TERM_2025-2026_HK2", SurveyT107Service.normalizePeriodInput("Học kỳ 2 (Năm học 2025-2026)"));
        assertEquals("2025-HK1", SurveyT107Service.normalizePeriodInput("Học kỳ 1 năm 2025"));
        assertEquals("2025-2026", SurveyT107Service.normalizePeriodInput("Năm học 2025-2026"));
        assertEquals("2026", SurveyT107Service.normalizePeriodInput("Năm 2026"));
        assertEquals("2026-11", SurveyT107Service.normalizePeriodInput("Tháng 11/2026"));
        assertEquals("2026-Q1", SurveyT107Service.normalizePeriodInput("Quý 1/2026"));
        assertNull(SurveyT107Service.normalizePeriodInput("null"));
        assertNull(SurveyT107Service.normalizePeriodInput(""));
    }

    @Test
    void syncToKpiDataPointsResolvesCycleScopedPeriodAndUpsertsInstitutionalAndDepartmentRows() {
        Map<String, Object> kpiDef = new HashMap<>();
        kpiDef.put("kpi_id", 45);
        kpiDef.put("cycle_id", 2);
        kpiDef.put("cycle_type", "term");

        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_definitions")))
                .thenReturn(List.of(kpiDef));

        // Searching period_instances within cycle_id = 2 for default "2025-2026" returns empty,
        // and incompatible schoolyear string must NOT call resolveOrCreatePeriodInstanceByCode.
        when(jdbcTemplate.query(
                contains("WHERE cycle_id = ? AND (period_code = ? OR period_code LIKE ?)"),
                any(RowMapper.class),
                eq(2),
                eq("2025-2026"),
                eq("%2025-2026")))
                .thenReturn(Collections.emptyList());

        // Falls back to T1.07's active reporting period (current period in progress -> previous period)
        when(kpiExtendService.getOrCreatePeriodInstance(eq(2), eq("term"), any(java.util.Date.class)))
                .thenReturn(716, 715);

        Map<String, Object> currDates = new HashMap<>();
        currDates.put("start_date", Date.valueOf("2026-08-01"));
        currDates.put("end_date", Date.valueOf("2099-01-31"));
        when(jdbcTemplate.queryForList(contains("SELECT start_date, end_date FROM dbo.period_instances"), eq(716)))
                .thenReturn(List.of(currDates));

        // Institutional row missing -> INSERT without target column; department 101 exists -> UPDATE
        when(jdbcTemplate.query(
                contains("AND department_id IS NULL"),
                any(RowMapper.class),
                eq(45),
                eq(715)))
                .thenReturn(Collections.emptyList());
        when(jdbcTemplate.queryForList(
                contains("FROM dbo.kpi_assignments WHERE kpi_id = ?"),
                eq(String.class),
                eq(45)))
                .thenReturn(List.of("101"));
        when(jdbcTemplate.query(
                contains("AND department_id = ?"),
                any(RowMapper.class),
                eq(45),
                eq(715),
                eq("101")))
                .thenReturn(List.of(9001));

        Integer syncedPeriod = surveyT107Service.syncToKpiDataPoints(3.3, "survey.xlsx", "2025-2026", 15700, null);

        assertEquals(715, syncedPeriod);
        verify(kpiExtendService, never()).resolveOrCreatePeriodInstanceByCode(anyInt(), anyString(), anyString());
        verify(jdbcTemplate).update(
                contains("INSERT INTO dbo.kpi_data_points (kpi_id, period_id, actual_value, status_id, notes, updated_at)"),
                eq(45),
                eq(715),
                eq(3.3),
                contains("15700")
        );
        verify(jdbcTemplate).update(
                contains("UPDATE dbo.kpi_data_points SET actual_value = ?, status_id = 5, notes = ?"),
                eq(3.3),
                contains("15700"),
                eq(9001)
        );
    }

    @Test
    @SuppressWarnings("unchecked")
    void processT107ExcelInvalidatesAssignmentsCacheAfterTransactionCommits() throws Exception {
        byte[] xlsx;
        try (XSSFWorkbook wb = new XSSFWorkbook()) {
            Sheet sheet = wb.createSheet("data");
            Row header = sheet.createRow(0);
            header.createCell(0).setCellValue("Mã sinh viên");
            header.createCell(1).setCellValue("Họ và tên");
            header.createCell(2).setCellValue("Mức độ hài lòng");
            Row r1 = sheet.createRow(1);
            r1.createCell(0).setCellValue("B21DCCN001");
            r1.createCell(1).setCellValue("Nguyen Van A");
            r1.createCell(2).setCellValue(4);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            wb.write(out);
            xlsx = out.toByteArray();
        }

        when(transactionTemplate.execute(any())).thenAnswer(inv -> {
            TransactionCallback<JSONObject> cb = inv.getArgument(0);
            return cb.doInTransaction(mock(TransactionStatus.class));
        });
        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_definitions")))
                .thenReturn(Collections.emptyList());

        JSONObject res = surveyT107Service.processT107Excel(
                new ByteArrayInputStream(xlsx),
                "test_t107.xlsx",
                "TERM_2025-2026_HK2",
                "Admin",
                null
        );

        assertEquals(200, res.getInt("code"));
        assertEquals(4.0, res.getDouble("average_score"));
        verify(kpiExtendService, times(1)).invalidateKpisWithAssignmentsCache();
    }

    @Test
    @SuppressWarnings("unchecked")
    void processT107ExcelParsesStructuredGridHeadersExcludesSttAndOpenTextAndTriggersH4Kpis() throws Exception {
        byte[] xlsx;
        try (XSSFWorkbook wb = new XSSFWorkbook()) {
            Sheet sheet = wb.createSheet("data");
            Row header = sheet.createRow(0);
            header.createCell(0).setCellValue("STT");
            header.createCell(1).setCellValue("Mã sinh viên");
            header.createCell(2).setCellValue("Họ và tên");
            header.createCell(3).setCellValue("2.5: 5. Hoạt động ngoại khóa phát triển kỹ năng - Các hoạt động ngoại khóa được tổ chức đa dạng, phong phú.");
            header.createCell(4).setCellValue("2.8: 8. Hoạt động tư vấn việc làm - Bạn nhận được thông tin việc làm/kết nối doanh nghiệp kịp thời.");
            header.createCell(5).setCellValue("2.12: 12. Chất lượng phục vụ của các phòng, trung tâm, dịch vụ hỗ trợ - Các phòng/ban hành chính phục vụ sinh viên nhiệt tình, nhanh chóng.");
            header.createCell(6).setCellValue("2.12: 12. Chất lượng phục vụ của các phòng, trung tâm, dịch vụ hỗ trợ - Thư viện, phòng thí nghiệm, trung tâm học liệu đáp ứng tốt nhu cầu học tập.");
            header.createCell(7).setCellValue("2.16: Bạn có đề xuất hay góp ý nào để Học viện cải thiện tốt hơn các dịch vụ hỗ trợ sinh viên không?");

            Row r1 = sheet.createRow(1);
            r1.createCell(0).setCellValue(1); // STT=1 must NOT be counted as rating
            r1.createCell(1).setCellValue("B21DCCN001");
            r1.createCell(2).setCellValue("Nguyen Van A");
            r1.createCell(3).setCellValue(5);
            r1.createCell(4).setCellValue(4);
            r1.createCell(5).setCellValue(3);
            r1.createCell(6).setCellValue(4);
            r1.createCell(7).setCellValue("5"); // open text must NOT be counted as rating

            ByteArrayOutputStream out = new ByteArrayOutputStream();
            wb.write(out);
            xlsx = out.toByteArray();
        }

        when(transactionTemplate.execute(any())).thenAnswer(inv -> {
            TransactionCallback<JSONObject> cb = inv.getArgument(0);
            return cb.doInTransaction(mock(TransactionStatus.class));
        });
        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_definitions")))
                .thenReturn(Collections.emptyList());
        when(kpiH402CalculationService.calculateAndSaveH402(isNull(), eq(true)))
                .thenReturn(new JSONObject().put("status", "SUCCESS").put("actual_value", 4.0));
        when(kpiH403CalculationService.calculateAndSaveH403(isNull(), eq(true)))
                .thenReturn(new JSONObject().put("status", "SUCCESS").put("actual_value", 5.0));
        when(kpiH404CalculationService.calculateAndSaveH404(isNull(), eq(true)))
                .thenReturn(new JSONObject().put("status", "SUCCESS").put("actual_value", 4.0));
        when(kpiH405CalculationService.calculateAndSaveH405(isNull(), eq(true)))
                .thenReturn(new JSONObject().put("status", "SUCCESS").put("actual_value", 4.0));

        JSONObject res = surveyT107Service.processT107Excel(
                new ByteArrayInputStream(xlsx),
                "Khảo sát hài lòng SV về học phần.xlsx",
                "TERM_2025-2026_HK2",
                "Admin",
                null
        );

        assertEquals(200, res.getInt("code"));
        assertEquals(1, res.getInt("total_responses"));
        // Average across cols 3..6 only: (5 + 4 + 3 + 4) / 4 = 4.0 (STT=1 and open text "5" excluded)
        assertEquals(4.0, res.getDouble("average_score"));
        assertEquals(3, res.getInt("structured_questions_count"));
        assertTrue(res.has("related_kpis"));
        assertEquals(4.0, res.getJSONObject("related_kpis").getJSONObject("H4.02").getDouble("actual_value"));
        assertEquals(5.0, res.getJSONObject("related_kpis").getJSONObject("H4.03").getDouble("actual_value"));

        // Verify structured survey_questions upserts and JSON choices answer batch
        verify(jdbcTemplate, times(3)).update(contains("INTO dbo.survey_questions"), any(Object[].class));
        ArgumentCaptor<Object[]> answerBatchCaptor = ArgumentCaptor.forClass(Object[].class);
        verify(jdbcTemplate).update(contains("INSERT INTO dbo.survey_response_answers"), answerBatchCaptor.capture());

        Object[] capturedParams = answerBatchCaptor.getValue();
        // 3 grid questions for 1 student = 3 answer rows * 4 params = 12 params
        assertEquals(12, capturedParams.length);
        // Check question 2.12 (3rd question) JSON contains both matrix rows
        String q212Choices = ((SqlParameterValue) capturedParams[11]).getValue().toString();
        JSONArray arr = new JSONArray(q212Choices);
        assertEquals(2, arr.length());
        assertEquals("3", arr.getJSONObject(0).getString("textCot"));
        assertEquals("4", arr.getJSONObject(1).getString("textCot"));

        verify(kpiH402CalculationService).calculateAndSaveH402(null, true);
        verify(kpiH403CalculationService).calculateAndSaveH403(null, true);
        verify(kpiH404CalculationService).calculateAndSaveH404(null, true);
        verify(kpiH405CalculationService).calculateAndSaveH405(null, true);
    }

    @Test
    @SuppressWarnings("unchecked")
    void generateT107TemplateFollowsPtitThemeAndParsesRoundTrip() throws Exception {
        byte[] bytes = surveyT107Service.generateT107ExcelTemplate();
        assertTrue(bytes.length > 0);

        try (XSSFWorkbook wb = new XSSFWorkbook(new ByteArrayInputStream(bytes))) {
            assertEquals(2, wb.getNumberOfSheets());
            assertEquals("data", wb.getSheetName(0));
            assertEquals("Huongdan", wb.getSheetName(1));

            Sheet dataSheet = wb.getSheetAt(0);
            assertEquals("HỌC VIỆN CÔNG NGHỆ BƯU CHÍNH VIỄN THÔNG", dataSheet.getRow(0).getCell(0).getStringCellValue());
            assertEquals("Biểu mẫu nhập liệu KPI T1.07 — MỨC ĐỘ HÀI LÒNG SV VỀ CTĐT", dataSheet.getRow(1).getCell(0).getStringCellValue());
            Row headerRow = dataSheet.getRow(3);
            assertEquals(38, headerRow.getLastCellNum());
            assertEquals("Họ tên sinh viên", headerRow.getCell(0).getStringCellValue());
            assertEquals("Mã sinh viên", headerRow.getCell(1).getStringCellValue());
            assertEquals("Ngành", headerRow.getCell(6).getStringCellValue());
            assertEquals("Họ tên GV", headerRow.getCell(12).getStringCellValue());
            assertTrue(headerRow.getCell(13).getStringCellValue().startsWith("1.1: Mục tiêu và Chuẩn đầu ra học phần - "));
            assertTrue(headerRow.getCell(34).getStringCellValue().startsWith("1.6: Đánh giá tổng thể - "));
            assertEquals("2.3: Đề xuất cụ thể để nâng cao chất lượng học phần:", headerRow.getCell(37).getStringCellValue());

            Sheet guideSheet = wb.getSheetAt(1);
            assertEquals("HỌC VIỆN CÔNG NGHỆ BƯU CHÍNH VIỄN THÔNG", guideSheet.getRow(0).getCell(0).getStringCellValue());
            assertTrue(guideSheet.getRow(1).getCell(0).getStringCellValue().startsWith("HƯỚNG DẪN SỬ DỤNG BIỂU MẪU NHẬP LIỆU KPI T1.07"));
        }

        when(transactionTemplate.execute(any())).thenAnswer(inv -> {
            TransactionCallback<JSONObject> cb = inv.getArgument(0);
            return cb.doInTransaction(mock(TransactionStatus.class));
        });
        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_definitions")))
                .thenReturn(Collections.emptyList());

        JSONObject res = surveyT107Service.processT107Excel(
                new ByteArrayInputStream(bytes),
                "mau_t107_hai_long_sv_ctdt.xlsx",
                "TERM_2025-2026_HK2",
                "Admin",
                null
        );

        assertEquals(200, res.getInt("code"));
        assertEquals(2, res.getInt("total_responses"));
        // 2 sample rows: all 22 criteria = "5 = Rất đồng ý" (5.0) and "4 = Đồng ý" (4.0) -> avg 4.5
        assertEquals(4.5, res.getDouble("average_score"), 0.001);
        assertEquals(5, res.getInt("structured_questions_count"));

        ArgumentCaptor<Object[]> responseBatchCaptor = ArgumentCaptor.forClass(Object[].class);
        verify(jdbcTemplate).update(contains("INSERT INTO dbo.survey_responses"), responseBatchCaptor.capture());
        Object[] respParams = responseBatchCaptor.getValue();
        // Verify first student metadata was NOT shadowed by Họ tên GV / Lớp
        String firstRespMeta = String.join("|",
                java.util.Arrays.stream(respParams)
                        .map(p -> p instanceof SqlParameterValue ? String.valueOf(((SqlParameterValue) p).getValue()) : String.valueOf(p))
                        .toArray(String[]::new));
        assertTrue(firstRespMeta.contains("B25DCCN001"));
        assertTrue(firstRespMeta.contains("Nguyễn Văn An"));
        assertTrue(firstRespMeta.contains("Công nghệ thông tin"));
        assertFalse(firstRespMeta.contains("Trần Văn Minh"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void processT107ExcelParsesRawSlinkExportAndSkipsIncompleteRows() throws Exception {
        byte[] xlsx;
        try (XSSFWorkbook wb = new XSSFWorkbook()) {
            Sheet sheet = wb.createSheet("Khảo sát hài lòng SV về học phầ");
            Row header = sheet.createRow(0);
            header.createCell(0).setCellValue("Họ tên sinh viên");
            header.createCell(1).setCellValue("Mã sinh viên");
            header.createCell(2).setCellValue("Giới tính");
            header.createCell(3).setCellValue("Lớp");
            header.createCell(4).setCellValue("Ngành");
            header.createCell(5).setCellValue("Trạng thái");
            header.createCell(6).setCellValue("Mã GV");
            header.createCell(7).setCellValue("Họ tên GV");
            header.createCell(8).setCellValue("1.1: Mục tiêu và Chuẩn đầu ra học phần - Mục tiêu và chuẩn đầu ra của học phần được giới thiệu rõ ràng ngay từ đầu môn học.");
            header.createCell(9).setCellValue("1.3: Phương pháp giảng dạy - Giảng viên sử dụng phương pháp giảng dạy rõ ràng, dễ hiểu, giúp sinh viên tiếp thu bài hiệu quả.");
            header.createCell(10).setCellValue("2.1: Những điểm mạnh nổi bật nhất của học phần:");

            Row completed = sheet.createRow(1);
            completed.createCell(0).setCellValue("Trần Bảo Ngọc");
            completed.createCell(1).setCellValue("B23DCAT045");
            completed.createCell(2).setCellValue("Nữ");
            completed.createCell(3).setCellValue("D23CQAT01-B");
            completed.createCell(4).setCellValue("An toàn thông tin");
            completed.createCell(5).setCellValue("Đã hoàn thành");
            completed.createCell(6).setCellValue("GV099");
            completed.createCell(7).setCellValue("TS. Lê Hoàng");
            completed.createCell(8).setCellValue("5 = Rất đồng ý");
            completed.createCell(9).setCellValue("3 = Bình thường");
            completed.createCell(10).setCellValue("5"); // open text must be ignored

            Row incomplete = sheet.createRow(2);
            incomplete.createCell(0).setCellValue("Phạm Minh Đức");
            incomplete.createCell(1).setCellValue("B23DCAT046");
            incomplete.createCell(2).setCellValue("Nam");
            incomplete.createCell(3).setCellValue("D23CQAT01-B");
            incomplete.createCell(4).setCellValue("An toàn thông tin");
            incomplete.createCell(5).setCellValue("Chưa thực hiện");
            incomplete.createCell(6).setCellValue("GV099");
            incomplete.createCell(7).setCellValue("TS. Lê Hoàng");

            ByteArrayOutputStream out = new ByteArrayOutputStream();
            wb.write(out);
            xlsx = out.toByteArray();
        }

        when(transactionTemplate.execute(any())).thenAnswer(inv -> {
            TransactionCallback<JSONObject> cb = inv.getArgument(0);
            return cb.doInTransaction(mock(TransactionStatus.class));
        });
        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_definitions")))
                .thenReturn(Collections.emptyList());

        JSONObject res = surveyT107Service.processT107Excel(
                new ByteArrayInputStream(xlsx),
                "Khảo_sát_hài_lòng_SV_về_học_phần_-_short.xlsx",
                "TERM_2025-2026_HK2",
                "Admin",
                null
        );

        assertEquals(200, res.getInt("code"));
        assertEquals(1, res.getInt("total_responses"));
        // (5 + 3) / 2 = 4.0; incomplete row skipped; "Giảng viên..." rating column preserved
        assertEquals(4.0, res.getDouble("average_score"), 0.001);
        assertEquals(2, res.getInt("structured_questions_count"));
    }
}

