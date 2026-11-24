package io.github.sakkutify.trackwaypay;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@EnableScheduling
@SpringBootApplication
public class TrackwayPayApplication {
    public static void main(String[] args) {
        SpringApplication.run(TrackwayPayApplication.class, args);
    }
}
