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
class KpiT109ControllerTest {

    @Mock
    private JdbcTemplate jdbcTemplate;

    @Mock
    private kpiExtend kpiExtendService;

    @InjectMocks
    private KpiT109Controller t109Controller;

    private MockMvc mockMvc;

    @BeforeEach
    void setup() {
        mockMvc = MockMvcBuilders.standaloneSetup(t109Controller).build();
    }

    private Map<String, Object> sampleRow(String periodCode, String sy, int researchStudents, int totalStudents,
                                          double rate, String sourceMode, String fileName) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", 1L);
        row.put("period_code", periodCode);
        row.put("school_year", sy);
        row.put("row_order", 1);
        row.put("research_students", researchStudents);
        row.put("total_students", totalStudents);
        row.put("research_rate", rate);
        row.put("source_mode", sourceMode);
        row.put("validation_status", "OK");
        row.put("notes", "");
        row.put("file_name", fileName);
        row.put("batch_id", "batch-t109");
        row.put("uploaded_at", "2026-12-23T14:50:00");
        return row;
    }

    @Test
    void t109TemplateContainsSingleSchoolYearRow() throws Exception {
        MvcResult res = mockMvc.perform(get("/kpi/t109/template")
                        .param("period", "SCHOOLYEAR_2024-2025"))
                .andExpect(status().isOk())
                .andReturn();

        byte[] bytes = res.getResponse().getContentAsByteArray();
        assertTrue(bytes.length > 0);
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(bytes))) {
            assertEquals(2, wb.getNumberOfSheets());
            assertEquals("T1.09 - SV tham gia NCKH", wb.getSheetName(0));
            assertEquals("Huongdan", wb.getSheetName(1));

            Sheet sheet = wb.getSheetAt(0);
            Row hdr = sheet.getRow(3);
            assertNotNull(hdr);
            assertEquals("STT", hdr.getCell(0).getStringCellValue());
            assertEquals("Năm học", hdr.getCell(1).getStringCellValue());
            assertEquals("Số SV có đề tài hoặc công trình NCKH", hdr.getCell(2).getStringCellValue());
            assertEquals("Tổng số SV", hdr.getCell(3).getStringCellValue());
            assertNull(hdr.getCell(4));

            Row row = sheet.getRow(4);
            assertNotNull(row);
            assertEquals(1.0, row.getCell(0).getNumericCellValue());
            assertEquals("2024-2025", row.getCell(1).getStringCellValue());
            assertNull(row.getCell(4));
            assertNull(sheet.getRow(5));
        }

        // Without period param -> still only 1 data row
        byte[] defaultBytes = mockMvc.perform(get("/kpi/t109/template"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsByteArray();
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(defaultBytes))) {
            Sheet sheet = wb.getSheetAt(0);
            assertNotNull(sheet.getRow(4));
            assertTrue(sheet.getRow(4).getCell(1).getStringCellValue().matches("\\d{4}-\\d{4}"));
            assertNull(sheet.getRow(5));
        }
    }

    @Test
    void t109GetDataLoadsOnlyRequestedSchoolYear() throws Exception {
        when(jdbcTemplate.queryForList(
                contains("WHERE period_code = ? OR school_year = ?"),
                eq("SCHOOLYEAR_2025-2026"),
                eq("2025-2026")))
                .thenReturn(List.of(sampleRow("SCHOOLYEAR_2025-2026", "2025-2026", 1500, 18500, 8.11, "MANUAL_SUMMARY", "")));

        mockMvc.perform(get("/kpi/t109/data")
                        .param("period", "SCHOOLYEAR_2025-2026")
                        .param("exact_period", "true"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"))
                .andExpect(jsonPath("$.rows.length()").value(1))
                .andExpect(jsonPath("$.active_row.school_year").value("2025-2026"))
                .andExpect(jsonPath("$.active_rate").value(8.11));

        when(jdbcTemplate.queryForList(
                contains("WHERE period_code = ? OR school_year = ?"),
                eq("SCHOOLYEAR_2026-2027"),
                eq("2026-2027")))
                .thenReturn(Collections.emptyList());

        mockMvc.perform(get("/kpi/t109/data")
                        .param("period", "SCHOOLYEAR_2026-2027")
                        .param("exact_period", "true"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"))
                .andExpect(jsonPath("$.rows.length()").value(0))
                .andExpect(jsonPath("$.active_row", nullValue()))
                .andExpect(jsonPath("$.active_rate", nullValue()));
    }

    @Test
    void t109UploadEnforcesSingleSchoolYear() throws Exception {
        byte[] templateBytes = mockMvc.perform(get("/kpi/t109/template")
                        .param("period", "SCHOOLYEAR_2025-2026"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsByteArray();

        byte[] singleYearBytes;
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(templateBytes));
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet sheet = wb.getSheetAt(0);
            Row row = sheet.getRow(4);
            if (row.getCell(2) == null) row.createCell(2);
            if (row.getCell(3) == null) row.createCell(3);
            row.getCell(2).setCellValue(1500);
            row.getCell(3).setCellValue(18500);
            wb.write(out);
            singleYearBytes = out.toByteArray();
        }

        byte[] multiYearBytes;
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(singleYearBytes));
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet sheet = wb.getSheetAt(0);
            Row extra = sheet.createRow(5);
            extra.createCell(0).setCellValue(2);
            extra.createCell(1).setCellValue("2024-2025");
            extra.createCell(2).setCellValue(1200);
            extra.createCell(3).setCellValue(18000);
            wb.write(out);
            multiYearBytes = out.toByteArray();
        }

        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_t109_student_research_summary WHERE period_code = ?"), eq("SCHOOLYEAR_2025-2026")))
                .thenReturn(Collections.emptyList());
        when(jdbcTemplate.queryForList(
                contains("WHERE period_code = ? OR school_year = ?"),
                eq("SCHOOLYEAR_2025-2026"),
                eq("2025-2026")))
                .thenReturn(List.of(sampleRow("SCHOOLYEAR_2025-2026", "2025-2026", 1500, 18500, 8.11, "EXCEL_UPLOAD", "mau_t109_sv_tham_gia_nckh.xlsx")));

        MockMultipartFile validFile = new MockMultipartFile(
                "file",
                "mau_t109_sv_tham_gia_nckh.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                singleYearBytes
        );

        mockMvc.perform(multipart("/kpi/t109/upload")
                        .file(validFile)
                        .param("period", "SCHOOLYEAR_2025-2026"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"))
                .andExpect(jsonPath("$.uploaded_count").value(1))
                .andExpect(jsonPath("$.rows.length()").value(1))
                .andExpect(jsonPath("$.active_period_code").value("SCHOOLYEAR_2025-2026"))
                .andExpect(jsonPath("$.active_rate").value(8.11));

        // Mismatched school year rejected
        mockMvc.perform(multipart("/kpi/t109/upload")
                        .file(validFile)
                        .param("period", "SCHOOLYEAR_2026-2027"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("ERROR"))
                .andExpect(jsonPath("$.message", containsString("không khớp")));

        // Multi-year file rejected
        MockMultipartFile multiFile = new MockMultipartFile(
                "file",
                "mau_t109_multi.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                multiYearBytes
        );
        mockMvc.perform(multipart("/kpi/t109/upload")
                        .file(multiFile)
                        .param("period", "SCHOOLYEAR_2025-2026"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("ERROR"))
                .andExpect(jsonPath("$.message", containsString("nhiều kỳ")));
    }

    @Test
    void t109SaveManualPersistsAndReturnsSingleSchoolYear() throws Exception {
        // Invalid zero denominator
        mockMvc.perform(post("/kpi/t109/save")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"period\":\"SCHOOLYEAR_2025-2026\",\"research_students\":100,\"total_students\":0}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("ERROR"));

        // Invalid numerator > denominator
        mockMvc.perform(post("/kpi/t109/save")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"period\":\"SCHOOLYEAR_2025-2026\",\"research_students\":200,\"total_students\":100}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("ERROR"));

        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_t109_student_research_summary WHERE period_code = ?"), eq("SCHOOLYEAR_2025-2026")))
                .thenReturn(Collections.emptyList());
        when(jdbcTemplate.queryForList(
                contains("WHERE period_code = ? OR school_year = ?"),
                eq("SCHOOLYEAR_2025-2026"),
                eq("2025-2026")))
                .thenReturn(List.of(sampleRow("SCHOOLYEAR_2025-2026", "2025-2026", 1500, 18500, 8.11, "MANUAL_SUMMARY", "Nhập trực tiếp trên hệ thống")));

        mockMvc.perform(post("/kpi/t109/save")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"period\":\"SCHOOLYEAR_2025-2026\",\"research_students\":1500,\"total_students\":18500}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"))
                .andExpect(jsonPath("$.rows.length()").value(1))
                .andExpect(jsonPath("$.active_row.school_year").value("2025-2026"))
                .andExpect(jsonPath("$.active_rate").value(8.11));

        verify(jdbcTemplate, atLeastOnce()).update(contains("INSERT INTO dbo.kpi_t109_student_research_summary"), any(PreparedStatementSetter.class));
        verify(kpiExtendService, atLeastOnce()).invalidateKpisWithAssignmentsCache();
    }
}
