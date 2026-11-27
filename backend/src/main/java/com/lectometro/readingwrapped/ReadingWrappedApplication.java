package com.lectometro.readingwrapped;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableAsync;

@SpringBootApplication
@EnableAsync
public class ReadingWrappedApplication {

    public static void main(String[] args) {
        SpringApplication.run(ReadingWrappedApplication.class, args);
    }
}
