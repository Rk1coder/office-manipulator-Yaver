package com.officemanipulator;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class OfficeManipulatorApplication {
    public static void main(String[] args) {
        com.officemanipulator.config.ZipLimits.apply();
        SpringApplication.run(OfficeManipulatorApplication.class, args);
    }
}
