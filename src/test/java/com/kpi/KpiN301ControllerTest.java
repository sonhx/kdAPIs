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
import org.springframework.jdbc.core.BatchPreparedStatementSetter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@ExtendWith(MockitoExtension.class)
class KpiN301ControllerTest {

    @Mock
    private JdbcTemplate jdbcTemplate;

    @Mock
    private kpiExtend kpiExtendService;

    @InjectMocks
    private KpiN301Controller controller;

    private MockMvc mockMvc;

    @BeforeEach
    void setup() {
        mockMvc = MockMvcBuilders.standaloneSetup(controller).build();
    }

    @Test
    void templateContainsDetailSummaryAndHuongDanTabs() throws Exception {
        MvcResult res = mockMvc.perform(get("/kpi/n301/template"))
                .andExpect(status().isOk())
                .andReturn();

        byte[] bytes = res.getResponse().getContentAsByteArray();
        assertTrue(bytes.length > 0);
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(bytes))) {
            assertEquals(3, wb.getNumberOfSheets());
            assertEquals("Danh sach de tai", wb.getSheetName(0));
            assertEquals("Tong hop", wb.getSheetName(1));
            assertEquals("Huong dan", wb.getSheetName(2));
        }
    }

    @Test
    void uploadParsesProjectsDeduplicatesCodeAndReturnsSuccess() throws Exception {
        byte[] templateBytes = mockMvc.perform(get("/kpi/n301/template"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsByteArray();

        byte[] filledBytes;
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(templateBytes));
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet detailSheet = wb.getSheet("Danh sach de tai");

            // Row 1: Cấp Bộ
            Row r1 = detailSheet.getRow(4);
            r1.getCell(1).setCellValue("2026");
            r1.getCell(2).setCellValue("DT-BO-2026-01");
            r1.getCell(3).setCellValue("Nghiên cứu kiến trúc bảo mật mạng 6G ứng dụng AI");
            r1.getCell(4).setCellValue("Cấp Bộ");
            r1.getCell(5).setCellValue("PGS.TS. Nguyễn Văn A");
            r1.getCell(6).setCellValue("Khoa An toàn thông tin");
            r1.getCell(7).setCellValue("123/QĐ-BTTTT");
            r1.getCell(8).setCellValue("15/02/2026");
            r1.getCell(9).setCellValue("03/2026 - 12/2026");

            // Row 2: Cấp Học viện
            Row r2 = detailSheet.getRow(5);
            r2.getCell(1).setCellValue("2026");
            r2.getCell(2).setCellValue("DT-HV-2026-02");
            r2.getCell(3).setCellValue("Xây dựng hệ thống đánh giá chuẩn đầu ra tự động");
            r2.getCell(4).setCellValue("Cấp Học viện");
            r2.getCell(5).setCellValue("TS. Trần Thị B");
            r2.getCell(6).setCellValue("Khoa Công nghệ thông tin 1");
            r2.getCell(7).setCellValue("456/QĐ-HV");
            r2.getCell(8).setCellValue("20/03/2026");
            r2.getCell(9).setCellValue("04/2026 - 12/2026");

            // Row 3: Duplicate project code of Row 1 (should be deduplicated)
            Row r3 = detailSheet.getRow(6);
            r3.getCell(1).setCellValue("2026");
            r3.getCell(2).setCellValue("DT-BO-2026-01");
            r3.getCell(3).setCellValue("Nghiên cứu kiến trúc bảo mật mạng 6G ứng dụng AI (trùng)");
            r3.getCell(4).setCellValue("Cấp Bộ");
            r3.getCell(5).setCellValue("PGS.TS. Nguyễn Văn A");

            wb.write(out);
            filledBytes = out.toByteArray();
        }

        Map<String, Object> summaryRow = new LinkedHashMap<>();
        summaryRow.put("id", 1L);
        summaryRow.put("period_code", "ANNUAL_2026");
        summaryRow.put("report_period_label", "2026");
        summaryRow.put("row_order", 1);
        summaryRow.put("total_approved", 2);
        summaryRow.put("ministry_level_count", 1);
        summaryRow.put("academy_level_count", 1);
        summaryRow.put("source_mode", "EXCEL_UPLOAD");
        summaryRow.put("validation_status", "OK");
        summaryRow.put("notes", "");
        summaryRow.put("file_name", "de_tai_2026.xlsx");
        summaryRow.put("batch_id", "batch-1");
        summaryRow.put("uploaded_at", "2026-12-01T16:30:00");

        Map<String, Object> detailRow1 = new LinkedHashMap<>();
        detailRow1.put("id", 10L);
        detailRow1.put("period_code", "ANNUAL_2026");
        detailRow1.put("report_period_label", "2026");
        detailRow1.put("row_order", 1);
        detailRow1.put("project_code", "DT-BO-2026-01");
        detailRow1.put("project_title", "Nghiên cứu kiến trúc bảo mật mạng 6G ứng dụng AI");
        detailRow1.put("project_level", "Cấp Bộ");
        detailRow1.put("principal_investigator", "PGS.TS. Nguyễn Văn A");

        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_n301_approved_project_summary")))
                .thenReturn(List.of(summaryRow));
        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_n301_approved_project_details"), eq("ANNUAL_2026")))
                .thenReturn(List.of(detailRow1));
        when(jdbcTemplate.batchUpdate(contains("INSERT INTO dbo.kpi_n301_approved_project_details"), any(BatchPreparedStatementSetter.class)))
                .thenReturn(new int[]{1, 1});

        MockMultipartFile multipart = new MockMultipartFile(
                "file",
                "de_tai_2026.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                filledBytes
        );

        mockMvc.perform(multipart("/kpi/n301/upload")
                        .file(multipart)
                        .param("period", "ANNUAL_2026"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"))
                .andExpect(jsonPath("$.parsed_period_count").value(1))
                .andExpect(jsonPath("$.parsed_detail_count").value(2))
                .andExpect(jsonPath("$.active_value").value(2));
    }

    @Test
    void saveDirectManualCountSucceeds() throws Exception {
        Map<String, Object> summaryRow = new LinkedHashMap<>();
        summaryRow.put("id", 2L);
        summaryRow.put("period_code", "ANNUAL_2026");
        summaryRow.put("report_period_label", "2026");
        summaryRow.put("row_order", 1);
        summaryRow.put("total_approved", 15);
        summaryRow.put("ministry_level_count", 4);
        summaryRow.put("academy_level_count", 11);
        summaryRow.put("source_mode", "MANUAL_DIRECT");
        summaryRow.put("validation_status", "OK");
        summaryRow.put("notes", "Báo cáo tổng hợp năm 2026");
        summaryRow.put("file_name", "Nhập trực tiếp");
        summaryRow.put("batch_id", "batch-2");
        summaryRow.put("uploaded_at", "2026-12-01T16:35:00");

        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_n301_approved_project_summary")))
                .thenReturn(List.of(summaryRow));
        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_n301_approved_project_details"), eq("ANNUAL_2026")))
                .thenReturn(Collections.emptyList());

        String payload = """
            {
              "period": "ANNUAL_2026",
              "total_approved": 15,
              "ministry_level_count": 4,
              "academy_level_count": 11,
              "notes": "Báo cáo tổng hợp năm 2026"
            }
            """;

        mockMvc.perform(post("/kpi/n301/save")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"))
                .andExpect(jsonPath("$.active_value").value(15))
                .andExpect(jsonPath("$.active_row.source_mode").value("MANUAL_DIRECT"));
    }

    @Test
    void saveDirectManualCountRejectsNegativeNumber() throws Exception {
        String payload = """
            {
              "period": "ANNUAL_2026",
              "total_approved": -3
            }
            """;

        mockMvc.perform(post("/kpi/n301/save")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("ERROR"));
    }
}
