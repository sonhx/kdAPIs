package com.surveys.job;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class SurveyAutoIgnoreJobTest {

    @Mock
    private JdbcTemplate jdbcTemplate;

    @InjectMocks
    private SurveyAutoIgnoreJob autoIgnoreJob;

    @Test
    void minResponsesRuleGuardsAgainstActiveAndRecentCampaigns() {
        when(jdbcTemplate.queryForList(contains("survey_auto_ignore_rules"))).thenReturn(List.of(
            Map.of(
                "rule_code", "LOW_RESP",
                "rule_name", "Low responses",
                "rule_type", "min_responses",
                "pattern_value", "10"
            )
        ));
        when(jdbcTemplate.update(anyString(), eq(10))).thenReturn(2);

        int flagged = autoIgnoreJob.executeAutoIgnoreScan();

        assertEquals(2, flagged);
        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        verify(jdbcTemplate).update(sqlCaptor.capture(), eq(10));
        String sql = sqlCaptor.getValue();
        assertTrue(sql.contains("NOT EXISTS"), "min_responses rule must guard with NOT EXISTS on active/recent campaigns");
        assertTrue(sql.contains("dbo.survey_campaigns"));
        assertTrue(sql.contains("sc.is_active = 1"));
        assertTrue(sql.contains("DATEADD(day, -3, GETDATE())"));
    }
}
