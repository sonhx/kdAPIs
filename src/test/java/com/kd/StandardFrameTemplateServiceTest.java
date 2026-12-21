package com.kd;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;

class StandardFrameTemplateServiceTest {

    @Test
    void testResolveDefaultTemplateIdForMoetProgramVsInstitution() {
        StandardFrameTemplateService service = new StandardFrameTemplateService();
        JdbcTemplate mockJdbc = mock(JdbcTemplate.class);
        JdbcTemplate mockEvidenceJdbc = mock(JdbcTemplate.class);
        ReflectionTestUtils.setField(service, "jdbcTemplate", mockJdbc);
        ReflectionTestUtils.setField(service, "evidenceJdbcTemplate", mockEvidenceJdbc);

        when(mockJdbc.queryForList(anyString(), eq(Integer.class), eq(3), eq("INSTITUTION"), eq("INSTITUTION")))
            .thenReturn(Collections.singletonList(2));
        when(mockJdbc.queryForList(anyString(), eq(Integer.class), eq(3), eq("PROGRAM"), eq("PROGRAM")))
            .thenReturn(Collections.singletonList(1));

        assertEquals(2, service.resolveDefaultTemplateId(3, "cs"));
        assertEquals(1, service.resolveDefaultTemplateId(3, "cntt"));
    }

    @Test
    void testInstantiateFrameForKdMapsParentIdsAndSetsStatusOne() {
        StandardFrameTemplateService service = new StandardFrameTemplateService();
        JdbcTemplate mockJdbc = mock(JdbcTemplate.class);
        JdbcTemplate mockEvidenceJdbc = mock(JdbcTemplate.class);
        ReflectionTestUtils.setField(service, "jdbcTemplate", mockJdbc);
        ReflectionTestUtils.setField(service, "evidenceJdbcTemplate", mockEvidenceJdbc);

        Map<String, Object> root = new HashMap<>();
        root.put("node_id", 10);
        root.put("parent_node_id", null);
        root.put("node_type", "Lĩnh vực");
        root.put("f_index", "1");
        root.put("f_f_index", "01");
        root.put("name", "Domain 1");
        root.put("sort_order", 1);

        Map<String, Object> child = new HashMap<>();
        child.put("node_id", 20);
        child.put("parent_node_id", 10);
        child.put("node_type", "Tiêu chuẩn");
        child.put("f_index", "1");
        child.put("f_f_index", "01");
        child.put("name", "Standard 1");
        child.put("sort_order", 1);

        Map<String, Object> grandChild = new HashMap<>();
        grandChild.put("node_id", 30);
        grandChild.put("parent_node_id", 20);
        grandChild.put("node_type", "Tiêu chí");
        grandChild.put("f_index", "1.1");
        grandChild.put("f_f_index", "01.01");
        grandChild.put("name", "Criterion 1.1");
        grandChild.put("sort_order", 1);

        when(mockJdbc.queryForList(contains("FROM dbo.acc_frame_template_nodes"), eq(7)))
            .thenReturn(Arrays.asList(root, child, grandChild));

        AtomicInteger nextId = new AtomicInteger(1001);
        List<String> capturedSql = new ArrayList<>();
        List<List<Object>> capturedArgs = new ArrayList<>();

        doAnswer(inv -> {
            Object[] raw = inv.getArguments();
            capturedSql.add((String) raw[0]);
            List<Object> args = new ArrayList<>();
            for (int i = 2; i < raw.length; i++) args.add(raw[i]);
            capturedArgs.add(args);
            return nextId.getAndIncrement();
        }).when(mockEvidenceJdbc).queryForObject(contains("INSERT INTO dbo.TBL_FRAME"), eq(Integer.class), any(Object[].class));

        int count = service.instantiateFrameForKd(999, "cntt", 7, 3, 42);
        assertEquals(3, count);
        assertEquals(3, capturedSql.size());

        // Every insert sets IsDeleted=0 and status=1
        for (String sql : capturedSql) {
            assertTrue(sql.contains("0, ?, ?, 1)"), "TBL_FRAME inserts must set IsDeleted=0 and status=1");
        }

        // Verify ParentID remapping: root -> 0, child -> 1001, grandchild -> 1002
        assertEquals(0, capturedArgs.get(0).get(1));
        assertEquals(1001, capturedArgs.get(1).get(1));
        assertEquals(1002, capturedArgs.get(2).get(1));

        // Verify kd_id and doituong_kd
        assertEquals(999, capturedArgs.get(0).get(7));
        assertEquals("cntt", capturedArgs.get(0).get(8));
    }

    @Test
    void testInstantiateFrameSkippedWhenBlankSelected() {
        StandardFrameTemplateService service = new StandardFrameTemplateService();
        JdbcTemplate mockJdbc = mock(JdbcTemplate.class);
        JdbcTemplate mockEvidenceJdbc = mock(JdbcTemplate.class);
        ReflectionTestUtils.setField(service, "jdbcTemplate", mockJdbc);
        ReflectionTestUtils.setField(service, "evidenceJdbcTemplate", mockEvidenceJdbc);

        int count = service.instantiateFrameForKd(999, "cntt", 0, 3, 42);
        assertEquals(0, count);
        verifyNoInteractions(mockJdbc);
        verifyNoInteractions(mockEvidenceJdbc);
    }
}
