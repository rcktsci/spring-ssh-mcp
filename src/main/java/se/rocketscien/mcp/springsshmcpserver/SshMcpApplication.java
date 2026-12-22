package se.rocketscien.mcp.springsshmcpserver;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.context.annotation.ImportRuntimeHints;
import org.springframework.scheduling.annotation.EnableScheduling;

import se.rocketscien.mcp.springsshmcpserver.config.NativeHints;

@ImportRuntimeHints(NativeHints.class)
@SpringBootApplication
@EnableScheduling
@ConfigurationPropertiesScan
public class SshMcpApplication {

    public static void main(String[] args) {
        SpringApplication.run(SshMcpApplication.class, args);
    }
}
