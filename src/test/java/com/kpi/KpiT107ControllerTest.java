package com.kpi;

import com.surveys.service.SurveyT107Service;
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
class KpiT107ControllerTest {

    @Mock
    private JdbcTemplate jdbcTemplate;

    @Mock
    private kpiExtend kpiExtendService;

    @Mock
    private SurveyT107Service surveyT107Service;

    @Mock
    private KpiT107CalculationService calculationService;

    @InjectMocks
    private KpiT107Controller controller;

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
        row.put("uploaded_at", "2026-12-23T15:20:00");
        return row;
    }

    @Test
    void templateHasTwoSheetsAndThreeColumns() throws Exception {
        MvcResult res = mockMvc.perform(get("/kpi/t107/template"))
                .andExpect(status().isOk())
                .andReturn();

        byte[] content = res.getResponse().getContentAsByteArray();
        KpiTemplateProfileHelper.TemplateMetadata meta = KpiTemplateProfileHelper.readMetadata(content);
        assertNotNull(meta);
        assertEquals("SHORT", meta.profile);

        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(content))) {
            assertEquals(2, wb.getNumberOfSheets());
            assertEquals("T1.07 - Hai long SV", wb.getSheetName(0));
            assertEquals("Huongdan", wb.getSheetName(1));
            assertEquals(0, wb.getActiveSheetIndex());

            Sheet sheet = wb.getSheetAt(0);
            Row headerRow = sheet.getRow(3);
            assertNotNull(headerRow);
            assertEquals(3, headerRow.getLastCellNum());
            assertTrue(headerRow.getCell(0).getStringCellValue().contains("Học kỳ"));
            assertTrue(headerRow.getCell(1).getStringCellValue().contains("Năm học"));
            assertTrue(headerRow.getCell(2).getStringCellValue().contains("Điểm trung bình"));
        }
    }

    @Test
    void longFormUsesShortTemplateAndLegacyFlagDelegatesToSurveyT107Service() throws Exception {
        MvcResult longRes = mockMvc.perform(get("/kpi/t107/template").param("long_form", "true"))
                .andExpect(status().isOk())
                .andReturn();

        byte[] longContent = longRes.getResponse().getContentAsByteArray();
        KpiTemplateProfileHelper.TemplateMetadata longMeta = KpiTemplateProfileHelper.readMetadata(longContent);
        assertNotNull(longMeta);
        assertEquals("LONG", longMeta.profile);
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(longContent))) {
            assertEquals(2, wb.getNumberOfSheets());
            assertEquals("T1.07 - Hai long SV", wb.getSheetName(0));
            assertEquals("Huongdan", wb.getSheetName(1));
            assertEquals(3, wb.getSheetAt(0).getRow(3).getLastCellNum());
        }
        verify(surveyT107Service, never()).generateT107ExcelTemplate();

        byte[] dummyLegacyLong = new byte[]{1, 2, 3, 4};
        when(surveyT107Service.generateT107ExcelTemplate()).thenReturn(dummyLegacyLong);

        MvcResult legacyRes = mockMvc.perform(get("/kpi/t107/template").param("legacy_long_form", "true"))
                .andExpect(status().isOk())
                .andReturn();

        assertArrayEquals(dummyLegacyLong, legacyRes.getResponse().getContentAsByteArray());
        verify(surveyT107Service).generateT107ExcelTemplate();
    }

    @Test
    void saveManualPersistsValidEntryAndRejectsInvalidInputs() throws Exception {
        // Out-of-range score (> 5.00)
        mockMvc.perform(post("/kpi/t107/save")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"term\":\"HK1\",\"school_year\":\"2025-2026\",\"average_score\":5.5,\"period\":\"TERM_2025-2026_HK1\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("ERROR"))
                .andExpect(jsonPath("$.message", containsString("1.00")));

        // Out-of-range score (< 1.00)
        mockMvc.perform(post("/kpi/t107/save")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"term\":\"HK1\",\"school_year\":\"2025-2026\",\"average_score\":0.5,\"period\":\"TERM_2025-2026_HK1\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("ERROR"));

        // Period mismatch (Policy 1A)
        mockMvc.perform(post("/kpi/t107/save")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"term\":\"HK2\",\"school_year\":\"2025-2026\",\"average_score\":4.2,\"period\":\"TERM_2025-2026_HK1\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("ERROR"))
                .andExpect(jsonPath("$.message", containsString("không khớp")));

        // Invalid school year
        mockMvc.perform(post("/kpi/t107/save")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"term\":\"HK1\",\"school_year\":\"2025-2028\",\"average_score\":4.2}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("ERROR"));

        // Valid save
        when(jdbcTemplate.queryForList(contains("SELECT id, period_code FROM dbo.kpi_t107_manual_summary")))
                .thenReturn(Collections.emptyList());
        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_t107_manual_summary ORDER BY")))
                .thenReturn(List.of(sampleRow("TERM_2025-2026_HK1", "HK1", "2025-2026", 4.15, "MANUAL_DIRECT", "")));

        mockMvc.perform(post("/kpi/t107/save")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"term\":\"HK1\",\"school_year\":\"2025-2026\",\"average_score\":4.15,\"period\":\"TERM_2025-2026_HK1\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"))
                .andExpect(jsonPath("$.kpi_code").value("T1.07"))
                .andExpect(jsonPath("$.active_period").value("TERM_2025-2026_HK1"))
                .andExpect(jsonPath("$.active_value").value(4.15))
                .andExpect(jsonPath("$.active_row.term").value("HK1"))
                .andExpect(jsonPath("$.active_row.school_year").value("2025-2026"));

        verify(jdbcTemplate, atLeastOnce()).update(contains("INSERT INTO dbo.kpi_t107_manual_summary"), any(PreparedStatementSetter.class));
        verify(kpiExtendService).invalidateKpisWithAssignmentsCache();
    }

    @Test
    void uploadExcelParsesValidFileAndEnforcesValidation() throws Exception {
        byte[] templateBytes = mockMvc.perform(get("/kpi/t107/template"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsByteArray();

        // 1) Valid upload
        byte[] validBytes;
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(templateBytes));
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet sheet = wb.getSheet("T1.07 - Hai long SV");
            Row row = sheet.getRow(4);
            row.getCell(0).setCellValue("HK2");
            row.getCell(1).setCellValue("2025-2026");
            if (row.getCell(2) == null) row.createCell(2);
            row.getCell(2).setCellValue(4.25);
            wb.write(out);
            validBytes = out.toByteArray();
        }

        when(jdbcTemplate.queryForList(contains("SELECT id, period_code FROM dbo.kpi_t107_manual_summary")))
                .thenReturn(Collections.emptyList());
        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_t107_manual_summary ORDER BY")))
                .thenReturn(List.of(sampleRow("TERM_2025-2026_HK2", "HK2", "2025-2026", 4.25, "EXCEL_UPLOAD", "mau_t107.xlsx")));

        MockMultipartFile validFile = new MockMultipartFile(
                "file", "mau_t107.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                validBytes
        );

        mockMvc.perform(multipart("/kpi/t107/upload")
                        .file(validFile)
                        .param("period", "TERM_2025-2026_HK2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"))
                .andExpect(jsonPath("$.active_period").value("TERM_2025-2026_HK2"))
                .andExpect(jsonPath("$.active_value").value(4.25));

        // 2) Mismatched period rejected (file has HK2 while card expects HK1)
        mockMvc.perform(multipart("/kpi/t107/upload")
                        .file(validFile)
                        .param("period", "TERM_2025-2026_HK1"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("ERROR"))
                .andExpect(jsonPath("$.message", containsString("không khớp")));

        // 3) Out-of-range score in Excel rejected
        byte[] badScoreBytes;
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(templateBytes));
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet sheet = wb.getSheet("T1.07 - Hai long SV");
            Row row = sheet.getRow(4);
            row.getCell(0).setCellValue("HK1");
            row.getCell(1).setCellValue("2025-2026");
            if (row.getCell(2) == null) row.createCell(2);
            row.getCell(2).setCellValue(6.0);
            wb.write(out);
            badScoreBytes = out.toByteArray();
        }
        MockMultipartFile badScoreFile = new MockMultipartFile(
                "file", "mau_t107_bad.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                badScoreBytes
        );
        mockMvc.perform(multipart("/kpi/t107/upload")
                        .file(badScoreFile)
                        .param("period", "TERM_2025-2026_HK1"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("ERROR"))
                .andExpect(jsonPath("$.message", containsString("1.00")));
    }

    @Test
    void getDataAndDeleteDataWorkForExactPeriodAndUnlockAutoSync() throws Exception {
        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_t107_manual_summary ORDER BY")))
                .thenReturn(List.of(sampleRow("TERM_2025-2026_HK1", "HK1", "2025-2026", 4.10, "MANUAL_DIRECT", "")));

        mockMvc.perform(get("/kpi/t107/data")
                        .param("period", "TERM_2025-2026_HK1")
                        .param("exact_period", "true"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"))
                .andExpect(jsonPath("$.active_value").value(4.1));

        Map<String, Object> existing = new LinkedHashMap<>();
        existing.put("id", 1L);
        existing.put("period_code", "TERM_2025-2026_HK1");
        when(jdbcTemplate.queryForList(contains("SELECT id, period_code FROM dbo.kpi_t107_manual_summary")))
                .thenReturn(List.of(existing));
        when(jdbcTemplate.update(eq("DELETE FROM dbo.kpi_t107_manual_summary WHERE id = ?"), eq(1L)))
                .thenReturn(1);

        Map<String, Object> kpiRow = new LinkedHashMap<>();
        kpiRow.put("kpi_id", 47);
        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_definitions WHERE kpi_code = 'T1.07'")))
                .thenReturn(List.of(kpiRow));
        when(jdbcTemplate.queryForObject(
                contains("FROM dbo.period_instances WHERE period_code = ?"),
                eq(Integer.class),
                eq("TERM_2025-2026_HK1"),
                eq("%2025-2026%"),
                eq("%HK1%")
        )).thenReturn(99);
        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_t107_manual_summary ORDER BY")))
                .thenReturn(Collections.emptyList());

        mockMvc.perform(delete("/kpi/t107/data")
                        .param("period", "TERM_2025-2026_HK1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"))
                .andExpect(jsonPath("$.deleted_count").value(1));

        verify(jdbcTemplate).update(
                contains("SET is_auto_locked = 0"),
                eq(47),
                eq(99)
        );
        verify(kpiExtendService).invalidateKpisWithAssignmentsCache();
    }

    @Test
    void recalculateAndBreakdownDelegateToCalculationService() throws Exception {
        org.json.JSONObject syncRes = new org.json.JSONObject()
                .put("status", "SUCCESS")
                .put("kpi_code", "T1.07")
                .put("period_code", "TERM_2026-2027_HK1")
                .put("actual_value", 4.12);
        when(calculationService.calculateAndSaveT107(null, true)).thenReturn(syncRes);

        mockMvc.perform(post("/kpi/calculate/t107"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"))
                .andExpect(jsonPath("$.kpi_code").value("T1.07"))
                .andExpect(jsonPath("$.actual_value").value(4.12));

        when(calculationService.calculateAndSaveT107(null, true, "TERM_2026-2027_HK1", null, true)).thenReturn(syncRes);
        mockMvc.perform(post("/kpi/t107/recalculate")
                        .param("periodCode", "HK1 2026-2027")
                        .param("overwriteLocked", "true"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"));

        org.json.JSONObject breakdownRes = new org.json.JSONObject()
                .put("status", "SUCCESS")
                .put("kpi_code", "T1.07")
                .put("data", new org.json.JSONArray());
        when(calculationService.getBreakdown("TERM_2026-2027_HK1")).thenReturn(breakdownRes);
        mockMvc.perform(get("/kpi/t107/breakdown").param("periodCode", "TERM_2026-2027_HK1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"))
                .andExpect(jsonPath("$.kpi_code").value("T1.07"));
    }
}
