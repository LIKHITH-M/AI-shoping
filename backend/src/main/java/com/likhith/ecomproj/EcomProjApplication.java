package com.likhith.ecomproj;

import java.util.TimeZone;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.cache.annotation.EnableCaching;

@SpringBootApplication
@EnableScheduling
@EnableCaching
public class EcomProjApplication {

    public static void main(String[] args) {
        // Windows JVMs report IST as legacy "Asia/Calcutta", which PostgreSQL 16 containers reject.
        if ("Asia/Calcutta".equals(TimeZone.getDefault().getID())) {
            TimeZone.setDefault(TimeZone.getTimeZone("Asia/Kolkata"));
        }
        SpringApplication.run(EcomProjApplication.class, args);
    }

}
