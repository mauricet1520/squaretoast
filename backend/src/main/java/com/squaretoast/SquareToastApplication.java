package com.squaretoast;

import java.util.Arrays;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class SquareToastApplication {

    public static void main(String[] args) {
        SpringApplication app = new SpringApplication(SquareToastApplication.class);
        if (Arrays.stream(args).anyMatch(a -> a.startsWith("--squaretoast.bootstrap.owner-email="))) {
            // The owner bootstrap command: print the setup link and exit, without opening a port.
            app.setWebApplicationType(WebApplicationType.NONE);
            System.exit(SpringApplication.exit(app.run(args)));
        }
        app.run(args);
    }
}
