package com.kpi;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.sql.Date;
import java.sql.Timestamp;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class KpiExtendPeriodFieldsTest {

    @Mock
    private JdbcTemplate jdbcTemplate;

    @Mock
    private com.notification.NotificationExtend notificationExtend;

    @InjectMocks
    private kpiExtend kpiExtendService;

    @BeforeEach
    void setUp() {
        kpiExtendService.invalidateKpisWithAssignmentsCache();
    }

    @Test
    void formatPeriodDisplayHandlesAllSupportedFormats() {
        assertEquals("Học kỳ 2 (Năm học 2025-2026)", kpiExtend.formatPeriodDisplay("TERM_2025-2026_HK2"));
        assertEquals("Học kỳ 1 năm 2025", kpiExtend.formatPeriodDisplay("2025-HK1"));
        assertEquals("Năm học 2025-2026", kpiExtend.formatPeriodDisplay("SCHOOLYEAR_2025-2026"));
        assertEquals("Năm học 2025-2026", kpiExtend.formatPeriodDisplay("2025-2026"));
        assertEquals("Năm 2026", kpiExtend.formatPeriodDisplay("ANNUAL_2026"));
        assertEquals("Năm 2026", kpiExtend.formatPeriodDisplay("2026"));
        assertEquals("Tháng 11/2026", kpiExtend.formatPeriodDisplay("2026-11"));
        assertEquals("Quý 1/2026", kpiExtend.formatPeriodDisplay("QUARTERLY_2026_Q1"));
        assertEquals("Quý 2/2026", kpiExtend.formatPeriodDisplay("2026-Q2"));
        assertEquals("Tuần 45/2026", kpiExtend.formatPeriodDisplay("2026-W45"));
    }

    @Test
    void getKpisWithAssignmentsIncludesPeriodStartAndEndDates() {
        Map<String, Object> kpiRow = new HashMap<>();
        kpiRow.put("kpi_id", 10);
        kpiRow.put("kpi_code", "T1.03");
        kpiRow.put("kpi_name", "Tỷ lệ sinh viên tốt nghiệp đúng hạn");
        kpiRow.put("category", "T – Đào tạo & Đảm bảo chất lượng");
        kpiRow.put("unit", "%");
        kpiRow.put("measurement", "SV tốt nghiệp đúng hạn / Tổng SV × 100%");
        kpiRow.put("source", "SIS");
        kpiRow.put("cycle", "Năm học");
        kpiRow.put("weight", 1.0);
        kpiRow.put("cycle_id", 7);
        kpiRow.put("cycle_type", "schoolyear");
        kpiRow.put("target", 80.0);
        kpiRow.put("target_rationale", "");
        kpiRow.put("vertex_name", "T");

        Map<String, Object> dpRow = new HashMap<>();
        dpRow.put("data_id", 101);
        dpRow.put("kpi_id", 10);
        dpRow.put("period_id", 77);
        dpRow.put("actual_value", 85.4);
        dpRow.put("target", 80.0);
        dpRow.put("status_id", 5);
        dpRow.put("updated_at", Timestamp.valueOf("2026-10-15 09:00:00"));
        dpRow.put("period_code", "SCHOOLYEAR_2025-2026");
        dpRow.put("start_date", Date.valueOf("2025-09-01"));
        dpRow.put("end_date", Date.valueOf("2026-08-31"));
        dpRow.put("is_approved", 1);
        dpRow.put("approved_by_name", "admin@ptit.edu.vn");

        Map<String, Object> currPeriodRow = new HashMap<>();
        currPeriodRow.put("period_code", "SCHOOLYEAR_2026-2027");
        currPeriodRow.put("start_date", Date.valueOf("2026-09-01"));
        currPeriodRow.put("end_date", Date.valueOf("2027-08-31"));

        Map<String, Object> prevPeriodRow = new HashMap<>();
        prevPeriodRow.put("period_code", "SCHOOLYEAR_2025-2026");
        prevPeriodRow.put("start_date", Date.valueOf("2025-09-01"));
        prevPeriodRow.put("end_date", Date.valueOf("2026-08-31"));

        when(jdbcTemplate.queryForList(contains("FROM kpi_definitions k WITH (NOLOCK)")))
                .thenReturn(List.of(kpiRow));
        when(jdbcTemplate.queryForList(contains("FROM kpi_assignments a WITH (NOLOCK)")))
                .thenReturn(Collections.emptyList());
        when(jdbcTemplate.queryForList(contains("FROM kpi_employee_assignments ea WITH (NOLOCK)")))
                .thenReturn(Collections.emptyList());
        when(jdbcTemplate.queryForList(contains("FROM kpi_data_points dp WITH (NOLOCK)")))
                .thenReturn(List.of(dpRow));

        when(jdbcTemplate.query(
                contains("SELECT period_id FROM period_instances WHERE cycle_id = ?"),
                any(RowMapper.class),
                eq(7),
                any(Date.class)))
                .thenReturn(List.of(78), List.of(77));

        when(jdbcTemplate.queryForList(contains("SELECT period_code, start_date, end_date FROM period_instances"), eq(78)))
                .thenReturn(List.of(currPeriodRow));
        when(jdbcTemplate.queryForList(contains("SELECT period_code, start_date, end_date FROM period_instances"), eq(77)))
                .thenReturn(List.of(prevPeriodRow));

        JSONArray result = kpiExtendService.getKpisWithAssignments();
        assertEquals(1, result.length());

        JSONObject kpi = result.getJSONObject(0);
        assertEquals("SCHOOLYEAR_2025-2026", kpi.optString("period"));
        assertEquals("Năm học 2025-2026", kpi.optString("period_name"));
        assertEquals("2025-09-01", kpi.optString("start_date"));
        assertEquals("2026-08-31", kpi.optString("end_date"));
        assertEquals("schoolyear", kpi.optString("cycle_type"));

        JSONArray dps = kpi.getJSONArray("data_points");
        assertEquals(1, dps.length());
        JSONObject dp = dps.getJSONObject(0);
        assertEquals("SCHOOLYEAR_2025-2026", dp.optString("period_code"));
        assertEquals("Năm học 2025-2026", dp.optString("period_name"));
        assertEquals("2025-09-01", dp.optString("start_date"));
        assertEquals("2026-08-31", dp.optString("end_date"));
    }

    @Test
    void getKpisWithAssignmentsDeduplicatesAssignmentsAndDataPoints() {
        Map<String, Object> kpiRow = new HashMap<>();
        kpiRow.put("kpi_id", 5);
        kpiRow.put("kpi_code", "T1.02");
        kpiRow.put("kpi_name", "Tỷ lệ duy trì sinh viên qua các năm học");
        kpiRow.put("category", "T – Đào tạo & Đảm bảo chất lượng (Academic)");
        kpiRow.put("unit", "%");
        kpiRow.put("measurement", "Số SV tiếp tục học/ tổng SV đầu năm × 100%");
        kpiRow.put("source", "SIS");
        kpiRow.put("cycle", "Năm học");
        kpiRow.put("weight", 1.25);
        kpiRow.put("cycle_id", 7);
        kpiRow.put("cycle_type", "schoolyear");
        kpiRow.put("target", 90.0);
        kpiRow.put("target_rationale", "");
        kpiRow.put("vertex_name", "T");

        Map<String, Object> assignRow1 = new HashMap<>();
        assignRow1.put("assignment_id", 193);
        assignRow1.put("kpi_id", 5);
        assignRow1.put("department_id", "66a308ce8068e53428da205b");
        assignRow1.put("department_name", "Phòng Giáo vụ");
        assignRow1.put("role", "A");
        assignRow1.put("assigned_by", "6768d5be956fdd785c4ba7f2");
        assignRow1.put("assigned_by_name", "sonhx@ptit.edu.vn");
        assignRow1.put("assigned_by_email", "sonhx@ptit.edu.vn");
        assignRow1.put("update_mode", "MANUAL");
        assignRow1.put("allow_manual_override", 1);

        Map<String, Object> assignRow1Dup = new HashMap<>(assignRow1);

        Map<String, Object> assignRowB = new HashMap<>();
        assignRowB.put("assignment_id", 315);
        assignRowB.put("kpi_id", 5);
        assignRowB.put("department_id", "66a308ce8068e53428da205b");
        assignRowB.put("department_name", "Phòng Giáo vụ");
        assignRowB.put("role", "B");
        assignRowB.put("assigned_by", "6854e1478e8b495b0a3b531c");
        assignRowB.put("assigned_by_name", "yendh@ptit.edu.vn");
        assignRowB.put("assigned_by_email", "yendh@ptit.edu.vn");
        assignRowB.put("update_mode", "MANUAL");
        assignRowB.put("allow_manual_override", 1);

        Map<String, Object> empRow = new HashMap<>();
        empRow.put("employee_assignment_id", 42);
        empRow.put("assignment_id", 193);
        empRow.put("employee_id", "6768d5be956fdd785c4ba7f2");
        empRow.put("kpi_id", 5);
        empRow.put("department_id", "66a308ce8068e53428da205b");
        empRow.put("department_name", "Phòng Giáo vụ");
        empRow.put("employee_name", "sonhx@ptit.edu.vn");
        empRow.put("employee_email", "sonhx@ptit.edu.vn");

        Map<String, Object> dpRow = new HashMap<>();
        dpRow.put("data_id", 855);
        dpRow.put("kpi_id", 5);
        dpRow.put("period_id", 641);
        dpRow.put("actual_value", 98.9);
        dpRow.put("target", 90.0);
        dpRow.put("status_id", 5);
        dpRow.put("updated_at", Timestamp.valueOf("2026-11-03 12:02:38"));
        dpRow.put("period_code", "SCHOOLYEAR_2025-2026");
        dpRow.put("start_date", Date.valueOf("2025-09-01"));
        dpRow.put("end_date", Date.valueOf("2026-08-31"));
        dpRow.put("is_approved", 0);

        when(jdbcTemplate.queryForList(contains("FROM kpi_definitions k WITH (NOLOCK)")))
                .thenReturn(List.of(kpiRow));
        when(jdbcTemplate.queryForList(argThat((String sql) ->
                sql != null
                        && sql.contains("FROM kpi_assignments a WITH (NOLOCK)")
                        && sql.contains("OUTER APPLY (SELECT TOP 1 u.Email FROM users u"))))
                .thenReturn(List.of(assignRow1, assignRow1Dup, assignRowB));
        when(jdbcTemplate.queryForList(contains("FROM kpi_employee_assignments ea WITH (NOLOCK)")))
                .thenReturn(List.of(empRow, new HashMap<>(empRow)));
        when(jdbcTemplate.queryForList(contains("FROM kpi_data_points dp WITH (NOLOCK)")))
                .thenReturn(List.of(dpRow, new HashMap<>(dpRow)));

        Map<String, Object> currPeriodRow = new HashMap<>();
        currPeriodRow.put("period_code", "SCHOOLYEAR_2026-2027");
        currPeriodRow.put("start_date", Date.valueOf("2026-09-01"));
        currPeriodRow.put("end_date", Date.valueOf("2027-08-31"));

        when(jdbcTemplate.query(
                contains("SELECT period_id FROM period_instances WHERE cycle_id = ?"),
                any(RowMapper.class),
                eq(7),
                any(Date.class)))
                .thenReturn(List.of(716));

        when(jdbcTemplate.queryForList(contains("SELECT period_code, start_date, end_date FROM period_instances"), eq(716)))
                .thenReturn(List.of(currPeriodRow));

        JSONArray result = kpiExtendService.getKpisWithAssignments();
        assertEquals(1, result.length());

        JSONObject kpi = result.getJSONObject(0);
        JSONArray assignments = kpi.getJSONArray("assignments");
        assertEquals(3, assignments.length()); // 1 Role A (id=193), 1 Role B (id=315), 1 Role C (emp_id=42)
        int roleACount = 0;
        for (int i = 0; i < assignments.length(); i++) {
            if ("A".equals(assignments.getJSONObject(i).optString("role"))) {
                roleACount++;
            }
        }
        assertEquals(1, roleACount);
        assertEquals(1, kpi.getJSONArray("data_points").length());
    }
}

