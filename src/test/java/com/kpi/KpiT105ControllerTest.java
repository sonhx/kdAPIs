package com.kpi;

import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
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
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@ExtendWith(MockitoExtension.class)
class KpiT105ControllerTest {

    @Mock
    private JdbcTemplate jdbcTemplate;

    @Mock
    private kpiExtend kpiExtendService;

    @InjectMocks
    private KpiT105Controller t105Controller;

    private MockMvc mockMvc;

    @BeforeEach
    void setup() {
        mockMvc = MockMvcBuilders.standaloneSetup(t105Controller).build();
    }

    private byte[] buildT105Excel(Object[][] rows) throws Exception {
        try (XSSFWorkbook wb = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet sheet = wb.createSheet("T1.05 - Thoi hoc bao luu");
            Row hdr = sheet.createRow(3);
            hdr.createCell(0).setCellValue("STT");
            hdr.createCell(1).setCellValue("Năm học (*)");
            hdr.createCell(2).setCellValue("Số SV thôi học, bảo lưu (*)");
            hdr.createCell(3).setCellValue("Tổng SV đầu năm (*)");
            hdr.createCell(4).setCellValue("Tỷ lệ T1.05 (%)");

            for (int i = 0; i < rows.length; i++) {
                Row r = sheet.createRow(4 + i);
                r.createCell(0).setCellValue(i + 1);
                r.createCell(1).setCellValue(String.valueOf(rows[i][0]));
                if (rows[i][1] != null) {
                    r.createCell(2).setCellValue(((Number) rows[i][1]).intValue());
                }
                if (rows[i][2] != null) {
                    r.createCell(3).setCellValue(((Number) rows[i][2]).intValue());
                }
            }
            wb.write(out);
            return out.toByteArray();
        }
    }

    @Test
    void t105TemplateContainsSingleSchoolYearRowMatchingCardPeriod() throws Exception {
        MvcResult res = mockMvc.perform(get("/kpi/t105/template")
                        .param("period", "SCHOOLYEAR_2024-2025"))
                .andExpect(status().isOk())
                .andReturn();

        byte[] bytes = res.getResponse().getContentAsByteArray();
        assertTrue(bytes.length > 0);
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(bytes))) {
            assertEquals(2, wb.getNumberOfSheets());
            Sheet sheet = wb.getSheetAt(0);
            assertTrue(wb.getSheetName(0).contains("T1.05"));
            Row headerRow = sheet.getRow(3);
            assertNotNull(headerRow);
            assertEquals(3, headerRow.getLastCellNum());
            assertTrue(headerRow.getCell(0).getStringCellValue().contains("Năm học"));
            assertTrue(headerRow.getCell(1).getStringCellValue().contains("thôi học"));
            assertTrue(headerRow.getCell(2).getStringCellValue().contains("Tổng SV"));
            assertNull(headerRow.getCell(3));

            Row dataRow = sheet.getRow(4); // Excel row 5
            assertNotNull(dataRow);
            assertEquals("2024-2025", dataRow.getCell(0).getStringCellValue());
            assertNull(dataRow.getCell(3));

            // No extra school-year row at Excel row 6 (index 5)
            Row row6 = sheet.getRow(5);
            assertTrue(row6 == null || row6.getCell(0) == null || row6.getCell(0).toString().trim().isEmpty());
        }

        // Guard against Apache POI inlineStr corruption (<c t="s"><v>...</v><is>...</is></c>)
        String sheet1Xml = null;
        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(bytes))) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                if ("xl/worksheets/sheet1.xml".equals(entry.getName())) {
                    sheet1Xml = new String(zis.readAllBytes(), StandardCharsets.UTF_8);
                    break;
                }
            }
        }
        assertNotNull(sheet1Xml, "xl/worksheets/sheet1.xml must exist in T1.05 template");
        Matcher cellMatcher = Pattern.compile("<c\\b([^>]*)>([\\s\\S]*?)</c>").matcher(sheet1Xml);
        while (cellMatcher.find()) {
            String cellBody = cellMatcher.group(2);
            boolean hasV = Pattern.compile("<v\\b[^>]*>").matcher(cellBody).find();
            boolean hasIs = Pattern.compile("<is\\b[^>]*>").matcher(cellBody).find();
            assertFalse(hasV && hasIs, "Corrupt OOXML cell contains both <v> and <is>: " + cellMatcher.group(0));
        }
    }

    @Test
    void t105UploadParsesSingleMatchingSchoolYearAndReturnsDropoutRate() throws Exception {
        byte[] templateBytes = mockMvc.perform(get("/kpi/t105/template")
                        .param("period", "SCHOOLYEAR_2025-2026"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsByteArray();

        byte[] filledBytes;
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(templateBytes));
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet sheet = wb.getSheetAt(0);
            Row row = sheet.getRow(4); // Excel row 5 (single row stamped with 2025-2026)
            assertEquals("2025-2026", row.getCell(0).getStringCellValue());
            if (row.getCell(1) == null) row.createCell(1);
            if (row.getCell(2) == null) row.createCell(2);
            row.getCell(1).setCellValue(450);   // dropout / suspended
            row.getCell(2).setCellValue(15000); // initial -> 3.00%
            wb.write(out);
            filledBytes = out.toByteArray();
        }

        Map<String, Object> dbRow = new LinkedHashMap<>();
        dbRow.put("id", 1L);
        dbRow.put("period_code", "SCHOOLYEAR_2025-2026");
        dbRow.put("school_year", "2025-2026");
        dbRow.put("row_order", 1);
        dbRow.put("initial_students", 15000);
        dbRow.put("dropout_suspended_students", 450);
        dbRow.put("dropout_rate", 3.00);
        dbRow.put("source_mode", "EXCEL_UPLOAD");
        dbRow.put("validation_status", "OK");
        dbRow.put("notes", "");
        dbRow.put("file_name", "mau_t105_sv_thoi_hoc_bao_luu.xlsx");
        dbRow.put("batch_id", "batch-t105");
        dbRow.put("uploaded_at", "2026-12-16T17:50:00");

        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_t105_dropout_data WHERE period_code = ?"), eq("SCHOOLYEAR_2025-2026")))
                .thenReturn(Collections.emptyList());
        when(jdbcTemplate.queryForList(contains("WHERE period_code = ? OR school_year = ?"), eq("SCHOOLYEAR_2025-2026"), eq("2025-2026")))
                .thenReturn(List.of(dbRow));

        MockMultipartFile file = new MockMultipartFile(
                "file",
                "mau_t105_sv_thoi_hoc_bao_luu.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                filledBytes
        );

        mockMvc.perform(multipart("/kpi/t105/upload")
                        .file(file)
                        .param("period", "SCHOOLYEAR_2025-2026"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"))
                .andExpect(jsonPath("$.kpi_code").value("T1.05"))
                .andExpect(jsonPath("$.active_rate").value(3.0))
                .andExpect(jsonPath("$.rows.length()").value(1));

        verify(kpiExtendService, atLeastOnce()).invalidateKpisWithAssignmentsCache();
    }

    @Test
    void t105UploadRejectsMismatchedSchoolYearAndWritesNothing() throws Exception {
        byte[] bytes = buildT105Excel(new Object[][]{{"2024-2025", 450, 15000}});
        MockMultipartFile file = new MockMultipartFile(
                "file",
                "t105_wrong_year.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                bytes
        );

        mockMvc.perform(multipart("/kpi/t105/upload")
                        .file(file)
                        .param("period", "SCHOOLYEAR_2025-2026"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("ERROR"))
                .andExpect(jsonPath("$.message", containsString("2024-2025")))
                .andExpect(jsonPath("$.message", containsString("2025-2026")));

        verify(jdbcTemplate, never()).update(anyString(), any(Object[].class));
        verify(jdbcTemplate, never()).update(anyString(), any(PreparedStatementSetter.class));
    }

    @Test
    void t105UploadRejectsMultipleSchoolYearsEvenWhenExtraRowsAreBlank() throws Exception {
        byte[] filledMulti = buildT105Excel(new Object[][]{
                {"2024-2025", 400, 14000},
                {"2025-2026", 450, 15000}
        });
        mockMvc.perform(multipart("/kpi/t105/upload")
                        .file(new MockMultipartFile("file", "t105_multi.xlsx",
                                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", filledMulti))
                        .param("period", "SCHOOLYEAR_2025-2026"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("ERROR"))
                .andExpect(jsonPath("$.message", containsString("nhiều kỳ")));

        byte[] blankExtra = buildT105Excel(new Object[][]{
                {"2025-2026", 450, 15000},
                {"2026-2027", null, null}
        });
        mockMvc.perform(multipart("/kpi/t105/upload")
                        .file(new MockMultipartFile("file", "t105_legacy_extra_blank.xlsx",
                                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", blankExtra))
                        .param("period", "SCHOOLYEAR_2025-2026"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("ERROR"))
                .andExpect(jsonPath("$.message", containsString("nhiều kỳ")));

        verify(jdbcTemplate, never()).update(anyString(), any(Object[].class));
        verify(jdbcTemplate, never()).update(anyString(), any(PreparedStatementSetter.class));
    }

    @Test
    void t105UploadRejectsNonSchoolYearCycleFormats() throws Exception {
        byte[] termCycle = buildT105Excel(new Object[][]{{"HK1 2025-2026", 450, 15000}});
        mockMvc.perform(multipart("/kpi/t105/upload")
                        .file(new MockMultipartFile("file", "t105_term.xlsx",
                                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", termCycle))
                        .param("period", "SCHOOLYEAR_2025-2026"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("ERROR"))
                .andExpect(jsonPath("$.message", containsString("HK1 2025-2026")));

        byte[] singleYear = buildT105Excel(new Object[][]{{"2025", 450, 15000}});
        mockMvc.perform(multipart("/kpi/t105/upload")
                        .file(new MockMultipartFile("file", "t105_year.xlsx",
                                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", singleYear))
                        .param("period", "SCHOOLYEAR_2025-2026"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("ERROR"))
                .andExpect(jsonPath("$.message", containsString("Năm 2025")));

        verify(jdbcTemplate, never()).update(anyString(), any(Object[].class));
        verify(jdbcTemplate, never()).update(anyString(), any(PreparedStatementSetter.class));
    }

    @Test
    void t105GetDataReturnsOnlyRequestedSchoolYearWithoutFallingBack() throws Exception {
        Map<String, Object> otherYearRow = new LinkedHashMap<>();
        otherYearRow.put("id", 99L);
        otherYearRow.put("period_code", "SCHOOLYEAR_2025-2026");
        otherYearRow.put("school_year", "2025-2026");
        otherYearRow.put("row_order", 1);
        otherYearRow.put("initial_students", 15000);
        otherYearRow.put("dropout_suspended_students", 450);
        otherYearRow.put("dropout_rate", 3.00);
        otherYearRow.put("source_mode", "EXCEL_UPLOAD");
        otherYearRow.put("validation_status", "OK");
        otherYearRow.put("notes", "");
        otherYearRow.put("file_name", "old.xlsx");
        otherYearRow.put("batch_id", "batch-old");
        otherYearRow.put("uploaded_at", "2026-12-16T17:50:00");

        when(jdbcTemplate.queryForList(contains("WHERE period_code = ? OR school_year = ?"), eq("SCHOOLYEAR_2026-2027"), eq("2026-2027")))
                .thenReturn(List.of(otherYearRow));

        mockMvc.perform(get("/kpi/t105/data")
                        .param("period", "SCHOOLYEAR_2026-2027"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"))
                .andExpect(jsonPath("$.active_period_code").value("SCHOOLYEAR_2026-2027"))
                .andExpect(jsonPath("$.active_school_year").value("2026-2027"))
                .andExpect(jsonPath("$.rows.length()").value(0))
                .andExpect(jsonPath("$.active_row").doesNotExist())
                .andExpect(jsonPath("$.active_rate").doesNotExist())
                .andExpect(jsonPath("$.file_name").doesNotExist());
    }

    @Test
    void t105SaveManualRejectsInvalidInputAndMismatchedSchoolYear() throws Exception {
        mockMvc.perform(post("/kpi/t105/save")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"period\":\"SCHOOLYEAR_2025-2026\",\"dropout_suspended_students\":500,\"initial_students\":0}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("ERROR"));

        mockMvc.perform(post("/kpi/t105/save")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"period\":\"SCHOOLYEAR_2025-2026\",\"school_year\":\"2024-2025\",\"dropout_suspended_students\":300,\"initial_students\":15000}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("ERROR"))
                .andExpect(jsonPath("$.message", containsString("2024-2025")))
                .andExpect(jsonPath("$.message", containsString("2025-2026")));

        verify(jdbcTemplate, never()).update(anyString(), any(Object[].class));
        verify(jdbcTemplate, never()).update(anyString(), any(PreparedStatementSetter.class));
    }
}
