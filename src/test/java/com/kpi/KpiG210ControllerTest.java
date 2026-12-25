package com.kpi;

import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.usermodel.WorkbookFactory;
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
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@ExtendWith(MockitoExtension.class)
class KpiG210ControllerTest {

    @Mock
    private JdbcTemplate jdbcTemplate;

    @Mock
    private kpiExtend kpiExtendService;

    @InjectMocks
    private KpiG210Controller g210Controller;

    private MockMvc mockMvc;

    @BeforeEach
    void setup() {
        mockMvc = MockMvcBuilders.standaloneSetup(g210Controller).build();
    }

    private Map<String, Object> sampleRow(String periodCode, String sy, Double lec, Double stu,
                                          Double ratio, Double svPerGv, String sourceMode, String fileName) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", 1L);
        row.put("period_code", periodCode);
        row.put("school_year", sy);
        row.put("row_order", 1);
        row.put("fte_lecturers", lec);
        row.put("fte_students", stu);
        row.put("fte_ratio", ratio);
        row.put("students_per_lecturer", svPerGv);
        row.put("source_mode", sourceMode);
        row.put("validation_status", "OK");
        row.put("notes", "");
        row.put("file_name", fileName);
        row.put("batch_id", "batch-g210");
        row.put("uploaded_at", "2026-12-23T11:35:00");
        return row;
    }

    @Test
    void g210TemplateContainsExpectedSheetsAndHeaders() throws Exception {
        MvcResult res = mockMvc.perform(get("/kpi/g210/template"))
                .andExpect(status().isOk())
                .andReturn();

        byte[] bytes = res.getResponse().getContentAsByteArray();
        assertTrue(bytes.length > 0);
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(bytes))) {
            assertEquals(2, wb.getNumberOfSheets());
            assertEquals("G2.10 - Ty le GV co huu SV", wb.getSheetName(0));
            assertEquals("Huongdan", wb.getSheetName(1));

            Sheet sheet = wb.getSheetAt(0);
            Row hdr = sheet.getRow(3);
            assertNotNull(hdr);
            assertEquals(4, hdr.getLastCellNum());
            assertTrue(hdr.getCell(1).getStringCellValue().contains("Năm học"));
            assertTrue(hdr.getCell(2).getStringCellValue().contains("FTE GV"));
            assertTrue(hdr.getCell(3).getStringCellValue().contains("FTE SV"));
            assertNull(hdr.getCell(4));
        }
    }

    @Test
    void g210SaveManualValidatesAndPersistsRatio() throws Exception {
        // Invalid zero denominator
        mockMvc.perform(post("/kpi/g210/save")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"period\":\"SCHOOLYEAR_2025-2026\",\"school_year\":\"2025-2026\",\"fte_lecturers\":618,\"fte_students\":0}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("ERROR"));

        // Invalid non-consecutive school year
        mockMvc.perform(post("/kpi/g210/save")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"period\":\"SCHOOLYEAR_2025-2026\",\"school_year\":\"2025-2028\",\"fte_lecturers\":618,\"fte_students\":18500}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("ERROR"));

        // Policy 1A cycle mismatch
        mockMvc.perform(post("/kpi/g210/save")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"period\":\"SCHOOLYEAR_2025-2026\",\"school_year\":\"2024-2025\",\"fte_lecturers\":618,\"fte_students\":18500}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("ERROR"))
                .andExpect(jsonPath("$.message", containsString("không khớp")));

        // Valid save
        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_g210_fte_ratio_summary WHERE period_code = ?"), anyString()))
                .thenReturn(Collections.emptyList());
        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_g210_fte_ratio_summary ORDER BY")))
                .thenReturn(List.of(sampleRow("SCHOOLYEAR_2025-2026", "2025-2026", 620.0, 18600.0, 0.0333, 30.0, "MANUAL_DIRECT", "")));

        mockMvc.perform(post("/kpi/g210/save")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"period\":\"SCHOOLYEAR_2025-2026\",\"school_year\":\"2025-2026\",\"fte_lecturers\":620,\"fte_students\":18600}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"))
                .andExpect(jsonPath("$.kpi_code").value("G2.10"))
                .andExpect(jsonPath("$.active_rate").value(0.0333))
                .andExpect(jsonPath("$.active_value").value(0.0333))
                .andExpect(jsonPath("$.active_row.students_per_lecturer").value(30.0));

        verify(jdbcTemplate, atLeastOnce()).update(contains("INSERT INTO dbo.kpi_g210_fte_ratio_summary"), any(PreparedStatementSetter.class));
        verify(kpiExtendService, atLeastOnce()).invalidateKpisWithAssignmentsCache();
    }

    @Test
    void g210UploadParsesExcelAndEnforcesPolicy1A() throws Exception {
        byte[] templateBytes = mockMvc.perform(get("/kpi/g210/template"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsByteArray();

        byte[] filledBytes;
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(templateBytes));
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet sheet = wb.getSheetAt(0);
            Row row = sheet.getRow(4);
            row.getCell(1).setCellValue("2025-2026");
            if (row.getCell(2) == null) row.createCell(2);
            if (row.getCell(3) == null) row.createCell(3);
            row.getCell(2).setCellValue(618);
            row.getCell(3).setCellValue(18500);
            wb.write(out);
            filledBytes = out.toByteArray();
        }

        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_g210_fte_ratio_summary WHERE period_code = ?"), anyString()))
                .thenReturn(Collections.emptyList());
        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_g210_fte_ratio_summary ORDER BY")))
                .thenReturn(List.of(sampleRow("SCHOOLYEAR_2025-2026", "2025-2026", 618.0, 18500.0, 0.0334, 29.94, "EXCEL_UPLOAD", "mau_g210_gv_co_huu_sv_fte.xlsx")));

        MockMultipartFile validFile = new MockMultipartFile(
                "file",
                "mau_g210_gv_co_huu_sv_fte.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                filledBytes
        );

        // Valid upload
        mockMvc.perform(multipart("/kpi/g210/upload")
                        .file(validFile)
                        .param("period", "SCHOOLYEAR_2025-2026"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"))
                .andExpect(jsonPath("$.uploaded_count").value(1))
                .andExpect(jsonPath("$.active_period_code").value("SCHOOLYEAR_2025-2026"))
                .andExpect(jsonPath("$.active_rate").value(0.0334));

        // Mismatched period rejected (Policy 1A)
        mockMvc.perform(multipart("/kpi/g210/upload")
                        .file(validFile)
                        .param("period", "SCHOOLYEAR_2026-2027"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("ERROR"))
                .andExpect(jsonPath("$.message", containsString("không khớp")));
    }

    @Test
    void g210GetDataExactPeriodAndDeleteWork() throws Exception {
        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_g210_fte_ratio_summary ORDER BY")))
                .thenReturn(List.of(sampleRow("SCHOOLYEAR_2025-2026", "2025-2026", 618.0, 18500.0, 0.0334, 29.94, "MANUAL_DIRECT", "")));

        // Query unsubmitted period with exact_period=true -> active_row should be null
        mockMvc.perform(get("/kpi/g210/data")
                        .param("period", "SCHOOLYEAR_2026-2027")
                        .param("exact_period", "true"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"))
                .andExpect(jsonPath("$.active_row", nullValue()))
                .andExpect(jsonPath("$.active_rate", nullValue()))
                .andExpect(jsonPath("$.rows.length()").value(1));

        // Delete active period
        when(jdbcTemplate.update(eq("DELETE FROM dbo.kpi_g210_fte_ratio_summary WHERE period_code = ?"), eq("SCHOOLYEAR_2025-2026")))
                .thenReturn(1);
        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_g210_fte_ratio_summary ORDER BY")))
                .thenReturn(Collections.emptyList());

        mockMvc.perform(delete("/kpi/g210/data")
                        .param("period", "SCHOOLYEAR_2025-2026"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"))
                .andExpect(jsonPath("$.deleted_count").value(1))
                .andExpect(jsonPath("$.active_row", nullValue()));
    }

    @Test
    void g210SaveDirectFinalValuePersistsWithoutComponents() throws Exception {
        // Invalid zero or negative final ratio
        mockMvc.perform(post("/kpi/g210/save")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"period\":\"SCHOOLYEAR_2025-2026\",\"school_year\":\"2025-2026\",\"fte_ratio\":0}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("ERROR"));

        mockMvc.perform(post("/kpi/g210/save")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"period\":\"SCHOOLYEAR_2025-2026\",\"school_year\":\"2025-2026\",\"fte_ratio\":-1}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("ERROR"));

        // Valid direct final value
        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_g210_fte_ratio_summary WHERE period_code = ?"), anyString()))
                .thenReturn(Collections.emptyList());
        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_g210_fte_ratio_summary ORDER BY")))
                .thenReturn(List.of(sampleRow("SCHOOLYEAR_2025-2026", "2025-2026", null, null, 0.0334, 29.94, "MANUAL_FINAL_VALUE", "")));

        mockMvc.perform(post("/kpi/g210/save")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"period\":\"SCHOOLYEAR_2025-2026\",\"school_year\":\"2025-2026\",\"fte_ratio\":0.0334}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"))
                .andExpect(jsonPath("$.active_rate").value(0.0334))
                .andExpect(jsonPath("$.active_row.fte_lecturers", nullValue()))
                .andExpect(jsonPath("$.active_row.fte_students", nullValue()))
                .andExpect(jsonPath("$.active_row.students_per_lecturer").value(29.94))
                .andExpect(jsonPath("$.active_row.source_mode").value("MANUAL_FINAL_VALUE"));

        verify(jdbcTemplate, atLeastOnce()).update(contains("INSERT INTO dbo.kpi_g210_fte_ratio_summary"), any(PreparedStatementSetter.class));
        verify(kpiExtendService, atLeastOnce()).invalidateKpisWithAssignmentsCache();
    }

    @Test
    void g210SaveDirectFinalValueSupportsAnnualPeriod() throws Exception {
        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_g210_fte_ratio_summary WHERE period_code = ?"), anyString()))
                .thenReturn(Collections.emptyList());
        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_g210_fte_ratio_summary ORDER BY")))
                .thenReturn(List.of(sampleRow("ANNUAL_2024", "2024", null, null, 0.04, 25.0, "MANUAL_FINAL_VALUE", "")));

        mockMvc.perform(post("/kpi/g210/save")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"period\":\"ANNUAL_2024\",\"school_year\":\"2024\",\"fte_ratio\":0.04}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"))
                .andExpect(jsonPath("$.active_period_code").value("ANNUAL_2024"))
                .andExpect(jsonPath("$.active_rate").value(0.04));
    }

    @Test
    void g210UploadAcceptsDirectFinalValueInRatioColumn() throws Exception {
        byte[] templateBytes = mockMvc.perform(get("/kpi/g210/template"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsByteArray();

        byte[] filledBytes;
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(templateBytes));
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet sheet = wb.getSheetAt(0);
            Row row = sheet.getRow(4);
            row.getCell(1).setCellValue("2025-2026");
            if (row.getCell(2) != null) row.getCell(2).setBlank();
            if (row.getCell(3) != null) row.getCell(3).setBlank();
            if (row.getCell(4) != null) row.removeCell(row.getCell(4));
            row.createCell(4).setCellValue(0.035);
            wb.write(out);
            filledBytes = out.toByteArray();
        }

        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_g210_fte_ratio_summary WHERE period_code = ?"), anyString()))
                .thenReturn(Collections.emptyList());
        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_g210_fte_ratio_summary ORDER BY")))
                .thenReturn(List.of(sampleRow("SCHOOLYEAR_2025-2026", "2025-2026", null, null, 0.035, 28.57, "EXCEL_UPLOAD", "mau_g210_gv_co_huu_sv_fte.xlsx")));

        MockMultipartFile file = new MockMultipartFile(
                "file",
                "mau_g210_gv_co_huu_sv_fte.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                filledBytes
        );

        mockMvc.perform(multipart("/kpi/g210/upload")
                        .file(file)
                        .param("period", "SCHOOLYEAR_2025-2026"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"))
                .andExpect(jsonPath("$.uploaded_count").value(1))
                .andExpect(jsonPath("$.active_rate").value(0.035))
                .andExpect(jsonPath("$.active_row.fte_lecturers", nullValue()))
                .andExpect(jsonPath("$.active_row.fte_students", nullValue()));
    }
}
