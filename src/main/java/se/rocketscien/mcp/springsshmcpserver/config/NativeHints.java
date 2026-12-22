package se.rocketscien.mcp.springsshmcpserver.config;

import java.io.IOException;
import java.io.UncheckedIOException;

import org.springframework.aot.hint.MemberCategory;
import org.springframework.aot.hint.RuntimeHints;
import org.springframework.aot.hint.RuntimeHintsRegistrar;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;

/**
 * GraalVM native image hints.
 *
 * <p>Classpath resources read at runtime (Liquibase changelogs and migrations, preliquibase
 * SQL, the admin UI) are not visible in a native image unless registered, and Liquibase
 * instantiates its changelog objects reflectively (for example
 * {@code ColumnExistsPrecondition.setTableName} while parsing a changelog).
 */
public class NativeHints implements RuntimeHintsRegistrar {

    @Override
    public void registerHints(RuntimeHints hints, ClassLoader classLoader) {
        hints.resources().registerPattern("db/**");
        hints.resources().registerPattern("preliquibase/**");
        hints.resources().registerPattern("static/**");
        // Liquibase resolves the changelog XSDs from its own jar resources
        hints.resources().registerPattern("www.liquibase.org/xml/ns/dbchangelog/**");

        registerClasspathTypes(hints, classLoader, "liquibase/", MemberCategory.INVOKE_PUBLIC_METHODS);
        // DTO records of the tools, REST controllers and the dto package are serialized by Jackson at runtime
        registerClasspathTypes(hints, classLoader, "se/rocketscien/mcp/springsshmcpserver/", MemberCategory.INVOKE_PUBLIC_METHODS);
    }

    private static void registerClasspathTypes(RuntimeHints hints, ClassLoader classLoader,
                                                String packagePath, MemberCategory... categories) {
        var resolver = new PathMatchingResourcePatternResolver(classLoader);
        try {
            for (var resource : resolver.getResources("classpath*:" + packagePath + "**/*.class")) {
                String url = resource.getURL().toString();
                int jarMarker = url.indexOf("!/");
                String path = jarMarker >= 0 ? url.substring(jarMarker + 2) : url;
                int start = path.indexOf(packagePath);
                if (start < 0 || !path.endsWith(".class")) {
                    continue;
                }
                String className = path.substring(start, path.length() - ".class".length()).replace('/', '.');
                Class<?> type;
                try {
                    type = Class.forName(className, false, classLoader);
                } catch (Throwable ignored) {
                    continue;
                }
                if (type.isAnonymousClass() || type.isLocalClass()) {
                    continue;
                }
                try {
                    hints.reflection().registerType(type, categories);
                } catch (Throwable ignored) {
                    // a class whose enclosing type cannot be loaded is not usable anyway
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot scan " + packagePath, e);
        }
    }
}
