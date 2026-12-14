package com.surveys;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.task.TaskExecutor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class SurveyTestController {

    @Autowired
    private SurveySyncScheduler surveySyncScheduler;

    @Autowired
    @Qualifier("backgroundTaskExecutor")
    private TaskExecutor backgroundTaskExecutor;

    @GetMapping("/test-sync")
    public String triggerSync() {
        // Chạy đồng bộ trong thread pool được Spring quản lý để không chặn HTTP Request
        backgroundTaskExecutor.execute(() -> {
            System.out.println("Manual trigger: Starting syncSurveys...");
            surveySyncScheduler.syncSurveys(true);
            
            System.out.println("Manual trigger: Starting syncOngoingSurveyDetails...");
            surveySyncScheduler.syncOngoingSurveyDetails(true);
            
            System.out.println("Manual trigger: Completed!");
        });
        
        return "Tiến trình đồng bộ khảo sát đã được kích hoạt chạy ngầm (Background Task). Vui lòng kiểm tra Console (Log) để xem tiến độ!";
    }
}
