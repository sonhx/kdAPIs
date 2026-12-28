package com.kpi;

import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.PreparedStatementSetter;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.io.ByteArrayOutputStream;
import java.util.Collections;

import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class KpiT101V2ControllerTest {

    @Mock
    private JdbcTemplate jdbcTemplate;

    @Mock
    private kpiExtend kpiExtendService;

    @InjectMocks
    private KpiT101V2Controller controller;

    private MockMvc mockMvc;

    @BeforeEach
    void setup() {
        mockMvc = MockMvcBuilders.standaloneSetup(controller).build();
        when(jdbcTemplate.queryForList(anyString(), any(Object[].class)))
                .thenReturn(Collections.emptyList());
    }

    private byte[] buildV2Excel(Object[][] rows) throws Exception {
        try (XSSFWorkbook wb = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet ws = wb.createSheet("T1.01 - Nhap hoc");
            Row hdr = ws.createRow(3);
            hdr.createCell(0).setCellValue("Năm học");
            hdr.createCell(1).setCellValue("Số lượng sinh viên trúng tuyển");
            hdr.createCell(2).setCellValue("Số SV nhập học thực tế");
            for (int i = 0; i < rows.length; i++) {
                Row r = ws.createRow(4 + i);
                r.createCell(0).setCellValue(String.valueOf(rows[i][0]));
                r.createCell(1).setCellValue(((Number) rows[i][1]).doubleValue());
                r.createCell(2).setCellValue(((Number) rows[i][2]).doubleValue());
            }
            wb.write(out);
            return out.toByteArray();
        }
    }

    private byte[] buildLegacyQuotaExcel(int year, int quota, int enrolled) throws Exception {
        try (XSSFWorkbook wb = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet ws = wb.createSheet("T1.01 - Nhap hoc");
            Row hdr = ws.createRow(3);
            hdr.createCell(0).setCellValue("Năm");
            hdr.createCell(1).setCellValue("Chỉ tiêu tuyển sinh");
            hdr.createCell(2).setCellValue("Số lượng nhập học thực tế");
            Row r = ws.createRow(4);
            r.createCell(0).setCellValue(year);
            r.createCell(1).setCellValue(quota);
            r.createCell(2).setCellValue(enrolled);
            wb.write(out);
            return out.toByteArray();
        }
    }

    @Test
    void uploadValidV2ExcelSucceedsWithCanonicalSchoolYearPeriod() throws Exception {
        byte[] bytes = buildV2Excel(new Object[][]{{"2025-2026", 5000, 4500}});
        MockMultipartFile file = new MockMultipartFile(
                "file", "mau_t101_nhap_hoc_trung_tuyen.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                bytes
        );

        mockMvc.perform(multipart("/kpi/t101/v2/upload")
                        .file(file)
                        .param("year", "2025")
                        .param("period", "SCHOOLYEAR_2025-2026"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"))
                .andExpect(jsonPath("$.version").value("v2_admitted_manual"))
                .andExpect(jsonPath("$.period_code").value("SCHOOLYEAR_2025-2026"))
                .andExpect(jsonPath("$.school_year").value("2025-2026"))
                .andExpect(jsonPath("$.total_admitted").value(5000))
                .andExpect(jsonPath("$.total_enrolled").value(4500))
                .andExpect(jsonPath("$.enrollment_rate").value(90.0))
                .andExpect(jsonPath("$.institutional_rate").value(90.0));
    }

    @Test
    void uploadRejectsEnrolledGreaterThanAdmittedAndWritesNothing() throws Exception {
        byte[] bytes = buildV2Excel(new Object[][]{{"2025-2026", 5000, 5100}});
        MockMultipartFile file = new MockMultipartFile(
                "file", "t101_v2_over100.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                bytes
        );

        mockMvc.perform(multipart("/kpi/t101/v2/upload")
                        .file(file)
                        .param("year", "2025")
                        .param("period", "SCHOOLYEAR_2025-2026"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("ERROR"))
                .andExpect(jsonPath("$.message", containsString("không được lớn hơn")));

        verify(jdbcTemplate, never()).update(anyString(), any(Object[].class));
        verify(jdbcTemplate, never()).update(anyString(), any(PreparedStatementSetter.class));
    }

    @Test
    void uploadRejectsAdmittedZeroOrNegative() throws Exception {
        byte[] bytes = buildV2Excel(new Object[][]{{"2025-2026", 0, 0}});
        MockMultipartFile file = new MockMultipartFile(
                "file", "t101_v2_zero.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                bytes
        );

        mockMvc.perform(multipart("/kpi/t101/v2/upload")
                        .file(file)
                        .param("year", "2025")
                        .param("period", "SCHOOLYEAR_2025-2026"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("ERROR"))
                .andExpect(jsonPath("$.message", containsString("> 0")));
    }

    @Test
    void uploadRejectsMismatchedSchoolYearAndMultiSchoolYearUnderPolicy1A() throws Exception {
        byte[] mismatch = buildV2Excel(new Object[][]{{"2024-2025", 5000, 4500}});
        mockMvc.perform(multipart("/kpi/t101/v2/upload")
                        .file(new MockMultipartFile("file", "t101_2024_2025.xlsx",
                                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", mismatch))
                        .param("year", "2025")
                        .param("period", "SCHOOLYEAR_2025-2026"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("ERROR"))
                .andExpect(jsonPath("$.message", containsString("2024-2025")));

        byte[] multiYear = buildV2Excel(new Object[][]{
                {"2024-2025", 4500, 4000},
                {"2025-2026", 5000, 4500}
        });
        mockMvc.perform(multipart("/kpi/t101/v2/upload")
                        .file(new MockMultipartFile("file", "t101_multi.xlsx",
                                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", multiYear))
                        .param("year", "2025")
                        .param("period", "SCHOOLYEAR_2025-2026"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("ERROR"))
                .andExpect(jsonPath("$.message", containsString("nhiều kỳ")));
    }

    @Test
    void uploadRejectsLegacyV1QuotaTemplateWithClearMessage() throws Exception {
        byte[] legacy = buildLegacyQuotaExcel(2026, 5000, 4800);
        mockMvc.perform(multipart("/kpi/t101/v2/upload")
                        .file(new MockMultipartFile("file", "mau_t101_nhap_hoc_tuyen_sinh.xlsx",
                                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", legacy))
                        .param("year", "2025")
                        .param("period", "SCHOOLYEAR_2025-2026"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("ERROR"))
                .andExpect(jsonPath("$.message", containsString("phiên bản cũ")));
    }

    @Test
    void saveManualValidSucceedsAndRejectsEnrolledGreaterThanAdmitted() throws Exception {
        mockMvc.perform(post("/kpi/t101/v2/save")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"period\":\"SCHOOLYEAR_2025-2026\",\"admitted_count\":5000,\"enrolled_count\":4500}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"))
                .andExpect(jsonPath("$.period_code").value("SCHOOLYEAR_2025-2026"))
                .andExpect(jsonPath("$.school_year").value("2025-2026"))
                .andExpect(jsonPath("$.enrollment_rate").value(90.0));

        mockMvc.perform(post("/kpi/t101/v2/save")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"period\":\"SCHOOLYEAR_2025-2026\",\"admitted_count\":5000,\"enrolled_count\":5100}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("ERROR"))
                .andExpect(jsonPath("$.message", containsString("không được lớn hơn")));
    }

    @Test
    void downloadTemplateReturnsStampedLongV2Workbook() throws Exception {
        byte[] bytes = mockMvc.perform(get("/kpi/t101/v2/template"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsByteArray();

        KpiTemplateProfileHelper.TemplateMetadata meta = KpiTemplateProfileHelper.readMetadata(bytes);
        org.junit.jupiter.api.Assertions.assertNotNull(meta);
        org.junit.jupiter.api.Assertions.assertEquals("LONG", meta.profile);
        org.junit.jupiter.api.Assertions.assertTrue(meta.kpiCodes.contains("T1.01"));
    }
}
