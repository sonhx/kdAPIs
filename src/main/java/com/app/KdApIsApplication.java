package com.app;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.data.jpa.JpaRepositoriesAutoConfiguration;
import org.springframework.boot.autoconfigure.data.rest.RepositoryRestMvcAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.DataSourceTransactionManagerAutoConfiguration;
import org.springframework.boot.autoconfigure.orm.jpa.HibernateJpaAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.servlet.support.SpringBootServletInitializer;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication(
    scanBasePackages = {
        "com.admissions", "com.app", "com.bcrs", "com.bienban", "com.bieumau",
        "com.booking", "com.campusarea", "com.capa", "com.common", "com.config",
        "com.course", "com.ct", "com.ctcl", "com.daemon", "com.daotao",
        "com.db", "com.document", "com.email", "com.employees", "com.evidencevault", "com.fcm",
        "com.file", "com.hanhdv", "com.hemis", "com.importdata", "com.kd",
        "com.kdcl", "com.ketqua", "com.khcn", "com.kpi", "com.minhchung",
        "com.notification", "com.ocr", "com.org", "com.orgs", "com.personnel",
        "com.plan", "com.profile", "com.ptit", "com.qaex", "com.raci",
        "com.sar", "com.session", "com.surveycomments", "com.surveys", "com.system",
        "com.tccb", "com.tckt", "com.tdg", "com.timetable", "com.user",
        "com.vanban", "com.vanphong", "com.ws"
    },
    exclude = {
        DataSourceAutoConfiguration.class,
        DataSourceTransactionManagerAutoConfiguration.class,
        HibernateJpaAutoConfiguration.class,
        JpaRepositoriesAutoConfiguration.class,
        RepositoryRestMvcAutoConfiguration.class
    }
)
@EnableScheduling
@EnableAsync
public class KdApIsApplication extends SpringBootServletInitializer {

	static {
		try {
			int maxOverride = Integer.getInteger("poi.byte.array.max.override", 100_000_000);
			org.apache.poi.util.IOUtils.setByteArrayMaxOverride(maxOverride);
		} catch (Throwable t) {
			System.err.println("Could not set Apache POI ByteArrayMaxOverride: " + t.getMessage());
		}
	}

	@Override
	protected SpringApplicationBuilder configure(SpringApplicationBuilder application) {
		return application.sources(KdApIsApplication.class);
	}

	public static void main(String[] args) {
		SpringApplication.run(KdApIsApplication.class, args);
	}

}
