package com.kpi;

import com.tckt.TcktRawDataController;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.PreparedStatementSetter;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.io.ByteArrayOutputStream;

import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@ExtendWith(MockitoExtension.class)
class KpiSingleCyclePolicyTest {

    @Mock
    private JdbcTemplate jdbcTemplate;

    @Mock
    private kpiExtend kpiExtendService;

    @InjectMocks
    private KpiT101Controller t101Controller;

    @InjectMocks
    private KpiD805Controller d805Controller;

    @InjectMocks
    private KpiT108Controller t108Controller;

    @InjectMocks
    private TcktRawDataController tcktController;

    private MockMvc t101Mvc;
    private MockMvc d805Mvc;
    private MockMvc t108Mvc;
    private MockMvc tcktMvc;

    @BeforeEach
    void setup() {
        t101Mvc = MockMvcBuilders.standaloneSetup(t101Controller).build();
        d805Mvc = MockMvcBuilders.standaloneSetup(d805Controller).build();
        t108Mvc = MockMvcBuilders.standaloneSetup(t108Controller).build();
        tcktMvc = MockMvcBuilders.standaloneSetup(tcktController).build();
    }

    private byte[] buildT101SimpleExcel(Object[][] rows) throws Exception {
        try (XSSFWorkbook wb = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet ws = wb.createSheet("T1.01 - Nhap hoc");
            Row hdr = ws.createRow(3);
            hdr.createCell(0).setCellValue("Năm (*)");
            hdr.createCell(1).setCellValue("Chỉ tiêu tuyển sinh (*)");
            hdr.createCell(2).setCellValue("Số lượng nhập học thực tế (*)");
            hdr.createCell(3).setCellValue("Tỷ lệ (%)");
            for (int i = 0; i < rows.length; i++) {
                Row r = ws.createRow(4 + i);
                r.createCell(0).setCellValue(((Number) rows[i][0]).intValue());
                r.createCell(1).setCellValue(((Number) rows[i][1]).intValue());
                r.createCell(2).setCellValue(((Number) rows[i][2]).intValue());
            }
            wb.write(out);
            return out.toByteArray();
        }
    }

    @Test
    void t101MatchingYearSucceeds() throws Exception {
        byte[] bytes = buildT101SimpleExcel(new Object[][]{{2026, 5000, 4800}});
        MockMultipartFile file = new MockMultipartFile("file", "t101_2026.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", bytes);

        t101Mvc.perform(multipart("/kpi/t101/upload")
                        .file(file)
                        .param("year", "2026")
                        .param("period", "YEAR_2026"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"))
                .andExpect(jsonPath("$.period_code").value("YEAR_2026"))
                .andExpect(jsonPath("$.admission_year").value(2026))
                .andExpect(jsonPath("$.institutional_rate").value(96.0));
    }

    @Test
    void t101MismatchedYearReturns400AndWritesNothing() throws Exception {
        byte[] bytes = buildT101SimpleExcel(new Object[][]{{2025, 5000, 4700}});
        MockMultipartFile file = new MockMultipartFile("file", "t101_2025.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", bytes);

        t101Mvc.perform(multipart("/kpi/t101/upload")
                        .file(file)
                        .param("year", "2026")
                        .param("period", "YEAR_2026"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("ERROR"))
                .andExpect(jsonPath("$.message", containsString("Năm 2025")))
                .andExpect(jsonPath("$.message", containsString("Năm 2026")));

        verify(jdbcTemplate, never()).update(anyString(), any(Object[].class));
        verify(jdbcTemplate, never()).update(anyString(), any(PreparedStatementSetter.class));
    }

    @Test
    void t101MultiYearReturns400AndWritesNothing() throws Exception {
        byte[] bytes = buildT101SimpleExcel(new Object[][]{
                {2025, 4500, 4400},
                {2026, 5000, 4800}
        });
        MockMultipartFile file = new MockMultipartFile("file", "t101_multi.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", bytes);

        t101Mvc.perform(multipart("/kpi/t101/upload")
                        .file(file)
                        .param("year", "2026")
                        .param("period", "YEAR_2026"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("ERROR"))
                .andExpect(jsonPath("$.message", containsString("nhiều kỳ")));

        verify(jdbcTemplate, never()).update(anyString(), any(Object[].class));
        verify(jdbcTemplate, never()).update(anyString(), any(PreparedStatementSetter.class));
    }

    private byte[] buildD805SummaryExcel(Object[][] rows) throws Exception {
        try (XSSFWorkbook wb = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet ws = wb.createSheet("Tong hop");
            Row hdr = ws.createRow(3);
            hdr.createCell(0).setCellValue("STT");
            hdr.createCell(1).setCellValue("Năm / Kỳ (*)");
            hdr.createCell(2).setCellValue("Tổng số hệ thống dữ liệu");
            hdr.createCell(3).setCellValue("Số hệ thống đã phân công");
            hdr.createCell(4).setCellValue("Chưa phân công");
            for (int i = 0; i < rows.length; i++) {
                Row r = ws.createRow(4 + i);
                r.createCell(0).setCellValue(i + 1);
                r.createCell(1).setCellValue(String.valueOf(rows[i][0]));
                r.createCell(2).setCellValue(((Number) rows[i][1]).intValue());
                r.createCell(3).setCellValue(((Number) rows[i][2]).intValue());
                r.createCell(4).setCellValue(((Number) rows[i][3]).intValue());
            }
            wb.write(out);
            return out.toByteArray();
        }
    }

    @Test
    void d805MismatchedYearIsRejectedNotSilentlyRemapped() throws Exception {
        byte[] bytes = buildD805SummaryExcel(new Object[][]{{"2025", 10, 9, 1}});
        MockMultipartFile file = new MockMultipartFile("file", "d805_2025.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", bytes);

        d805Mvc.perform(multipart("/kpi/d805/upload")
                        .file(file)
                        .param("period", "ANNUAL_2026"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("ERROR"))
                .andExpect(jsonPath("$.message", containsString("Năm 2025")))
                .andExpect(jsonPath("$.message", containsString("Năm 2026")));

        verify(jdbcTemplate, never()).update(anyString(), any(Object[].class));
    }

    @Test
    void d805MultiYearIsRejectedAndWritesNothing() throws Exception {
        byte[] bytes = buildD805SummaryExcel(new Object[][]{
                {"2025", 10, 9, 1},
                {"2026", 12, 12, 0}
        });
        MockMultipartFile file = new MockMultipartFile("file", "d805_multi.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", bytes);

        d805Mvc.perform(multipart("/kpi/d805/upload")
                        .file(file)
                        .param("period", "ANNUAL_2026"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("ERROR"))
                .andExpect(jsonPath("$.message", containsString("nhiều kỳ")));

        verify(jdbcTemplate, never()).update(anyString(), any(Object[].class));
    }

    @Test
    void t108MismatchedTermIsRejectedAndWritesNothing() throws Exception {
        byte[] bytes;
        try (XSSFWorkbook wb = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet ws = wb.createSheet("T1.08 - Canh bao hoc tap");
            Row hdr = ws.createRow(4);
            hdr.createCell(0).setCellValue("STT");
            hdr.createCell(1).setCellValue("Học kỳ (*)");
            hdr.createCell(2).setCellValue("Năm học (*)");
            hdr.createCell(3).setCellValue("Số SV vi phạm ngưỡng (*)");
            hdr.createCell(4).setCellValue("Số SV được cảnh báo (*)");
            Row r = ws.createRow(5);
            r.createCell(0).setCellValue(1);
            r.createCell(1).setCellValue("HK2");
            r.createCell(2).setCellValue("2025-2026");
            r.createCell(3).setCellValue(100);
            r.createCell(4).setCellValue(95);
            wb.write(out);
            bytes = out.toByteArray();
        }

        MockMultipartFile file = new MockMultipartFile("file", "t108_hk2.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", bytes);

        t108Mvc.perform(multipart("/kpi/t108/upload")
                        .file(file)
                        .param("period", "TERM_2025-2026_HK1"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("ERROR"))
                .andExpect(jsonPath("$.message", containsString("HK2 2025-2026")))
                .andExpect(jsonPath("$.message", containsString("HK1 2025-2026")));

        verify(jdbcTemplate, never()).update(anyString(), any(Object[].class));
    }

    @Test
    void tcktMismatchedReportYearReturns400AndWritesNothing() throws Exception {
        byte[] bytes;
        try (XSSFWorkbook wb = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet ws = wb.createSheet("KetQuaThuChi");
            Row metaRow = ws.createRow(3);
            metaRow.createCell(0).setCellValue("Năm báo cáo:");
            metaRow.createCell(1).setCellValue(2025);
            Row revRow = ws.createRow(6);
            revRow.createCell(1).setCellValue("Tổng doanh thu");
            revRow.createCell(2).setCellValue(500);
            revRow.createCell(3).setCellValue(200);
            revRow.createCell(4).setCellValue(700);
            wb.write(out);
            bytes = out.toByteArray();
        }

        MockMultipartFile file = new MockMultipartFile("file", "tckt_2025.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", bytes);

        tcktMvc.perform(multipart("/api/tckt/raw-data/upload")
                        .file(file)
                        .param("year", "2026"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("ERROR"))
                .andExpect(jsonPath("$.message", containsString("Năm 2025")))
                .andExpect(jsonPath("$.message", containsString("Năm 2026")));

        verify(jdbcTemplate, never()).update(anyString(), any(Object[].class));
    }
}
