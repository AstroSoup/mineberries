package ru.astrosoup.mineberries;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.security.autoconfigure.UserDetailsServiceAutoConfiguration;

@SpringBootApplication(exclude = UserDetailsServiceAutoConfiguration.class)
public class MineberriesApplication {

    public static void main(String[] args) {
        SpringApplication.run(MineberriesApplication.class, args);
    }

}
