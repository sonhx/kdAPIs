package com.kpi;

import org.apache.poi.ss.usermodel.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.PreparedStatementSetter;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.*;

import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@ExtendWith(MockitoExtension.class)
class KpiH402ControllerTest {

    @Mock
    private KpiH402CalculationService calculationService;

    @Mock
    private JdbcTemplate jdbcTemplate;

    @Mock
    private kpiExtend kpiExtendService;

    @InjectMocks
    private KpiH402Controller controller;

    private MockMvc mockMvc;

    @BeforeEach
    void setup() {
        mockMvc = MockMvcBuilders.standaloneSetup(controller).build();
    }

    private Map<String, Object> sampleRow(String periodCode, String term, String sy, double score, String sourceMode, String fileName) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", 1L);
        row.put("period_code", periodCode);
        row.put("term", term);
        row.put("school_year", sy);
        row.put("report_period_label", term + " " + sy);
        row.put("row_order", 1);
        row.put("average_score", score);
        row.put("source_mode", sourceMode);
        row.put("validation_status", "OK");
        row.put("file_name", fileName);
        row.put("batch_id", "batch-1");
        row.put("uploaded_at", "2026-12-23T11:30:00");
        return row;
    }

    @Test
    void templateHasTwoSheetsAndFourColumns() throws Exception {
        MvcResult res = mockMvc.perform(get("/kpi/h402/template"))
                .andExpect(status().isOk())
                .andReturn();

        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(res.getResponse().getContentAsByteArray()))) {
            assertEquals(2, wb.getNumberOfSheets());
            assertEquals("H4.02 - Hai long SV TVVL", wb.getSheetName(0));
            assertEquals("Huongdan", wb.getSheetName(1));

            Sheet sheet = wb.getSheetAt(0);
            Row headerRow = sheet.getRow(3);
            assertNotNull(headerRow);
            assertEquals(4, headerRow.getLastCellNum());
            assertTrue(headerRow.getCell(1).getStringCellValue().contains("Học kỳ"));
            assertTrue(headerRow.getCell(2).getStringCellValue().contains("Năm học"));
            assertTrue(headerRow.getCell(3).getStringCellValue().contains("Điểm trung bình"));
        }
    }

    @Test
    void saveManualPersistsValidEntryAndRejectsInvalidInputs() throws Exception {
        // Out-of-range score (> 5.00)
        mockMvc.perform(post("/kpi/h402/save")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"term\":\"HK1\",\"school_year\":\"2025-2026\",\"average_score\":5.5,\"period\":\"TERM_2025-2026_HK1\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("ERROR"))
                .andExpect(jsonPath("$.message", containsString("1.00")));

        // Out-of-range score (< 1.00)
        mockMvc.perform(post("/kpi/h402/save")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"term\":\"HK1\",\"school_year\":\"2025-2026\",\"average_score\":0.5,\"period\":\"TERM_2025-2026_HK1\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("ERROR"));

        // Period mismatch (Policy 1A)
        mockMvc.perform(post("/kpi/h402/save")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"term\":\"HK2\",\"school_year\":\"2025-2026\",\"average_score\":4.2,\"period\":\"TERM_2025-2026_HK1\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("ERROR"))
                .andExpect(jsonPath("$.message", containsString("không khớp")));

        // Invalid school year
        mockMvc.perform(post("/kpi/h402/save")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"term\":\"HK1\",\"school_year\":\"2025-2028\",\"average_score\":4.2}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("ERROR"));

        // Valid save
        when(jdbcTemplate.queryForList(contains("SELECT id, period_code FROM dbo.kpi_h402_manual_summary")))
                .thenReturn(Collections.emptyList());
        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_h402_manual_summary ORDER BY")))
                .thenReturn(List.of(sampleRow("TERM_2025-2026_HK1", "HK1", "2025-2026", 4.15, "MANUAL_DIRECT", "")));

        mockMvc.perform(post("/kpi/h402/save")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"term\":\"HK1\",\"school_year\":\"2025-2026\",\"average_score\":4.15,\"period\":\"TERM_2025-2026_HK1\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"))
                .andExpect(jsonPath("$.kpi_code").value("H4.02"))
                .andExpect(jsonPath("$.active_period").value("TERM_2025-2026_HK1"))
                .andExpect(jsonPath("$.active_value").value(4.15))
                .andExpect(jsonPath("$.active_row.term").value("HK1"))
                .andExpect(jsonPath("$.active_row.school_year").value("2025-2026"));

        verify(jdbcTemplate, atLeastOnce()).update(contains("INSERT INTO dbo.kpi_h402_manual_summary"), any(PreparedStatementSetter.class));
        verify(kpiExtendService).invalidateKpisWithAssignmentsCache();
    }

    @Test
    void uploadExcelParsesValidFileAndEnforcesValidation() throws Exception {
        byte[] templateBytes = mockMvc.perform(get("/kpi/h402/template"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsByteArray();

        // 1) Valid upload
        byte[] validBytes;
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(templateBytes));
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet sheet = wb.getSheet("H4.02 - Hai long SV TVVL");
            Row row = sheet.getRow(4);
            row.getCell(1).setCellValue("HK2");
            row.getCell(2).setCellValue("2025-2026");
            if (row.getCell(3) == null) row.createCell(3);
            row.getCell(3).setCellValue(4.25);
            wb.write(out);
            validBytes = out.toByteArray();
        }

        when(jdbcTemplate.queryForList(contains("SELECT id, period_code FROM dbo.kpi_h402_manual_summary")))
                .thenReturn(Collections.emptyList());
        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_h402_manual_summary ORDER BY")))
                .thenReturn(List.of(sampleRow("TERM_2025-2026_HK2", "HK2", "2025-2026", 4.25, "EXCEL_UPLOAD", "mau_h402.xlsx")));

        MockMultipartFile validFile = new MockMultipartFile(
                "file", "mau_h402.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                validBytes
        );

        mockMvc.perform(multipart("/kpi/h402/upload")
                        .file(validFile)
                        .param("period", "TERM_2025-2026_HK2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"))
                .andExpect(jsonPath("$.active_period").value("TERM_2025-2026_HK2"))
                .andExpect(jsonPath("$.active_value").value(4.25));

        // 2) Mismatched period rejected (file has HK2 while card expects HK1)
        mockMvc.perform(multipart("/kpi/h402/upload")
                        .file(validFile)
                        .param("period", "TERM_2025-2026_HK1"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("ERROR"))
                .andExpect(jsonPath("$.message", containsString("không khớp")));

        // 3) Out-of-range score in Excel rejected
        byte[] badScoreBytes;
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(templateBytes));
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet sheet = wb.getSheet("H4.02 - Hai long SV TVVL");
            Row row = sheet.getRow(4);
            row.getCell(1).setCellValue("HK1");
            row.getCell(2).setCellValue("2025-2026");
            if (row.getCell(3) == null) row.createCell(3);
            row.getCell(3).setCellValue(6.0);
            wb.write(out);
            badScoreBytes = out.toByteArray();
        }
        MockMultipartFile badScoreFile = new MockMultipartFile(
                "file", "mau_h402_bad.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                badScoreBytes
        );
        mockMvc.perform(multipart("/kpi/h402/upload")
                        .file(badScoreFile)
                        .param("period", "TERM_2025-2026_HK1"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("ERROR"))
                .andExpect(jsonPath("$.message", containsString("1.00")));
    }

    @Test
    void getDataAndDeleteDataWorkForExactPeriodAndUnlockAutoSync() throws Exception {
        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_h402_manual_summary ORDER BY")))
                .thenReturn(List.of(sampleRow("TERM_2025-2026_HK1", "HK1", "2025-2026", 4.10, "MANUAL_DIRECT", "")));

        mockMvc.perform(get("/kpi/h402/data")
                        .param("period", "TERM_2025-2026_HK1")
                        .param("exact_period", "true"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"))
                .andExpect(jsonPath("$.active_value").value(4.1));

        Map<String, Object> existing = new LinkedHashMap<>();
        existing.put("id", 1L);
        existing.put("period_code", "TERM_2025-2026_HK1");
        when(jdbcTemplate.queryForList(contains("SELECT id, period_code FROM dbo.kpi_h402_manual_summary")))
                .thenReturn(List.of(existing));
        when(jdbcTemplate.update(eq("DELETE FROM dbo.kpi_h402_manual_summary WHERE id = ?"), eq(1L)))
                .thenReturn(1);

        Map<String, Object> kpiRow = new LinkedHashMap<>();
        kpiRow.put("kpi_id", 33);
        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_definitions WHERE kpi_code = 'H4.02'")))
                .thenReturn(List.of(kpiRow));
        when(jdbcTemplate.queryForObject(
                contains("FROM dbo.period_instances WHERE period_code = ?"),
                eq(Integer.class),
                eq("TERM_2025-2026_HK1"),
                eq("%2025-2026%"),
                eq("%HK1%")
        )).thenReturn(99);
        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_h402_manual_summary ORDER BY")))
                .thenReturn(Collections.emptyList());

        mockMvc.perform(delete("/kpi/h402/data")
                        .param("period", "TERM_2025-2026_HK1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"))
                .andExpect(jsonPath("$.deleted_count").value(1));

        verify(jdbcTemplate).update(
                contains("SET is_auto_locked = 0"),
                eq(33),
                eq(99)
        );
        verify(kpiExtendService).invalidateKpisWithAssignmentsCache();
    }

    @Test
    void normalizeHelpersHandleCommonVariants() {
        assertEquals("HK1", controller.normalizeSemester("HK1"));
        assertEquals("HK1", controller.normalizeSemester("Học kỳ 1"));
        assertEquals("HK2", controller.normalizeSemester("Học kì II"));
        assertEquals("HK3", controller.normalizeSemester("Học kỳ hè"));
        assertEquals("HK3", controller.normalizeSemester("Summer"));
        assertNull(controller.normalizeSemester("HK4"));
        assertNull(controller.normalizeSemester("Kỳ mùa xuân"));

        assertEquals("2025-2026", controller.normalizeSchoolYear("2025-2026"));
        assertEquals("2025-2026", controller.normalizeSchoolYear("2025/2026"));
        assertNull(controller.normalizeSchoolYear("2025-2025"));
        assertNull(controller.normalizeSchoolYear("2025-2028"));
    }

    @Test
    void saveManualWithBackfillAllowsHistoricalTermAndCreatesMissingPeriodInstance() throws Exception {
        when(jdbcTemplate.queryForList(contains("SELECT id, period_code FROM dbo.kpi_h402_manual_summary")))
                .thenReturn(Collections.emptyList());
        Map<String, Object> kpiRow = new LinkedHashMap<>();
        kpiRow.put("kpi_id", 33);
        kpiRow.put("target", 3.5);
        when(jdbcTemplate.queryForList(contains("SELECT TOP 1 kpi_id, target FROM dbo.kpi_definitions WHERE kpi_code = 'H4.02'")))
                .thenReturn(List.of(kpiRow));
        when(jdbcTemplate.queryForObject(
                contains("FROM dbo.period_instances WHERE period_code = ?"),
                eq(Integer.class),
                eq("TERM_2024-2025_HK1"),
                eq("%2024-2025%"),
                eq("%HK1%")
        )).thenReturn(null);
        when(kpiExtendService.resolveOrCreatePeriodInstanceByCode(6, "term", "TERM_2024-2025_HK1"))
                .thenReturn(501);
        when(jdbcTemplate.queryForList(contains("SELECT TOP 1 data_id FROM dbo.kpi_data_points"), any(Object[].class)))
                .thenReturn(Collections.emptyList());
        when(jdbcTemplate.queryForList(contains("SELECT DISTINCT department_id FROM dbo.kpi_assignments"), eq(String.class), eq(33)))
                .thenReturn(Collections.emptyList());
        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_h402_manual_summary ORDER BY")))
                .thenReturn(List.of(sampleRow("TERM_2024-2025_HK1", "HK1", "2024-2025", 3.95, "MANUAL_DIRECT", "")));

        mockMvc.perform(post("/kpi/h402/save")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"term\":\"HK1\",\"school_year\":\"2024-2025\",\"average_score\":3.95,\"period\":\"TERM_2025-2026_HK2\",\"is_backfill\":true,\"department_id\":\"DEPT_CTSV\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"))
                .andExpect(jsonPath("$.active_period").value("TERM_2024-2025_HK1"))
                .andExpect(jsonPath("$.active_value").value(3.95));

        verify(kpiExtendService).resolveOrCreatePeriodInstanceByCode(6, "term", "TERM_2024-2025_HK1");
        verify(jdbcTemplate).update(
                contains("INSERT INTO dbo.kpi_data_points (kpi_id, period_id, department_id"),
                eq(33),
                eq(501),
                eq("DEPT_CTSV"),
                any(),
                eq(5),
                anyString(),
                eq("MANUAL_DIRECT")
        );
    }

    @Test
    void recalculateSupportsTargetedBackfillPeriodAndOverwriteConfirmation() throws Exception {
        org.json.JSONObject confirmResp = new org.json.JSONObject();
        confirmResp.put("status", "CONFIRM_OVERWRITE_LOCKED");
        confirmResp.put("requires_confirmation", true);
        confirmResp.put("period_code", "TERM_2024-2025_HK2");

        when(calculationService.calculateAndSaveH402(isNull(), eq(true), eq("TERM_2024-2025_HK2"), eq(42), eq(false)))
                .thenReturn(confirmResp);

        mockMvc.perform(post("/kpi/calculate/h402")
                        .param("periodCode", "TERM_2024-2025_HK2")
                        .param("periodId", "42"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CONFIRM_OVERWRITE_LOCKED"))
                .andExpect(jsonPath("$.requires_confirmation").value(true));

        org.json.JSONObject successResp = new org.json.JSONObject();
        successResp.put("status", "SUCCESS");
        successResp.put("period_code", "TERM_2024-2025_HK2");
        successResp.put("actual_value", 4.15);

        when(calculationService.calculateAndSaveH402(isNull(), eq(true), eq("TERM_2024-2025_HK2"), isNull(), eq(true)))
                .thenReturn(successResp);

        mockMvc.perform(post("/kpi/h402/recalculate")
                        .param("period", "HK2 2024-2025")
                        .param("overwriteLocked", "true"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"))
                .andExpect(jsonPath("$.actual_value").value(4.15));
    }
}
